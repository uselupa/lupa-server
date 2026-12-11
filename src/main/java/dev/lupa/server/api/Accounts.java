package dev.lupa.server.api;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * People who sign in to the web screen with a name and a password. Passwords are stored only as
 * salted PBKDF2 hashes. Signing in gives a session that lasts twelve hours; the page sends it like
 * a token. Five wrong passwords in a row lock a name for a minute. Sessions outlive a restart of the
 * server: they are kept on disk by the SHA-256 of their token, never by the token itself.
 */
public final class Accounts {

    private static final int ITERATIONS = 210_000;
    private static final long SESSION_MILLIS = 12 * 3600_000L;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JsonLines file;
    private final Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, long[]> failures = new ConcurrentHashMap<>(); // name -> {count, lockedUntil}
    private final String setupCode = random(9);

    private final JsonLines sessionFile;

    public Accounts(JsonLines file) {
        this(file, null);
    }

    public Accounts(JsonLines file, JsonLines sessionFile) {
        this.file = file;
        this.sessionFile = sessionFile;
        for (Map<String, Object> account : file.tail(Integer.MAX_VALUE)) {
            byName.put(Json.string(account, "name", ""), account);
        }
        if (sessionFile != null) {
            long now = System.currentTimeMillis();
            for (Map<String, Object> kept : sessionFile.tail(Integer.MAX_VALUE)) {
                String name = Json.string(kept, "name", "");
                long expires = kept.get("expires") instanceof Number ? ((Number) kept.get("expires")).longValue() : 0;
                Map<String, Object> account = byName.get(name);
                // Rights are read from the account as it is now, not as it was when the session began.
                if (account != null && expires > now && !Json.string(kept, "key", "").isEmpty()) {
                    sessions.put(Json.string(kept, "key", ""), new Session(user(name, account), expires));
                }
            }
        }
    }

    private static HttpApi.User user(String name, Map<String, Object> account) {
        Set<String> apps = null;
        List<Object> listed = Json.list(account, "apps");
        if (!listed.isEmpty()) {
            apps = new HashSet<>();
            for (Object app : listed) {
                apps.add(String.valueOf(app));
            }
        }
        return new HttpApi.User(name, apps, !Boolean.FALSE.equals(account.get("write")));
    }

    private void saveSessions() {
        if (sessionFile == null) {
            return;
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            kept.add(Json.object("key", entry.getKey(), "name", entry.getValue().user.name, "expires", entry.getValue().expires));
        }
        sessionFile.replace(kept);
    }

    private static String key(String token) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(String.valueOf(token).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public synchronized boolean isEmpty() {
        return byName.isEmpty();
    }

    /** Shown once in the server's output; whoever creates the first account has to know it. */
    public String setupCode() {
        return setupCode;
    }

    boolean setupCodeMatches(String code) {
        return code != null && MessageDigest.isEqual(code.trim().getBytes(), setupCode.getBytes());
    }

    /** Throws {@link IllegalArgumentException} with a message for the person if the account cannot be created. */
    synchronized void create(String name, String password, List<Object> apps, boolean write) {
        if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{1,31}")) {
            throw new IllegalArgumentException("the name needs 2 to 32 letters, digits, dots, dashes or underscores");
        }
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("the password needs at least 8 characters");
        }
        if (byName.containsKey(name)) {
            throw new IllegalArgumentException("there is already someone called " + name);
        }
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byName.put(name, Json.object("name", name, "salt", Base64.getEncoder().encodeToString(salt),
                "hash", hash(password, salt), "apps", apps == null ? new ArrayList<>() : apps, "write", write));
        file.replace(new ArrayList<>(byName.values()));
    }

    synchronized boolean remove(String name) {
        if (byName.remove(name) == null) {
            return false;
        }
        file.replace(new ArrayList<>(byName.values()));
        sessions.values().removeIf(session -> session.user.name.equals(name));
        saveSessions();
        return true;
    }

    synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> people = new ArrayList<>();
        for (Map<String, Object> account : byName.values()) {
            people.add(Json.object("name", account.get("name"), "apps", account.get("apps"), "write", account.get("write")));
        }
        return people;
    }

    /** A new session token if the name and password are right, otherwise null. */
    String signIn(String name, String password) {
        long now = System.currentTimeMillis();
        long[] failed = failures.computeIfAbsent(String.valueOf(name), key -> new long[2]);
        synchronized (failed) {
            if (failed[1] > now) {
                throw new IllegalArgumentException("too many wrong passwords; wait a minute and try again");
            }
        }
        Map<String, Object> account;
        synchronized (this) {
            account = byName.get(name);
        }
        // Hash even for an unknown name, so that the answer takes equally long either way.
        byte[] salt = account == null ? new byte[16] : Base64.getDecoder().decode(Json.string(account, "salt", ""));
        boolean right = account != null && password != null && MessageDigest.isEqual(
                hash(password, salt).getBytes(), Json.string(account, "hash", "").getBytes());
        synchronized (failed) {
            if (!right) {
                if (++failed[0] >= 5) {
                    failed[0] = 0;
                    failed[1] = now + 60_000;
                }
                return null;
            }
            failed[0] = 0;
        }
        sessions.values().removeIf(session -> session.expires < now);
        String token = "s_" + random(32);
        sessions.put(key(token), new Session(user(name, account), now + SESSION_MILLIS));
        synchronized (this) {
            saveSessions();
        }
        return token;
    }

    HttpApi.User bySession(String token) {
        Session session = sessions.get(key(token));
        if (session == null || session.expires < System.currentTimeMillis()) {
            return null;
        }
        return session.user;
    }

    void signOut(String token) {
        if (sessions.remove(key(token)) != null) {
            synchronized (this) {
                saveSessions();
            }
        }
    }

    private static String hash(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256);
            return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (Exception unavailable) {
            throw new IllegalStateException("this JVM cannot hash passwords", unavailable);
        }
    }

    private static String random(int bytes) {
        byte[] raw = new byte[bytes];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static final class Session {
        final HttpApi.User user;
        final long expires;

        Session(HttpApi.User user, long expires) {
            this.user = user;
            this.expires = expires;
        }
    }
}
