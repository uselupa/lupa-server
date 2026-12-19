package dev.lupa.server.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The people and tools that may use the server. They come from the command line or environment,
 * and optionally from a file with one {@code name:token[:apps[:read]]} per line. The file is read
 * again whenever it changes, so users can be added and removed without restarting the server.
 */
public final class Users {

    private static final long CHECK_EVERY_MILLIS = 5000;

    private final Map<String, HttpApi.User> fixed = new LinkedHashMap<>();
    private volatile Map<String, HttpApi.User> current = new LinkedHashMap<>();
    private Path file;
    private long fileStamp = -1;
    private long checkedAt;

    /** Adds users given as {@code name:token[:apps[:read]]}, separated by commas or line breaks. */
    public synchronized void add(String text) {
        parse(text, fixed);
        current = new LinkedHashMap<>(fixed);
    }

    public synchronized void file(Path path) {
        this.file = path;
        reload();
    }

    public synchronized boolean isEmpty() {
        return current.isEmpty();
    }

    /** Token to user. Looks at the file at most every few seconds. */
    Map<String, HttpApi.User> byToken() {
        if (file != null && System.currentTimeMillis() - checkedAt > CHECK_EVERY_MILLIS) {
            synchronized (this) {
                reload();
            }
        }
        return current;
    }

    private void reload() {
        checkedAt = System.currentTimeMillis();
        try {
            long stamp = Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : 0;
            if (stamp == fileStamp) {
                return;
            }
            Map<String, HttpApi.User> next = new LinkedHashMap<>(fixed);
            if (stamp != 0) {
                parse(Files.readString(file, StandardCharsets.UTF_8), next);
            }
            if (fileStamp != -1) {
                System.out.println("users file changed: " + next.size() + " users now");
            }
            fileStamp = stamp;
            current = next;
        } catch (IOException unreadable) {
            System.err.println("could not read the users file, keeping the previous users: " + unreadable.getMessage());
        }
    }

    private static void parse(String text, Map<String, HttpApi.User> into) {
        if (text == null) {
            return;
        }
        for (String raw : text.split("[,\\r\\n]+")) {
            String entry = raw.trim();
            if (entry.isEmpty() || entry.startsWith("#")) {
                continue;
            }
            String[] parts = entry.split(":", -1);
            boolean roleOk = parts.length < 4 || "read".equals(parts[3]) || "write".equals(parts[3]);
            boolean emptyApp = false;
            if (parts.length > 2) {
                // An empty apps part (name:token::read) or an empty item in a + list (a++b) is a bad
                // entry, not an application called "": write * for every application instead.
                for (String app : parts[2].split("\\+", -1)) {
                    emptyApp |= app.isEmpty();
                }
            }
            if (parts.length < 2 || parts.length > 4 || parts[0].isEmpty() || parts[1].length() < 16 || !roleOk || emptyApp) {
                System.err.println("ignoring user '" + parts[0] + "': expected name:token[:apps[:read]] "
                        + "with a token of at least 16 characters");
                continue;
            }
            Set<String> apps = null;
            if (parts.length > 2 && !"*".equals(parts[2])) {
                apps = new HashSet<>();
                for (String app : parts[2].split("\\+")) {
                    apps.add(app);
                }
            }
            into.put(parts[1], new HttpApi.User(parts[0], apps, parts.length < 4 || "write".equals(parts[3])));
        }
    }
}
