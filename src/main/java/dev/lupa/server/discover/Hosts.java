package dev.lupa.server.discover;

import dev.lupa.protocol.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The machines where a Lupa host agent runs. Each one tells the server, every few seconds, which
 * programs run there; the server keeps the latest list and hands back the programs someone asked,
 * from the web screen, to have connected. The host agent then loads the agent into them.
 */
public final class Hosts {
    private static final long GONE_AFTER_MS = 15_000;

    private static final class Host {
        String name;
        String user;
        Map<String, Object> report;
        long seen;
        final List<Object> wanted = new ArrayList<>();
        final Map<Long, String> problems = new LinkedHashMap<>();
    }

    private final Map<String, Host> hosts = new LinkedHashMap<>();

    /** A host agent reports. Returns the programs it is asked to connect now: [{pid, app}]. */
    public synchronized List<Object> report(String id, String name, String user, Map<String, Object> report, List<Object> results) {
        Host host = hosts.computeIfAbsent(id, unused -> new Host());
        host.name = name;
        host.user = user;
        host.report = report;
        host.seen = System.currentTimeMillis();
        for (Object result : results) {
            @SuppressWarnings("unchecked")
            Map<String, Object> one = (Map<String, Object>) result;
            String problem = Json.string(one, "problem", "");
            if (problem.isEmpty()) {
                host.problems.remove(Json.number(one, "pid", 0));
            } else {
                host.problems.put(Json.number(one, "pid", 0), problem);
            }
        }
        List<Object> now = new ArrayList<>(host.wanted);
        host.wanted.clear();
        return now;
    }

    /** The machines heard from lately: [{id, host, user, available, why, processes}], each process with any problem from the last try. */
    public synchronized List<Object> list() {
        List<Object> live = new ArrayList<>();
        long now = System.currentTimeMillis();
        hosts.values().removeIf(host -> now - host.seen > 20 * GONE_AFTER_MS);
        for (Map.Entry<String, Host> entry : hosts.entrySet()) {
            Host host = entry.getValue();
            if (now - host.seen > GONE_AFTER_MS) {
                continue;
            }
            List<Object> processes = new ArrayList<>();
            for (Object process : Json.list(host.report, "processes")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> one = new LinkedHashMap<>((Map<String, Object>) process);
                long pid = Json.number(one, "pid", 0);
                if (host.problems.containsKey(pid)) {
                    one.put("problem", host.problems.get(pid));
                }
                processes.add(one);
            }
            live.add(Json.object("id", entry.getKey(), "host", host.name, "user", host.user, "available", !Boolean.FALSE.equals(host.report.get("available")),
                    "why", Json.string(host.report, "why", ""), "processes", processes));
        }
        return live;
    }

    /** Someone picked a program on that machine. Null if it was passed on, else a sentence. */
    public synchronized String ask(String id, long pid, String app) {
        Host host = hosts.get(id);
        if (host == null || System.currentTimeMillis() - host.seen > GONE_AFTER_MS) {
            return "the agent on that machine has not been heard from; is it still running?";
        }
        boolean listed = false;
        for (Object process : Json.list(host.report, "processes")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> one = (Map<String, Object>) process;
            listed |= Json.number(one, "pid", -1) == pid && ("java".equals(one.get("language")) || Boolean.TRUE.equals(one.get("joinable")));
        }
        if (!listed) {
            return "process " + pid + " is not a program the agent on " + host.name + " can connect";
        }
        host.problems.remove(pid);
        String language = "java";
        for (Object process : Json.list(host.report, "processes")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> one = (Map<String, Object>) process;
            language = Json.number(one, "pid", -1) == pid ? Json.string(one, "language", "java") : language;
        }
        host.wanted.add(Json.object("pid", pid, "app", app, "language", language));
        return null;
    }
}
