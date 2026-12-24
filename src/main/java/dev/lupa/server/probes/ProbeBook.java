package dev.lupa.server.probes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/**
 * The probes users have asked for, per application, and what each agent reports about them.
 * A probe is handed to agents until it is removed or its lifetime ends, whichever comes first,
 * so an agent that starts later never receives a stale request.
 */
public final class ProbeBook {

    private static final Pattern NAME = Pattern.compile("[A-Za-z_$][\\w$]*(\\.[A-Za-z_$][\\w$]*)*");
    private static final Pattern PATH = Pattern.compile(
            "[A-Za-z_$][\\w$]*(\\[\\d{1,9}\\])*(\\.[A-Za-z_$][\\w$]*(\\(\\))?(\\[\\d{1,9}\\])*)*");
    private static final Pattern APP = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern JDK_CLASS = Pattern.compile("(java|javax|jdk|sun|com\\.sun)\\..*");

    private static final String CODE_CHANGED = "CODE_CHANGED";

    private final JsonLines file;
    private final Map<String, Map<String, Object>> probes = new LinkedHashMap<>();
    private final Map<String, Map<String, Map<String, Object>>> reports = new LinkedHashMap<>(); // probe -> agent -> state
    private long sequence;

    public ProbeBook(JsonLines file) {
        this.file = file;
        for (Map<String, Object> probe : file.tail(Integer.MAX_VALUE)) {
            String id = Json.string(probe, "id", "");
            if (!id.isEmpty()) {
                probes.put(id, probe);
                sequence = Math.max(sequence, Json.number(probe, "number", 0));
            }
        }
    }

    /**
     * Makes new watches start after this number. Without it, a server restarted with no watches left
     * would count from one again, and old captures would show up under a new watch.
     */
    public synchronized void startAfter(long number) {
        sequence = Math.max(sequence, number);
    }

    public static boolean validApp(String app) {
        return app != null && APP.matcher(app).matches();
    }

    /** Validates and stores a request. Throws {@link IllegalArgumentException} with a message for the user. */
    public synchronized Map<String, Object> create(Map<String, Object> request, String user) {
        String app = Json.string(request, "app", null);
        if (!validApp(app)) {
            throw new IllegalArgumentException("'app' is required: letters, digits, dot, dash and underscore");
        }
        String kind = Json.string(request, "kind", "line");
        if (!"line".equals(kind) && !"exception".equals(kind)) {
            throw new IllegalArgumentException("'kind' must be 'line' or 'exception'");
        }
        String className = Json.string(request, "class", "");
        if (!NAME.matcher(className).matches()) {
            throw new IllegalArgumentException("'class' must be a fully qualified class name");
        }
        if (JDK_CLASS.matcher(className).matches()) {
            throw new IllegalArgumentException("JDK classes cannot be instrumented");
        }
        long line = "exception".equals(kind) ? 0 : Json.number(request, "line", -1);
        if ("line".equals(kind) && line < 1) {
            throw new IllegalArgumentException("'line' must be a positive line number");
        }
        List<Object> expressions = new ArrayList<>();
        if ("line".equals(kind)) {
            for (Object expression : Json.list(request, "expr")) {
                String text = String.valueOf(expression).trim();
                if (text.isEmpty()) {
                    continue;
                }
                if (!PATH.matcher(text).matches()) {
                    throw new IllegalArgumentException("'" + text + "' is not a readable path such as order.total, items[0].price or items.size()");
                }
                expressions.add(text);
            }
        }
        if ("exception".equals(kind)) {
            for (Map<String, Object> existing : active(app)) {
                if ("exception".equals(existing.get("kind")) && className.equals(existing.get("class"))) {
                    throw new IllegalArgumentException("exceptions of " + className + " are already being watched in " + app);
                }
            }
        }
        // The agent parses the condition and refuses what it cannot read; here it is only kept in bounds.
        String when = Json.string(request, "when", "").trim();
        if (when.length() > 200) {
            throw new IllegalArgumentException("the condition is longer than 200 characters");
        }
        if (!when.isEmpty() && "exception".equals(kind)) {
            throw new IllegalArgumentException("a condition applies to a line, not to an exception watch");
        }
        // A block watch reports at every line from 'line' to 'endLine', so it gets more room by default.
        long endLine = "exception".equals(kind) ? 0 : Json.number(request, "endLine", 0);
        if (endLine != 0 && (endLine <= line || endLine - line > 60)) {
            throw new IllegalArgumentException("'endLine' must be after 'line' and at most 60 lines away");
        }
        boolean block = endLine > line;
        long rate = clamp(Json.number(request, "rate", 100), 1, 100);
        long maxHits = clamp(Json.number(request, "maxHits", "exception".equals(kind) ? 200 : 1000), 1, 1000);
        long ttl = clamp(Json.number(request, "ttl", 600), 1, 3600);
        // Optional: only these agents. Empty means every instance of the application.
        List<Object> instances = new ArrayList<>();
        for (Object instance : Json.list(request, "instances")) {
            String id = String.valueOf(instance).trim();
            if (!id.isEmpty() && id.length() <= 64 && instances.size() < 50) {
                instances.add(id);
            }
        }
        // A short name for people, such as the method that was picked on the web screen.
        String label = Json.string(request, "label", "").replaceAll("[\\p{Cntrl}]", " ").trim();
        label = label.length() > 80 ? label.substring(0, 80) : label;
        long number = ++sequence;
        Instant createdAt = Instant.now();
        Map<String, Object> probe = Json.object("id", "p" + number, "number", number, "app", app, "kind", kind,
                "class", className, "line", line, "endLine", endLine, "expr", expressions, "when", when, "rate", rate, "instances", instances,
                "maxHits", maxHits, "ttl", ttl, "label", label,
                "createdBy", user, "createdAt", createdAt.toString(),
                "expiresAt", createdAt.plusSeconds(ttl).toString());
        probes.put("p" + number, probe);
        save();
        return view(probe, agent -> true);
    }

    public synchronized Map<String, Object> remove(String id) {
        Map<String, Object> probe = probes.remove(id);
        reports.remove(id);
        if (probe != null) {
            save();
        }
        return probe;
    }

    /** What agents of this application should have installed right now. */
    public synchronized List<Map<String, Object>> active(String app) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> probe : probes.values()) {
            if (app.equals(probe.get("app")) && !expired(probe)) {
                result.add(probe);
            }
        }
        return result;
    }

    /** What one agent should have installed: probes of its application that are meant for it. */
    public synchronized List<Map<String, Object>> active(String app, String agent) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> probe : active(app)) {
            List<Object> instances = Json.list(probe, "instances");
            if ((instances.isEmpty() || instances.contains(agent)) && !codeChanged(Json.string(probe, "id", ""), agent)) {
                result.add(probe);
            }
        }
        return result;
    }

    /**
     * Stores what one agent says about one probe. Reports for probes of another application are ignored.
     *
     * @param code a short text that stands for the watched code, or empty when the agent does not send one. The first one is
     *             the code the probe was set on. An instance with other code there runs another version: what it captures
     *             on these line numbers belongs to other code.
     */
    public synchronized void report(String app, String agent, String probeId, String status, long hits, String note, String code) {
        Map<String, Object> probe = probes.get(probeId);
        if (probe == null || !app.equals(probe.get("app"))) {
            return;
        }
        String first = Json.string(probe, "code", "");
        if (first.isEmpty() && !code.isEmpty()) {
            probe.put("code", code);
            save();
        } else if (otherCode(first, code)) {
            reports.computeIfAbsent(probeId, key -> new LinkedHashMap<>()).put(agent, Json.object("agent", agent, "status", CODE_CHANGED,
                    "hits", 0L, "note", "this instance runs other code on these lines"));
            return;
        }
        Map<String, Map<String, Object>> byAgent = reports.computeIfAbsent(probeId, key -> new LinkedHashMap<>());
        byAgent.put(agent, Json.object("agent", agent, "status", status, "hits", hits, "note", note));
        // The hit budget belongs to the probe as a whole. Once the instances together have used it
        // up, the probe ends for all of them. Instances report every two seconds, so the total can
        // run a little over.
        long total = 0;
        for (Map<String, Object> report : byAgent.values()) {
            total += Json.number(report, "hits", 0);
        }
        if (total >= Json.number(probe, "maxHits", Long.MAX_VALUE) && !expired(probe)) {
            probe.put("expiresAt", Instant.now().toString());
            probe.put("ended", "limit");
            save();
        }
    }

    /** "java:1a2b" and "java:3c4d" are different code; a text of another kind cannot be compared. */
    private static boolean otherCode(String first, String now) {
        return !now.isEmpty() && !first.isEmpty() && !first.equals(now)
                && first.substring(0, first.indexOf(':') + 1).equals(now.substring(0, now.indexOf(':') + 1));
    }

    /** Whether this instance runs other code on the lines of the probe than the code the probe was set on. */
    public synchronized boolean codeChanged(String probeId, String agent) {
        Map<String, Object> report = reports.getOrDefault(probeId, Map.of()).get(agent);
        return report != null && CODE_CHANGED.equals(report.get("status"));
    }

    /** Ends the probes whose code is not running any more: an instance with other code is there, and none with theirs. */
    public synchronized void endWhereCodeChanged(String app, Predicate<String> online) {
        for (Map<String, Object> probe : active(app)) {
            boolean changed = false;
            boolean stillThere = false;
            for (Map<String, Object> report : reports.getOrDefault(Json.string(probe, "id", ""), Map.of()).values()) {
                boolean other = CODE_CHANGED.equals(report.get("status"));
                changed |= other;
                stillThere |= !other && online.test(Json.string(report, "agent", ""));
            }
            if (changed && !stillThere) {
                probe.put("expiresAt", Instant.now().toString());
                probe.put("ended", "changed");
                save();
            }
        }
    }

    /** The application a probe belongs to, or null if there is no such probe. */
    public synchronized String appOf(String probeId) {
        Map<String, Object> probe = probes.get(probeId);
        return probe == null ? null : Json.string(probe, "app", null);
    }

    /** Whether a probe with this id exists or existed: its captures can outlive it. */
    public synchronized boolean given(String id) {
        return id != null && id.matches("p[1-9]\\d{0,14}") && Long.parseLong(id.substring(1)) <= sequence;
    }

    public synchronized boolean belongsTo(String probeId, String app) {
        Map<String, Object> probe = probes.get(probeId);
        return probe != null && app.equals(probe.get("app"));
    }

    public synchronized List<Map<String, Object>> all() {
        return all(agent -> true);
    }

    /**
     * Every probe as shown to users. {@code online} says whether an instance is connected now: a probe that only
     * instances that have gone had installed is waiting for agents, not active.
     */
    public synchronized List<Map<String, Object>> all(Predicate<String> online) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> probe : probes.values()) {
            result.add(view(probe, online));
        }
        return result;
    }

    /**
     * The probe this request would only repeat: running, by the same person, on the same lines with the same
     * condition, expressions and instances. Null if there is none, or if the request is not a valid line probe.
     */
    public synchronized Map<String, Object> running(Map<String, Object> request, String user) {
        if (!"line".equals(Json.string(request, "kind", "line"))) {
            return null; // a second exception watch is refused with its own message
        }
        for (Map<String, Object> probe : active(Json.string(request, "app", ""))) {
            if ("line".equals(probe.get("kind")) && user.equals(probe.get("createdBy"))
                    && Json.string(request, "class", "").equals(probe.get("class"))
                    && Json.number(request, "line", -1) == Json.number(probe, "line", 0)
                    && Json.number(request, "endLine", 0) == Json.number(probe, "endLine", 0)
                    && Json.string(request, "when", "").trim().equals(Json.string(probe, "when", ""))
                    && texts(request, "expr").equals(texts(probe, "expr"))
                    && !refused(probe)
                    && new java.util.HashSet<>(texts(request, "instances")).equals(new java.util.HashSet<>(texts(probe, "instances")))) {
                return view(probe, agent -> true);
            }
        }
        return null;
    }

    /** True when instances have answered and none of them could put the probe in place: asking again is worth a new try. */
    private boolean refused(Map<String, Object> probe) {
        Map<String, Map<String, Object>> answers = reports.getOrDefault(Json.string(probe, "id", ""), Map.of());
        return !answers.isEmpty() && answers.values().stream()
                .noneMatch(report -> "ACTIVE".equals(report.get("status")) || "PENDING".equals(report.get("status")));
    }

    private static List<String> texts(Map<String, Object> from, String name) {
        List<String> result = new ArrayList<>();
        for (Object item : Json.list(from, name)) {
            String text = String.valueOf(item).trim();
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return result;
    }

    /** A probe as shown to users: the request, an overall status, total hits and the per-agent reports. */
    private Map<String, Object> view(Map<String, Object> probe, Predicate<String> online) {
        Map<String, Object> view = new LinkedHashMap<>(probe);
        view.remove("number");
        view.remove("code");
        List<Object> agents = new ArrayList<>();
        long hits = 0;
        boolean active = false;
        boolean connected = false;
        for (Map<String, Object> report : reports.getOrDefault(Json.string(probe, "id", ""), Map.of()).values()) {
            agents.add(report);
            hits += Json.number(report, "hits", 0);
            boolean here = online.test(Json.string(report, "agent", ""));
            connected |= here;
            active |= here && "ACTIVE".equals(report.get("status"));
        }
        view.put("status", expired(probe) ? "EXPIRED" : !connected ? "WAITING_FOR_AGENTS" : active ? "ACTIVE" : "NOT_ACTIVE");
        view.put("hits", hits);
        view.put("agents", agents);
        return view;
    }

    private static boolean expired(Map<String, Object> probe) {
        try {
            return Instant.now().isAfter(Instant.parse(Json.string(probe, "expiresAt", "")));
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    private void save() {
        file.replace(new ArrayList<>(probes.values()));
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }
}
