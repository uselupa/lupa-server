package dev.lupa.server.audit;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/** Who did what and when. Entries are only ever added. */
public final class AuditLog {

    private static final int IN_MEMORY = 2000;

    private final JsonLines file;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();

    public AuditLog(JsonLines file) {
        this.file = file;
        recent.addAll(file.tail(IN_MEMORY));
    }

    public synchronized void record(String user, String action, String detail) {
        Map<String, Object> entry = Json.object("time", Instant.now().toString(), "user", user, "action", action, "detail", detail);
        file.append(entry);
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
