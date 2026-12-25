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
                String name = Json.string(setting, "app", "");
                if (setting.containsKey("perMinute")) {
                    perMinute.put(name, (int) Json.number(setting, "perMinute", DEFAULT_PER_MINUTE));
                }
                if (setting.containsKey("slowMs")) {
                    slowMs.put(name, (int) Json.number(setting, "slowMs", DEFAULT_SLOW_MS));
                }
                if (setting.containsKey("maxMb")) {
                    maxMb.put(name, (int) Json.number(setting, "maxMb", DEFAULT_MAX_MB));
                }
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

    public static final int DEFAULT_PER_MINUTE = 1200;
    private final Map<String, Integer> perMinute = new java.util.HashMap<>();

    /** How many requests a minute an application's agent may send; the agent drops the rest. */
    // ---- tracing the next request like this one

    private final Map<String, Map<String, Object>> traces = new HashMap<>();
    private long traceSequence;
    static final long TRACE_WAIT_SECONDS = 120;

    /** Asks the application's agents to trace the next request with this endpoint shape. Replaces an earlier command. */
    public synchronized Map<String, Object> arm(String app, String endpoint, String mode, String className, String method, long from, long to) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("id", "t" + Long.toString(System.currentTimeMillis(), 36) + (++traceSequence));
        command.put("app", app);
        command.put("endpoint", endpoint);
        command.put("mode", mode);
        if ("lines".equals(mode)) {
            command.put("class", className);
            command.put("method", method);
            command.put("from", from);
            command.put("to", to);
        }
        command.put("state", "waiting");
        command.put("createdAt", Instant.now().toString());
        command.put("expiresAt", Instant.now().plusSeconds(TRACE_WAIT_SECONDS).toString());
        traces.put(app, command);
        return command;
    }

    /** The command an agent should carry out now, or null. */
    public synchronized Map<String, Object> traceFor(String app) {
        Map<String, Object> command = traceState(app);
        return command != null && "waiting".equals(command.get("state")) ? command : null;
    }

    /** The latest command for the application, with its state brought up to date. */
    public synchronized Map<String, Object> traceState(String app) {
        Map<String, Object> command = traces.get(app);
        if (command != null && "waiting".equals(command.get("state")) && Instant.now().isAfter(Instant.parse(String.valueOf(command.get("expiresAt"))))) {
            command.put("state", "expired");
        }
        return command;
    }

    /** What an agent sent back from a trace: sizes are bounded, text is clipped. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> trace(Map<String, Object> sent) {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("id", clip(Json.string(sent, "id", ""), 40));
        trace.put("mode", "lines".equals(Json.string(sent, "mode", "")) ? "lines" : "tree");
        trace.put("endpoint", clip(Json.string(sent, "endpoint", ""), 200));
        if (Boolean.TRUE.equals(sent.get("truncated"))) {
            trace.put("truncated", true);
        }
        List<Object> nodes = new ArrayList<>();
        if (sent.get("nodes") instanceof List) {
            for (Object item : (List<Object>) sent.get("nodes")) {
                if (item instanceof List && nodes.size() < 3000 && ((List<Object>) item).size() >= 7) {
                    List<Object> node = (List<Object>) item;
                    nodes.add(List.of(Math.round(num(node.get(0))), clip(String.valueOf(node.get(1)), 200), clip(String.valueOf(node.get(2)), 120),
                            Math.round(num(node.get(3))), Math.round(num(node.get(4))), Math.round(num(node.get(5))), Math.round(num(node.get(6)))));
                }
            }
        }
        trace.put("nodes", nodes);
        List<Object> lines = new ArrayList<>();
        if (sent.get("lines") instanceof List) {
            for (Object item : (List<Object>) sent.get("lines")) {
                if (item instanceof List && lines.size() < 2000 && ((List<Object>) item).size() >= 4) {
                    List<Object> hit = (List<Object>) item;
                    List<Object> vars = new ArrayList<>();
                    if (hit.get(3) instanceof List) {
                        for (Object variable : (List<Object>) hit.get(3)) {
                            if (variable instanceof List && ((List<Object>) variable).size() >= 2 && vars.size() < 30) {
                                vars.add(List.of(clip(String.valueOf(((List<Object>) variable).get(0)), 80), clip(String.valueOf(((List<Object>) variable).get(1)), 300)));
                            }
                        }
                    }
                    lines.add(List.of(Math.round(num(hit.get(0))), clip(String.valueOf(hit.get(1)), 200), Math.round(num(hit.get(2))), vars));
                }
            }
        }
        trace.put("lines", lines);
        return trace;
    }

    private static double num(Object value) {
        return value instanceof Number ? ((Number) value).doubleValue() : 0;
    }

    public synchronized int perMinute(String app) {
        return perMinute.getOrDefault(app, DEFAULT_PER_MINUTE);
    }

    public synchronized void perMinute(String app, int limit) {
        perMinute.put(app, Math.max(1, Math.min(10_000, limit)));
        saveSettings();
    }

    public static final int DEFAULT_SLOW_MS = 800;
    public static final int DEFAULT_MAX_MB = 2048;
    public static final int MAX_PICKED = 200;
    private final Map<String, Integer> slowMs = new HashMap<>();
    private final Map<String, Integer> maxMb = new HashMap<>();

    /** From how many milliseconds a request counts as slow. */
    public synchronized int slowMs(String app) {
        return slowMs.getOrDefault(app, DEFAULT_SLOW_MS);
    }

    public synchronized void slowMs(String app, int ms) {
        slowMs.put(app, Math.max(1, Math.min(600_000, ms)));
        saveSettings();
    }

    /** How many megabytes of stored requests an application may take; the oldest go first, picked ones stay. */
    public synchronized int maxMb(String app) {
        return maxMb.getOrDefault(app, DEFAULT_MAX_MB);
    }

    public synchronized void maxMb(String app, int mb) {
        maxMb.put(app, Math.max(1, Math.min(102_400, mb)));
        saveSettings();
        purge();
    }

    /** Marks a request to be kept past the days, or lets it go again. Returns false if there is no such request or too many are picked. */
    public synchronized boolean pick(String id, boolean picked) {
        Map<String, Object> request = get(id);
        if (request == null) {
            return false;
        }
        if (picked) {
            long already = recent.stream().filter(other -> request.get("app").equals(other.get("app")) && Boolean.TRUE.equals(other.get("picked"))).count();
            if (already >= MAX_PICKED && !Boolean.TRUE.equals(request.get("picked"))) {
                return false;
            }
            request.put("picked", true);
        } else {
            request.remove("picked");
        }
        file.replace(new ArrayList<>(recent));
        return true;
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
        java.util.Set<String> names = new java.util.TreeSet<>(capturing.keySet());
        names.addAll(perMinute.keySet());
        names.addAll(slowMs.keySet());
        names.addAll(maxMb.keySet());
        for (String name : names) {
            Map<String, Object> line = Json.object("app", name, "capture", capturing.getOrDefault(name, true));
            if (perMinute.containsKey(name)) {
                line.put("perMinute", perMinute.get(name));
            }
            if (slowMs.containsKey(name)) {
                line.put("slowMs", slowMs.get(name));
            }
            if (maxMb.containsKey(name)) {
                line.put("maxMb", maxMb.get(name));
            }
            all.add(line);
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
            if (sent.get("values") instanceof List) {
                request.put("values", frames((List<Object>) sent.get("values")));
            }
        }
        for (String key : new String[] {"requestBody", "responseBody"}) {
            if (!Json.string(sent, key, "").isEmpty()) {
                request.put(key, clip(Json.string(sent, key, ""), 16000));
                String type = key.replace("Body", "Type");
                request.put(type, clip(Json.string(sent, type, ""), 100));
            }
        }
        if (sent.get("logs") instanceof List) {
            request.put("logs", logs((List<Object>) sent.get("logs")));
        }
        if (sent.get("calls") instanceof List) {
            request.put("calls", calls((List<Object>) sent.get("calls")));
        }
        if (sent.get("trace") instanceof Map) {
            Map<String, Object> trace = trace((Map<String, Object>) sent.get("trace"));
            request.put("trace", trace);
            Map<String, Object> command = traces.get(app);
            if (command != null && trace.get("id").equals(command.get("id")) && "waiting".equals(command.get("state"))) {
                command.put("state", "captured");
                command.put("requestId", request.get("id"));
            }
        }
        if (request.get("ms") instanceof Number && ((Number) request.get("ms")).longValue() >= slowMs(app)) {
            request.put("slow", true);
        }
        request.put("bytes", Json.write(request).length());
        file.append(request);
        if (recent.size() >= keep) {
            removeOldestUnpicked(null);
        }
        recent.addLast(request);
        enforceBudget(app);
    }

    private void removeOldestUnpicked(String app) {
        java.util.Iterator<Map<String, Object>> oldestFirst = recent.iterator();
        while (oldestFirst.hasNext()) {
            Map<String, Object> request = oldestFirst.next();
            if (!Boolean.TRUE.equals(request.get("picked")) && (app == null || app.equals(request.get("app")))) {
                oldestFirst.remove();
                return;
            }
        }
        if (app == null && !recent.isEmpty()) {
            recent.removeFirst(); // everything is picked: the limit is the limit
        }
    }

    /** Keeps an application within the megabytes it may take. The file is rewritten by the next purge. */
    private void enforceBudget(String app) {
        long limit = maxMb(app) * 1024L * 1024L;
        long used = 0;
        for (Map<String, Object> request : recent) {
            if (app.equals(request.get("app"))) {
                used += Json.number(request, "bytes", 0);
            }
        }
        boolean trimmed = false;
        while (used > limit) {
            long before = recent.size();
            java.util.Iterator<Map<String, Object>> oldestFirst = recent.iterator();
            boolean found = false;
            while (oldestFirst.hasNext()) {
                Map<String, Object> request = oldestFirst.next();
                if (app.equals(request.get("app")) && !Boolean.TRUE.equals(request.get("picked"))) {
                    used -= Json.number(request, "bytes", 0);
                    oldestFirst.remove();
                    found = true;
                    break;
                }
            }
            if (!found || recent.size() == before) {
                break;
            }
            trimmed = true;
        }
        if (trimmed) {
            file.replace(new ArrayList<>(recent));
        }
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
                boolean match = status.matches("[1-5][0-9][0-9]") ? code == Integer.parseInt(status) : "5xx".equals(status) ? code >= 500 : "4xx".equals(status) ? code >= 400 && code < 500
                        : "error".equals(status) ? threw : "ok".equals(status) ? code > 0 && code < 400 && !threw
                        : "slow".equals(status) ? Boolean.TRUE.equals(request.get("slow")) : "picked".equals(status) ? Boolean.TRUE.equals(request.get("picked")) : true;
                if (!match) {
                    continue;
                }
            }
            if (!method.isEmpty() && !method.equalsIgnoreCase(String.valueOf(request.get("method")))) {
                continue;
            }
            if (!needle.isEmpty() && !needle.equals(String.valueOf(code)) && !(request.get("path") + "?" + request.get("query")).toLowerCase(Locale.ROOT).contains(needle)) {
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

    /** A path with the parts that change from request to request replaced, so /orders/7 and /orders/8 are one endpoint. */
    static String endpoint(Object method, Object path) {
        String shape = String.valueOf(path).replaceAll("/[0-9]+(?=/|$)", "/{id}")
                .replaceAll("/[0-9a-fA-F]{8}-[0-9a-fA-F-]{27}(?=/|$)", "/{id}");
        return method + " " + shape;
    }

    /**
     * The database queries of an application's stored requests, put together: how often each ran, how long it took
     * in all, and whether one request ran it over and over. The worst by total time come first.
     */
    @SuppressWarnings("unchecked")
    public synchronized List<Map<String, Object>> queries(String app, int limit) {
        Map<String, Map<String, Object>> by = new LinkedHashMap<>();
        for (Map<String, Object> request : recent) {
            if (!app.equals(request.get("app")) || !(request.get("calls") instanceof List)) {
                continue;
            }
            Map<String, Integer> inThisRequest = new HashMap<>();
            for (Object item : (List<Object>) request.get("calls")) {
                Map<String, Object> call = (Map<String, Object>) item;
                String sql = Json.string(call, "sql", "");
                if (sql.isEmpty() || "http".equals(Json.string(call, "kind", ""))) {
                    continue;
                }
                Map<String, Object> entry = by.computeIfAbsent(sql, key -> {
                    Map<String, Object> created = new LinkedHashMap<>();
                    created.put("sql", key);
                    created.put("kind", Json.string(call, "kind", ""));
                    created.put("calls", 0L);
                    created.put("totalMs", 0L);
                    created.put("maxMs", 0L);
                    created.put("requests", 0L);
                    created.put("mostInOneRequest", 0L);
                    created.put("endpoints", new java.util.TreeSet<String>());
                    return created;
                });
                long ms = Json.number(call, "ms", 0);
                entry.put("calls", (Long) entry.get("calls") + 1);
                entry.put("totalMs", (Long) entry.get("totalMs") + ms);
                entry.put("maxMs", Math.max((Long) entry.get("maxMs"), ms));
                if (!entry.containsKey("site") && !Json.string(call, "site", "").isEmpty()) {
                    entry.put("site", Json.string(call, "site", ""));
                }
                if (((java.util.Set<String>) entry.get("endpoints")).size() < 5) {
                    ((java.util.Set<String>) entry.get("endpoints")).add(endpoint(request.get("method"), request.get("path")));
                }
                int times = inThisRequest.merge(sql, 1, Integer::sum);
                if (times == 1) {
                    entry.put("requests", (Long) entry.get("requests") + 1);
                }
                entry.put("mostInOneRequest", Math.max((Long) entry.get("mostInOneRequest"), (long) times));
            }
        }
        List<Map<String, Object>> found = new ArrayList<>(by.values());
        for (Map<String, Object> entry : found) {
            entry.put("endpoints", new ArrayList<>((java.util.Set<String>) entry.get("endpoints")));
            entry.put("oneByOne", (Long) entry.get("mostInOneRequest") >= 5 && "query".equals(entry.get("kind")));
        }
        found.sort((a, b) -> Long.compare((Long) b.get("totalMs"), (Long) a.get("totalMs")) != 0
                ? Long.compare((Long) b.get("totalMs"), (Long) a.get("totalMs")) : Long.compare((Long) b.get("calls"), (Long) a.get("calls")));
        return found.size() > limit ? new ArrayList<>(found.subList(0, limit)) : found;
    }

    /** What the screen shows about an application's requests as a whole. */
    public synchronized Map<String, Object> overview(String app) {
        long count = 0;
        long errors = 0;
        long ok = 0;
        long client = 0;
        long server = 0;
        long exceptions = 0;
        long hour = 0;
        long day = 0;
        long used = 0;
        long slow = 0;
        long picked = 0;
        String oldest = "";
        String oldestReceived = "";
        Instant now = Instant.now();
        for (Map<String, Object> request : recent) {
            if (app.equals(request.get("app"))) {
                count++;
                used += Json.number(request, "bytes", 0);
                slow += Boolean.TRUE.equals(request.get("slow")) ? 1 : 0;
                picked += Boolean.TRUE.equals(request.get("picked")) ? 1 : 0;
                double code = Json.number(request, "status", 0);
                errors += code >= 500 || request.containsKey("error") ? 1 : 0;
                ok += code > 0 && code < 400 && !request.containsKey("error") ? 1 : 0;
                client += code >= 400 && code < 500 ? 1 : 0;
                server += code >= 500 ? 1 : 0;
                exceptions += request.containsKey("error") ? 1 : 0;
                try {
                    Instant at = Instant.parse(String.valueOf(request.get("time")));
                    hour += at.isAfter(now.minus(Duration.ofHours(1))) ? 1 : 0;
                    day += at.isAfter(now.minus(Duration.ofDays(1))) ? 1 : 0;
                } catch (RuntimeException unreadable) {
                    // counted in the total only
                }
                if (oldest.isEmpty()) {
                    oldest = String.valueOf(request.get("time"));
                    oldestReceived = String.valueOf(request.get("received"));
                }
            }
        }
        return Json.object("capturing", capturing(app), "days", days, "count", count, "failed", errors, "oldest", oldest, "oldestReceived", oldestReceived,
                "ok", ok, "clientErrors", client, "serverErrors", server, "exceptions", exceptions, "lastHour", hour, "lastDay", day, "perMinute", perMinute(app),
                "slowMs", slowMs(app), "maxMb", maxMb(app), "usedKb", used / 1024, "slow", slow, "picked", picked);
    }

    /** Removes what is older than the days asked for. Runs at start and every few minutes. */
    public synchronized void purge() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(days));
        boolean removed = false;
        java.util.Iterator<Map<String, Object>> oldestFirst = recent.iterator();
        while (oldestFirst.hasNext()) {
            Map<String, Object> request = oldestFirst.next();
            if (Boolean.TRUE.equals(request.get("picked"))) {
                continue;
            }
            Instant at;
            try {
                at = Instant.parse(String.valueOf(request.get("received")));
            } catch (RuntimeException unreadable) {
                at = Instant.EPOCH;
            }
            if (at.isBefore(cutoff)) {
                oldestFirst.remove();
                removed = true;
            }
        }
        java.util.Set<String> apps = new java.util.HashSet<>();
        for (Map<String, Object> request : recent) {
            apps.add(String.valueOf(request.get("app")));
        }
        for (String app : apps) {
            enforceBudget(app);
        }
        if (removed || file.tail(keep + 1).size() > keep) {
            file.replace(new ArrayList<>(recent));
        }
    }

    private static Map<String, Object> summary(Map<String, Object> request) {
        Map<String, Object> shown = new LinkedHashMap<>();
        for (String key : new String[] {"id", "time", "received", "method", "path", "query", "status", "ms", "host", "error", "errorMessage", "slow", "picked"}) {
            if (request.containsKey(key)) {
                shown.put(key, request.get(key));
            }
        }
        return shown;
    }

    /** The database calls the application made while serving the request. */
    @SuppressWarnings("unchecked")
    private static List<Object> calls(List<Object> sent) {
        List<Object> calls = new ArrayList<>();
        for (Object item : sent) {
            if (item instanceof Map && calls.size() < 100) {
                Map<String, Object> source = (Map<String, Object>) item;
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("kind", clip(Json.string(source, "kind", ""), 10));
                call.put("sql", clip(Json.string(source, "sql", ""), 500));
                call.put("ms", Math.max(0, Math.round(Json.number(source, "ms", 0))));
                if (source.containsKey("at")) {
                    call.put("at", Math.max(0, Math.round(Json.number(source, "at", 0))));
                }
                if (source.containsKey("rows")) {
                    call.put("rows", Math.round(Json.number(source, "rows", 0)));
                }
                if (!Json.string(source, "error", "").isEmpty()) {
                    call.put("error", clip(Json.string(source, "error", ""), 200));
                }
                if (!Json.string(source, "site", "").isEmpty()) {
                    call.put("site", clip(Json.string(source, "site", ""), 200));
                }
                calls.add(call);
            }
        }
        return calls;
    }

    /** The lines the application logged while serving the request. */
    @SuppressWarnings("unchecked")
    private static List<Object> logs(List<Object> sent) {
        List<Object> lines = new ArrayList<>();
        for (Object item : sent) {
            if (item instanceof Map && lines.size() < 100) {
                Map<String, Object> source = (Map<String, Object>) item;
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("ms", Math.max(0, Math.round(Json.number(source, "ms", 0))));
                line.put("level", clip(Json.string(source, "level", ""), 10).toUpperCase(Locale.ROOT));
                line.put("logger", clip(Json.string(source, "logger", ""), 200));
                line.put("text", clip(Json.string(source, "text", ""), 500));
                if (!Json.string(source, "site", "").isEmpty()) {
                    line.put("site", clip(Json.string(source, "site", ""), 200));
                }
                lines.add(line);
            }
        }
        return lines;
    }

    /** The variables of each method an exception passed through, cut to a sensible size. */
    @SuppressWarnings("unchecked")
    private static List<Object> frames(List<Object> sent) {
        List<Object> frames = new ArrayList<>();
        for (Object item : sent) {
            if (!(item instanceof Map) || frames.size() >= 12) {
                continue;
            }
            Map<String, Object> source = (Map<String, Object>) item;
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("where", clip(Json.string(source, "where", ""), 200));
            frame.put("line", Math.max(0, Math.round(Json.number(source, "line", 0))));
            List<Object> vars = new ArrayList<>();
            if (source.get("vars") instanceof List) {
                for (Object variable : (List<Object>) source.get("vars")) {
                    if (variable instanceof List && ((List<Object>) variable).size() == 2 && vars.size() < 30) {
                        List<Object> pair = (List<Object>) variable;
                        vars.add(List.of(clip(String.valueOf(pair.get(0)), 100), clip(String.valueOf(pair.get(1)), 300)));
                    }
                }
            }
            frame.put("vars", vars);
            frames.add(frame);
        }
        return frames;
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
