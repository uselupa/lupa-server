package dev.lupa.server.requests;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * The web requests applications have served, kept for a few days so that a problem a customer
 * reports later can still be looked at. Agents send them already masked; this class only limits
 * what it is given (sizes, how many, how long) and never keeps more than it was asked to.
 *
 * <p>Old requests are removed by age and, when there are too many, by count. An application's
 * owner can stop the keeping for that application; what was kept stays until it is old enough.
 */
public final class RequestLog {

    private static final int MAX_HEADERS = 30;
    /** The most days anyone can ask requests to be kept. */
    public static final int MAX_DAYS = 14;

    private final JsonLines file;
    private final JsonLines settingsFile;
    private volatile int days;
    private final int keep;
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final Map<String, Boolean> capturing = new HashMap<>(); // application -> false when stopped
    private long counter;

    /**
     * @param days how many days a request is kept
     * @param keep how many requests at most, over all applications; the oldest go first
     */
    public RequestLog(JsonLines file, JsonLines settingsFile, int days, int keep) {
        this.file = file;
        this.settingsFile = settingsFile;
        this.days = Math.max(1, Math.min(MAX_DAYS, days));
        this.keep = Math.max(100, keep);
        for (Map<String, Object> setting : settingsFile.tail(10_000)) {
            if (setting.containsKey("retentionDays")) {
                this.days = Math.max(1, Math.min(MAX_DAYS, (int) Json.number(setting, "retentionDays", this.days)));
            } else {
                capturing.put(Json.string(setting, "app", ""), !Boolean.FALSE.equals(setting.get("capture")));
            }
        }
        recent.addAll(file.tail(this.keep));
        purge();
        ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "lupa-requests-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        cleaner.scheduleWithFixedDelay(this::purge, 10, 10, TimeUnit.MINUTES);
    }

    public int days() {
        return days;
    }

    public synchronized boolean capturing(String app) {
        return capturing.getOrDefault(app, true);
    }

    /** How many days requests are kept, for every application. Applied at once: older requests are removed now. */
    public synchronized void keepDays(int newDays) {
        this.days = Math.max(1, Math.min(MAX_DAYS, newDays));
        saveSettings();
        purge();
    }

    public synchronized void capture(String app, boolean on) {
        capturing.put(app, on);
        saveSettings();
    }

    private void saveSettings() {
        List<Map<String, Object>> all = new ArrayList<>();
        all.add(Json.object("retentionDays", days));
        for (Map.Entry<String, Boolean> entry : capturing.entrySet()) {
            all.add(Json.object("app", entry.getKey(), "capture", entry.getValue()));
        }
        settingsFile.replace(all);
    }

    /** Keeps one request an agent sent. Fields are cut to a sensible size; anything unexpected is dropped. */
    @SuppressWarnings("unchecked")
    public synchronized void add(String app, String agent, String host, Map<String, Object> sent) {
        String local = clip(Json.string(sent, "id", ""), 40).replaceAll("[^A-Za-z0-9-]", "");
        if (local.isEmpty()) {
            local = Long.toString(++counter, 36);
        }
        String received = Instant.now().toString();
        String time = Json.string(sent, "time", "");
        try {
            Instant.parse(time);
        } catch (RuntimeException invalid) {
            time = received;
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("id", shortAgent(agent) + "." + local);
        request.put("app", app);
        request.put("host", clip(host, 120));
        request.put("time", time);
        request.put("received", received);
        request.put("method", clip(Json.string(sent, "method", ""), 10).toUpperCase(Locale.ROOT));
        request.put("path", clip(Json.string(sent, "path", ""), 500));
        request.put("query", clip(Json.string(sent, "query", ""), 1000));
        request.put("status", Math.max(0, Math.min(999, Json.number(sent, "status", 0))));
        request.put("ms", Math.max(0, Json.number(sent, "ms", 0)));
        Map<String, Object> headers = new LinkedHashMap<>();
        if (sent.get("headers") instanceof Map) {
            for (Map.Entry<String, Object> header : ((Map<String, Object>) sent.get("headers")).entrySet()) {
                if (headers.size() < MAX_HEADERS) {
                    headers.put(clip(header.getKey(), 80), clip(String.valueOf(header.getValue()), 300));
                }
            }
        }
        request.put("headers", headers);
        if (!Json.string(sent, "error", "").isEmpty()) {
            request.put("error", clip(Json.string(sent, "error", ""), 200));
            request.put("errorMessage", clip(Json.string(sent, "errorMessage", ""), 500));
            request.put("stack", clip(Json.string(sent, "stack", ""), 6000));
        }
        file.append(request);
        if (recent.size() >= keep) {
            recent.removeFirst();
        }
        recent.addLast(request);
    }

    /**
     * The newest requests first. {@code status} is a class such as {@code 5xx}, {@code 4xx} or
     * {@code error} (the request ended in an exception); {@code word} is looked for in the path and query.
     */
    public synchronized List<Map<String, Object>> list(String app, String status, String method, String word, String since, int limit) {
        String needle = word == null ? "" : word.trim().toLowerCase(Locale.ROOT);
        Instant from = null;
        if (since != null && !since.isBlank()) {
            try {
                from = Instant.parse(since);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("'since' must be a time like 2026-12-11T15:30:00Z");
            }
        }
        List<Map<String, Object>> found = new ArrayList<>();
        java.util.Iterator<Map<String, Object>> newestFirst = recent.descendingIterator();
        while (newestFirst.hasNext() && found.size() < limit) {
            Map<String, Object> request = newestFirst.next();
            if (!app.equals(request.get("app"))) {
                continue;
            }
            long code = Json.number(request, "status", 0);
            boolean threw = request.containsKey("error");
            if (!status.isEmpty()) {
                boolean match = "5xx".equals(status) ? code >= 500 : "4xx".equals(status) ? code >= 400 && code < 500
                        : "error".equals(status) ? threw : "ok".equals(status) ? code > 0 && code < 400 && !threw : true;
                if (!match) {
                    continue;
                }
            }
            if (!method.isEmpty() && !method.equalsIgnoreCase(String.valueOf(request.get("method")))) {
                continue;
            }
            if (!needle.isEmpty() && !(request.get("path") + "?" + request.get("query")).toLowerCase(Locale.ROOT).contains(needle)) {
                continue;
            }
            if (from != null && Instant.parse(String.valueOf(request.get("time"))).isBefore(from)) {
                continue;
            }
            found.add(summary(request));
        }
        return found;
    }

    /** One request with everything that was kept, or null. */
    public synchronized Map<String, Object> get(String id) {
        for (Map<String, Object> request : recent) {
            if (id.equals(request.get("id"))) {
                return request;
            }
        }
        return null;
    }

    /** What the screen shows about an application's requests as a whole. */
    public synchronized Map<String, Object> overview(String app) {
        long count = 0;
        long errors = 0;
        String oldest = "";
        for (Map<String, Object> request : recent) {
            if (app.equals(request.get("app"))) {
                count++;
                errors += Json.number(request, "status", 0) >= 500 || request.containsKey("error") ? 1 : 0;
                if (oldest.isEmpty()) {
                    oldest = String.valueOf(request.get("time"));
                }
            }
        }
        return Json.object("capturing", capturing(app), "days", days, "count", count, "failed", errors, "oldest", oldest);
    }

    /** Removes what is older than the days asked for. Runs at start and every few minutes. */
    public synchronized void purge() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        boolean removed = false;
        while (!recent.isEmpty()) {
            Instant at;
            try {
                at = Instant.parse(String.valueOf(recent.peekFirst().get("received")));
            } catch (RuntimeException unreadable) {
                at = Instant.EPOCH;
            }
            if (at.isBefore(cutoff)) {
                recent.removeFirst();
                removed = true;
            } else {
                break;
            }
        }
        if (removed || file.tail(keep + 1).size() > keep) {
            file.replace(new ArrayList<>(recent));
        }
    }

    private static Map<String, Object> summary(Map<String, Object> request) {
        Map<String, Object> shown = new LinkedHashMap<>();
        for (String key : new String[] {"id", "time", "method", "path", "query", "status", "ms", "host", "error", "errorMessage"}) {
            if (request.containsKey(key)) {
                shown.put(key, request.get(key));
            }
        }
        return shown;
    }

    private static String shortAgent(String agent) {
        String letters = agent.replaceAll("[^A-Za-z0-9]", "");
        return letters.length() <= 6 ? letters : letters.substring(0, 6);
    }

    private static String clip(String text, int max) {
        String value = text == null ? "" : text;
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }
}
