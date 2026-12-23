package dev.lupa.server.audit;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/** Who did what and when. Entries are never changed; when the file reaches its limit the oldest are dropped. */
public final class AuditLog {

    /** How many entries the file holds unless the server is told otherwise. */
    public static final int KEEP = 100_000;
    private static final int IN_MEMORY = 2000;

    private final JsonLines file;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();

    private final int keepOnDisk;
    private int sinceTrim;

    public AuditLog(JsonLines file) {
        this(file, KEEP);
    }

    /** @param keepOnDisk how many entries the file may hold; when it grows a tenth past that, the oldest are dropped */
    public AuditLog(JsonLines file, int keepOnDisk) {
        this.file = file;
        this.keepOnDisk = keepOnDisk;
        file.trim(keepOnDisk);
        recent.addAll(file.tail(IN_MEMORY));
    }

    public synchronized void record(String user, String action, String detail) {
        Map<String, Object> entry = Json.object("time", Instant.now().toString(), "user", user, "action", action, "detail", detail);
        file.append(entry);
        if (++sinceTrim >= Math.max(100, keepOnDisk / 10)) {
            sinceTrim = 0;
            file.trim(keepOnDisk);
        }
        if (recent.size() == IN_MEMORY) {
            recent.removeFirst();
        }
        recent.addLast(entry);
    }

    /** The latest entries, newest last. */
    public synchronized List<Map<String, Object>> latest(int limit) {
        List<Map<String, Object>> all = new ArrayList<>(recent);
        return all.subList(Math.max(0, all.size() - limit), all.size());
    }
}
