package dev.lupa.server.events;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/** Captured values received from agents. They arrive already masked; the server stores what it is given. */
public final class EventLog {

    private static final int IN_MEMORY = 5000;
    private static final int MAX_TEXT = 60_000;

    private final JsonLines file;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final int keepOnDisk;
    private int sinceTrim;

    /** @param keepOnDisk how many events the file may hold; when it grows a tenth past that, the oldest are dropped */
    public EventLog(JsonLines file, int keepOnDisk) {
        this.file = file;
        this.keepOnDisk = keepOnDisk;
        file.trim(keepOnDisk);
        recent.addAll(file.tail(IN_MEMORY));
    }

    public synchronized void add(String app, String agent, String host, String probe, String time, String location, String text, long run) {
        Map<String, Object> event = Json.object("received", Instant.now().toString(), "time", clip(time, 40),
                "app", app, "agent", agent, "host", host, "probe", probe,
                "location", clip(location, 200), "text", clip(text, MAX_TEXT));
        if (run > 0) { // an older agent does not say which captures belong together
            event.put("run", run);
        }
        file.append(event);
        if (++sinceTrim >= Math.max(100, keepOnDisk / 10)) {
            sinceTrim = 0;
            file.trim(keepOnDisk);
        }
        if (recent.size() == IN_MEMORY) {
            recent.removeFirst();
        }
        recent.addLast(event);
    }

    /** The highest watch number any kept event belongs to, so that a number is never given out twice. */
    public synchronized long highestProbeNumber() {
        long highest = 0;
        for (Map<String, Object> event : recent) {
            String probe = String.valueOf(event.get("probe"));
            if (probe.matches("p\\d{1,15}")) {
                highest = Math.max(highest, Long.parseLong(probe.substring(1)));
            }
        }
        return highest;
    }

    /** The latest events, newest last, optionally for one application or one probe. */
    public synchronized List<Map<String, Object>> latest(String app, String probe, int limit) {
        List<Map<String, Object>> matching = new ArrayList<>();
        for (Map<String, Object> event : recent) {
            if ((app == null || app.equals(event.get("app"))) && (probe == null || probe.equals(event.get("probe")))) {
                matching.add(event);
            }
        }
        return matching.subList(Math.max(0, matching.size() - limit), matching.size());
    }

    private static String clip(String text, int max) {
        String value = text == null ? "" : text;
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
