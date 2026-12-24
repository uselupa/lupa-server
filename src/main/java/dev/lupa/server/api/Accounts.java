package dev.lupa.server.api;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * People who sign in to the web screen with a name and a password. Passwords are stored only as
 * salted PBKDF2 hashes. Signing in gives a session that lasts twelve hours; the page sends it like
 * a token. Five wrong passwords in a row from one address lock that name for that address for a minute,
 * so a stranger cannot keep someone else out; thirty wrong passwords from one address, for any names,
 * lock that address for a minute. Counters are forgotten after ten minutes. Sessions outlive a restart
 * of the server: they are kept on disk by the SHA-256 of their token, never by the token itself.
 */
public final class Accounts {

    private static final int ITERATIONS = 210_000;
    private static final long SESSION_MILLIS = 12 * 3600_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int NAME_FAILURES = 5;
    private static final int ADDRESS_FAILURES = 30;
    private static final long LOCK_MILLIS = 60_000;
    private static final long FORGET_MILLIS = 600_000;
    private static final int MAX_COUNTERS = 10_000;

    private final JsonLines file;
    private final Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, long[]> failures = new HashMap<>(); // "name\naddress" or "\naddress" -> {count, lockedUntil, last}
    private Watcher watcher = (name, address, locked) -> { };
    private LongSupplier clock = System::currentTimeMillis;
    private long lastSweep;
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
        for (String existingName : byName.keySet()) {
            if (existingName.equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("there is already someone called " + name);
            }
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

    /** Is told about every wrong password. */
    interface Watcher {
        /**
         * @param name   the account it was tried for, or null when there is none of that name: what was typed there may be a password
         * @param locked whether this one was the last before the name or the address is locked for a minute
         */
        void refused(String name, String address, boolean locked);
    }

    void watcher(Watcher watcher) {
        this.watcher = watcher;
    }

    /** For tests: the time the counters go by. */
    void useClock(LongSupplier clock) {
        synchronized (failures) {
            this.clock = clock;
        }
    }

    /** How many wrong-password counters are being kept. */
    int counters() {
        synchronized (failures) {
            return failures.size();
        }
    }

    String signIn(String name, String password) {
        return signIn(name, password, "");
    }

    /**
     * A new session token if the name and password are right, otherwise null. {@code address} is where the
     * request came from: wrong passwords are counted for the name together with the address, and for the
     * address alone, never for the name alone.
     */
    String signIn(String name, String password, String address) {
        Map<String, Object> account = verified(name, password, address);
        if (account == null) {
            return null;
        }
        long now;
        synchronized (failures) {
            now = clock.getAsLong();
        }
        sessions.values().removeIf(session -> session.expires < now);
        String token = "s_" + random(32);
        sessions.put(key(token), new Session(user(name, account), now + SESSION_MILLIS));
        synchronized (this) {
            saveSessions();
        }
        return token;
    }

    /**
     * The account if the name and password are right, otherwise null; wrong ones are counted and locked as in
     * {@link #signIn}. Throws {@link IllegalArgumentException} while the name or the address is locked.
     */
    private Map<String, Object> verified(String name, String password, String address) {
        String pair = String.valueOf(name) + "\n" + address;
        String where = "\n" + address;
        long now;
        synchronized (failures) {
            now = clock.getAsLong();
            sweep(now);
            if (locked(pair, now) || locked(where, now)) {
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
        boolean locked = false;
        synchronized (failures) {
            now = clock.getAsLong();
            if (right) {
                failures.remove(pair);
            } else {
                locked = fail(pair, NAME_FAILURES, now) | fail(where, ADDRESS_FAILURES, now);
            }
        }
        if (!right) {
            watcher.refused(account == null ? null : name, address, locked);
            return null;
        }
        return account;
    }

    /**
     * Lets people change their own password. The current one is checked like a sign-in (so it cannot be guessed
     * through a stolen session), the new one is stored, and every other session of that person ends; the session
     * named by {@code keepToken} stays. Answers false if the current password is not right.
     * Throws {@link IllegalArgumentException} with a message for the person if the new password is not acceptable.
     */
    boolean changeOwnPassword(String name, String current, String replacement, String keepToken, String address) {
        checkNewPassword(replacement);
        if (replacement.equals(current)) {
            throw new IllegalArgumentException("the new password has to be different from the current one");
        }
        if (verified(name, current, address) == null) {
            return false;
        }
        return setPassword(name, replacement, keepToken == null ? null : key(keepToken));
    }

    /** An administrator sets a new password for someone; all that person's sessions end. False if there is nobody of that name. */
    boolean setPasswordFor(String name, String replacement) {
        checkNewPassword(replacement);
        return setPassword(name, replacement, null);
    }

    private static void checkNewPassword(String password) {
        if (password == null || password.length() < 8) {
            throw new IllegalArgumentException("the password needs at least 8 characters");
        }
    }

    private synchronized boolean setPassword(String name, String replacement, String keepKey) {
        Map<String, Object> account = byName.get(name);
        if (account == null) {
            return false;
        }
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        Map<String, Object> changed = new LinkedHashMap<>(account);
        changed.put("salt", Base64.getEncoder().encodeToString(salt));
        changed.put("hash", hash(replacement, salt));
        byName.put(name, changed);
        file.replace(new ArrayList<>(byName.values()));
        sessions.entrySet().removeIf(entry -> entry.getValue().user.name.equals(name) && !entry.getKey().equals(keepKey));
        saveSessions();
        return true;
    }

    /** True if this is the token of a session that is open now. */
    boolean isSession(String token) {
        return bySession(token) != null;
    }

    private boolean locked(String key, long now) {
        long[] tally = failures.get(key);
        return tally != null && tally[1] > now;
    }

    /** Counts one more wrong password. True if it is the one that locks. */
    private boolean fail(String key, int limit, long now) {
        long[] tally = failures.computeIfAbsent(key, ignored -> new long[3]);
        if (now - tally[2] > FORGET_MILLIS) {
            tally[0] = 0;
        }
        tally[2] = now;
        if (++tally[0] >= limit) {
            tally[0] = 0;
            tally[1] = now + LOCK_MILLIS;
            return true;
        }
        return false;
    }

    /** Drops the counters nobody needs: no lock running and nothing wrong in the last ten minutes. */
    private void sweep(long now) {
        if (now - lastSweep < LOCK_MILLIS && failures.size() <= MAX_COUNTERS) {
            return;
        }
        lastSweep = now;
        failures.values().removeIf(tally -> tally[1] <= now && now - tally[2] > FORGET_MILLIS);
        if (failures.size() > MAX_COUNTERS) {
            // Still too many inside the window: let go of the oldest, locked or not, rather than grow.
            List<Map.Entry<String, long[]>> oldest = new ArrayList<>(failures.entrySet());
            oldest.sort((a, b) -> Long.compare(a.getValue()[2], b.getValue()[2]));
            for (Map.Entry<String, long[]> entry : oldest.subList(0, failures.size() - MAX_COUNTERS)) {
                failures.remove(entry.getKey());
            }
        }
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
