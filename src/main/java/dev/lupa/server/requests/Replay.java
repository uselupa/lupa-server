package dev.lupa.server.requests;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * Sends a stored request again to a test environment an administrator has listed, and says how the answer
 * compares with what happened the first time. Nothing is ever sent anywhere that is not on the list, and a
 * request that changes data is sent only to a target that was marked as having its own test data.
 */
public final class Replay {

    /** Header names the HTTP client sets itself or that would only confuse the target. */
    private static final Set<String> SKIPPED = Set.of("host", "content-length", "connection", "expect", "upgrade", "transfer-encoding", "keep-alive", "te", "trailer");
    private static final int MAX_BATCH = 100;

    private final JsonLines file;
    private final Map<String, Map<String, Object>> targets = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> checks = new ConcurrentHashMap<>();
    private final RequestLog log;
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(4)).build();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "lupa-replay");
        thread.setDaemon(true);
        return thread;
    });

    public Replay(JsonLines file, RequestLog log) {
        this.file = file;
        this.log = log;
        for (Map<String, Object> line : file.tail(1000)) {
            String id = Json.string(line, "id", "");
            if (Boolean.TRUE.equals(line.get("removed"))) {
                targets.remove(id);
            } else if (!id.isEmpty()) {
                targets.put(id, line);
            }
        }
    }

    // ---- the list of places a request may be sent to

    /** The targets of an application, without their tokens. */
    public List<Map<String, Object>> targets(String app) {
        List<Map<String, Object>> found = new ArrayList<>();
        for (Map<String, Object> target : targets.values()) {
            if (app.equals(Json.string(target, "app", ""))) {
                found.add(visible(target));
            }
        }
        found.sort((a, b) -> Json.string(a, "name", "").compareTo(Json.string(b, "name", "")));
        return found;
    }

    private static Map<String, Object> visible(Map<String, Object> target) {
        Map<String, Object> shown = new LinkedHashMap<>(target);
        shown.put("token", Json.string(target, "token", "").isEmpty() ? "" : "set");
        return shown;
    }

    /** Adds a target. Returns an error text, or null when it was added. */
    public synchronized String add(Map<String, Object> request, Map<String, Object>[] created) {
        String app = Json.string(request, "app", "");
        String name = Json.string(request, "name", "").trim();
        String url = Json.string(request, "url", "").trim();
        if (name.isEmpty() || name.length() > 60) {
            return "give the target a name of up to 60 characters";
        }
        if (!Boolean.TRUE.equals(request.get("testEnvironment"))) {
            return "confirm that this is a test environment, not production ('testEnvironment': true)";
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (RuntimeException invalid) {
            return "the address is not valid";
        }
        if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getUserInfo() != null
                || (uri.getRawPath() != null && uri.getRawPath().length() > 1) || uri.getRawQuery() != null) {
            return "use only the address of the server, like https://orders-test.internal:8080, without a path";
        }
        String id = "t-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> target = Json.object("id", id, "app", app, "name", name,
                "url", uri.getScheme() + "://" + uri.getAuthority(), "token", Json.string(request, "token", ""),
                "allowChanges", Boolean.TRUE.equals(request.get("allowChanges")), "created", Instant.now().toString());
        targets.put(id, target);
        file.append(target);
        created[0] = visible(target);
        return null;
    }

    public synchronized boolean remove(String app, String id) {
        Map<String, Object> target = targets.get(id);
        if (target == null || !app.equals(Json.string(target, "app", ""))) {
            return false;
        }
        targets.remove(id);
        file.append(Json.object("id", id, "app", app, "removed", true));
        return true;
    }

    public Map<String, Object> target(String id) {
        return targets.get(id);
    }

    // ---- sending one request again

    /** Sends one stored request to a target and compares the answer. Never throws. */
    public Map<String, Object> one(Map<String, Object> stored, Map<String, Object> target) {
        return one(stored, target, false);
    }

    /** How many statements that change data the request ran last time, from the database calls Lupa recorded. */
    @SuppressWarnings("unchecked")
    static int writes(Map<String, Object> stored) {
        int count = 0;
        if (stored.get("calls") instanceof List) {
            for (Object item : (List<Object>) stored.get("calls")) {
                if (item instanceof Map) {
                    Map<String, Object> call = (Map<String, Object>) item;
                    String kind = Json.string(call, "kind", "");
                    String sql = Json.string(call, "sql", "").trim().toLowerCase(Locale.ROOT);
                    if (kind.equals("update") || kind.equals("batch") || sql.startsWith("insert") || sql.startsWith("update") || sql.startsWith("delete") || sql.startsWith("merge")) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    /** As {@link #one(Map, Map)}; {@code confirmWrites} says the person agreed to run a request that changed data last time. */
    public Map<String, Object> one(Map<String, Object> stored, Map<String, Object> target, boolean confirmWrites) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("request", stored.get("id"));
        result.put("method", stored.get("method"));
        result.put("path", stored.get("path"));
        result.put("target", Json.string(target, "name", ""));
        long was = Json.number(stored, "status", 0);
        result.put("wasStatus", was);
        String method = Json.string(stored, "method", "GET").toUpperCase(Locale.ROOT);
        boolean changes = !(method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS"));
        String body = Json.string(stored, "requestBody", "");
        if (changes && !Boolean.TRUE.equals(target.get("allowChanges"))) {
            return blocked(result, "This target is not marked as having its own test data, so a " + method + " is not sent. Only reads are.");
        }
        if (changes && body.isEmpty() && !"DELETE".equals(method)) {
            return blocked(result, "The body of this " + method + " was not stored, so it cannot be sent again.");
        }
        int wrote = writes(stored);
        if (wrote > 0 && !confirmWrites) {
            result.put("writes", wrote);
            return blocked(result, "Last time this request ran " + wrote + " statement" + (wrote == 1 ? " that changes" : "s that change") + " data. Confirm to send it to " + Json.string(target, "name", "") + ".");
        }
        String query = Json.string(stored, "query", "");
        boolean masked = query.contains("***") || body.contains("***");
        String address = Json.string(target, "url", "") + Json.string(stored, "path", "") + (query.isEmpty() ? "" : "?" + query);
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(8));
            if (stored.get("headers") instanceof Map) {
                for (Map.Entry<?, ?> header : ((Map<?, ?>) stored.get("headers")).entrySet()) {
                    String name = String.valueOf(header.getKey());
                    if (!SKIPPED.contains(name.toLowerCase(Locale.ROOT)) && !name.toLowerCase(Locale.ROOT).equals("authorization")) {
                        try {
                            builder.header(name, String.valueOf(header.getValue()));
                        } catch (IllegalArgumentException refused) {
                            // a header the client does not allow
                        }
                    }
                }
            }
            String token = Json.string(target, "token", "");
            if (!token.isEmpty()) {
                builder.header("Authorization", "Bearer " + token);
            }
            builder.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            long started = System.nanoTime();
            HttpResponse<String> answer = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            result.put("ms", (System.nanoTime() - started) / 1_000_000);
            result.put("nowStatus", answer.statusCode());
            String text = answer.body() == null ? "" : answer.body();
            result.put("nowBody", text.length() > 4000 ? text.substring(0, 4000) : text);
            result.put("masked", masked);
            String wasBody = Json.string(stored, "responseBody", "");
            if (!wasBody.isEmpty()) {
                result.put("wasBody", wasBody.length() > 4000 ? wasBody.substring(0, 4000) : wasBody);
            }
            classify(result, was, answer.statusCode(), wasBody, text, masked);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unreachable(result, "interrupted");
        } catch (Exception failed) {
            return unreachable(result, failed.getClass().getSimpleName() + ": " + String.valueOf(failed.getMessage()));
        }
        return result;
    }

    /**
     * exact: the same status and, where both bodies are known, the same body. diverged: it answers, but differently.
     * notReproduced: the first time it failed and now it does not. unreachable and blocked: nothing was compared.
     */
    private static void classify(Map<String, Object> result, long was, int now, String wasBody, String nowBody, boolean masked) {
        boolean wasFailure = was >= 500;
        if (wasFailure && now < 500) {
            result.put("outcome", "notReproduced");
            result.put("note", "It failed before and answers " + now + " now.");
        } else if (now == was && (wasBody.isEmpty() || sameBody(wasBody, nowBody))) {
            result.put("outcome", "exact");
            result.put("note", wasFailure ? "It fails the same way." : "Same status" + (wasBody.isEmpty() ? "." : " and same body."));
        } else {
            result.put("outcome", "diverged");
            result.put("note", now != was ? "Status was " + was + ", now " + now + "." : "Same status, different body.");
        }
        if (masked) {
            result.put("caution", "Values hidden when the request was stored were sent as ***, so a difference may come from that.");
        }
    }

    /** True if two bodies say the same: JSON is compared by content, and a value that was hidden when stored matches anything. */
    @SuppressWarnings("unchecked")
    private static boolean sameBody(String was, String now) {
        if (was.equals(now)) {
            return true;
        }
        try {
            return same(Json.parseObject(was), Json.parseObject(now));
        } catch (RuntimeException notJson) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean same(Object was, Object now) {
        if ("***".equals(was)) {
            return true;
        }
        if (was instanceof Map && now instanceof Map) {
            Map<String, Object> a = (Map<String, Object>) was;
            Map<String, Object> b = (Map<String, Object>) now;
            if (!a.keySet().equals(b.keySet())) {
                return false;
            }
            for (Map.Entry<String, Object> entry : a.entrySet()) {
                if (!same(entry.getValue(), b.get(entry.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (was instanceof List && now instanceof List) {
            List<Object> a = (List<Object>) was;
            List<Object> b = (List<Object>) now;
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!same(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return java.util.Objects.equals(was, now);
    }

    private static Map<String, Object> blocked(Map<String, Object> result, String why) {
        result.put("outcome", "blocked");
        result.put("note", why);
        return result;
    }

    private static Map<String, Object> unreachable(Map<String, Object> result, String why) {
        result.put("outcome", "unreachable");
        result.put("note", "The target did not answer: " + why);
        return result;
    }

    // ---- sending every failed request of the last days

    /** Starts a regression check and returns its id; the check runs in the background. */
    public Map<String, Object> startCheck(String app, Map<String, Object> target, int days) {
        String id = "c-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> check = new ConcurrentHashMap<>();
        check.put("id", id);
        check.put("app", app);
        check.put("target", Json.string(target, "name", ""));
        check.put("state", "running");
        check.put("days", days);
        check.put("started", Instant.now().toString());
        check.put("done", 0);
        check.put("total", 0);
        check.put("results", new java.util.concurrent.CopyOnWriteArrayList<Map<String, Object>>());
        checks.put(id, check);
        if (checks.size() > 20) {
            checks.keySet().stream().sorted().limit(checks.size() - 20L).forEach(checks::remove);
        }
        worker.execute(() -> runCheck(check, app, target, days));
        return summary(check);
    }

    @SuppressWarnings("unchecked")
    private void runCheck(Map<String, Object> check, String app, Map<String, Object> target, int days) {
        try {
            String since = Instant.now().minus(Duration.ofDays(days)).toString();
            List<Map<String, Object>> failed = log.list(app, "error", "", "", since, MAX_BATCH);
            check.put("total", failed.size());
            List<Map<String, Object>> results = (List<Map<String, Object>>) check.get("results");
            for (Map<String, Object> row : failed) {
                Map<String, Object> stored = log.get(Json.string(row, "id", ""));
                if (stored != null) {
                    Map<String, Object> result = one(stored, target);
                    result.remove("nowBody");
                    result.remove("wasBody");
                    results.add(result);
                }
                check.put("done", results.size());
            }
            check.put("state", "done");
        } catch (RuntimeException failedCheck) {
            check.put("state", "failed");
            check.put("note", String.valueOf(failedCheck.getMessage()));
        }
        check.put("finished", Instant.now().toString());
    }

    public Map<String, Object> check(String id) {
        Map<String, Object> check = checks.get(id);
        return check == null ? null : summary(check);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> check) {
        Map<String, Object> shown = new LinkedHashMap<>(check);
        int exact = 0;
        int diverged = 0;
        int fixed = 0;
        int other = 0;
        for (Map<String, Object> result : (List<Map<String, Object>>) check.get("results")) {
            switch (Json.string(result, "outcome", "")) {
                case "exact": exact++; break;
                case "diverged": diverged++; break;
                case "notReproduced": fixed++; break;
                default: other++;
            }
        }
        shown.put("stillWrong", exact);
        shown.put("diverged", diverged);
        shown.put("fixed", fixed);
        shown.put("couldNotCheck", other);
        shown.put("results", new ArrayList<>((List<Map<String, Object>>) check.get("results")));
        return shown;
    }
}
