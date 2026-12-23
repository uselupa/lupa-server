package dev.lupa.server.agents;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import dev.lupa.protocol.Json;

/** The agents that have reported in, grouped by application. An agent that goes quiet is shown as offline, then forgotten. */
public final class AgentDirectory {

    private static final long ONLINE_MILLIS = 10_000;
    private static final long FORGET_MILLIS = 3_600_000;

    private final Map<String, Agent> agents = new ConcurrentHashMap<>();

    public void seen(String id, String app, String host, long pid) {
        seen(id, app, host, pid, "");
    }

    public void seen(String id, String app, String host, long pid, String commit) {
        Agent agent = agents.computeIfAbsent(id, key -> new Agent(id, app, host, pid));
        agent.lastSeen = System.currentTimeMillis();
        if (commit != null && commit.matches("[0-9a-f]{7,40}")) {
            agent.commit = commit.substring(0, 7);
        }
    }

    /** The commits the running instances of an application say they were built from; usually one. */
    public List<Object> commits(String app) {
        long now = System.currentTimeMillis();
        java.util.Set<String> found = new java.util.TreeSet<>();
        for (Agent agent : agents.values()) {
            if (agent.app.equals(app) && now - agent.lastSeen <= ONLINE_MILLIS && !agent.commit.isEmpty()) {
                found.add(agent.commit);
            }
        }
        return new ArrayList<>(found);
    }

    private final java.util.Set<String> dismissed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Someone disconnected this instance: it is forgotten, and told to stop the next time it calls. */
    public boolean dismiss(String id) {
        if (agents.remove(id) == null) {
            return false;
        }
        dismissed.add(id);
        return true;
    }

    public boolean dismissed(String id) {
        return dismissed.contains(id);
    }

    public boolean known(String id) {
        return agents.containsKey(id);
    }

    /** True while the instance keeps calling. */
    public boolean online(String id) {
        Agent agent = agents.get(id);
        return agent != null && System.currentTimeMillis() - agent.lastSeen <= ONLINE_MILLIS;
    }

    /** One entry per application, each with its agents. */
    public List<Map<String, Object>> applications() {
        long now = System.currentTimeMillis();
        agents.values().removeIf(agent -> now - agent.lastSeen > FORGET_MILLIS);
        Map<String, List<Object>> byApp = new TreeMap<>();
        for (Agent agent : agents.values()) {
            byApp.computeIfAbsent(agent.app, key -> new ArrayList<>()).add(Json.object(
                    "agent", agent.id, "host", agent.host, "pid", agent.pid, "commit", agent.commit,
                    "online", now - agent.lastSeen <= ONLINE_MILLIS,
                    "lastSeen", Instant.ofEpochMilli(agent.lastSeen).toString()));
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, List<Object>> entry : byApp.entrySet()) {
            result.add(Json.object("app", entry.getKey(), "agents", entry.getValue()));
        }
        return result;
    }

    private static final class Agent {
        final String id;
        final String app;
        final String host;
        final long pid;
        volatile long lastSeen;
        volatile String commit = "";

        Agent(String id, String app, String host, long pid) {
            this.id = id;
            this.app = app;
            this.host = host;
            this.pid = pid;
        }
    }
}
