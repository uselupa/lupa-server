package dev.lupa.server.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.lupa.protocol.Json;
import dev.lupa.server.agents.AgentDirectory;
import dev.lupa.server.audit.AuditLog;
import dev.lupa.server.events.EventLog;
import dev.lupa.server.probes.ProbeBook;
import dev.lupa.server.requests.RequestLog;

/**
 * The server's HTTP interface.
 *
 * <pre>
 * For agents (header X-Lupa-Agent-Key):
 *   POST   /agent/sync      report probe states and events, receive the wanted probes
 *
 * For people and tools (header Authorization: Bearer &lt;token&gt;):
 *   GET    /apps            applications and their agents
 *   POST   /probes          create a probe for every agent of an application
 *   GET    /probes          all probes with per-agent status
 *   DELETE /probes/{id}     remove a probe everywhere
 *   GET    /events          captured values (?app=..&amp;probe=..&amp;limit=..)
 *   GET    /requests        the web requests an application served, newest first (?app=..&status=5xx|4xx|error|ok&method=..&q=..&since=..&limit=..)
 *   GET    /requests/{id}   one request with everything that was kept
 *   GET    /requests/settings?app=..   whether requests are kept, for how many days, how many there are
 *   POST   /requests/settings          {app, capture} start or stop keeping an application's requests
 *   POST   /requests/settings          {days} how many days requests are kept (administrators only, 1 to 14)
 *   GET    /audit           who created, removed and read what
 *   GET    /me              the user behind the token and what they may do
 *   GET    /classes         class names of an application that match ?q=, for picking one
 *
 * Open: GET /health, and the web screen at / (it asks for a token before it shows anything)
 *
 * A user may be limited to some applications and to reading; see {@link User}.
 * </pre>
 */
public final class HttpApi {

    private static final int MAX_BODY = 4_000_000;
    private static final int MAX_EVENTS_PER_SYNC = 500;
    /** The most captures one answer of /events holds: a screen that opens a watch counts its runs from these. */
    private static final int MOST_EVENTS_READ = 1000;
    private static final int MAX_REQUESTS_PER_SYNC = 500;

    private final ProbeBook probes;
    private final EventLog events;
    private final AuditLog audit;
    private final AgentDirectory agents;
    private final Users users;
    private final Accounts accounts;
    private volatile dev.lupa.server.settings.MaskingSettings masking;
    private final Map<String, Map<String, Object>> outlines = new java.util.concurrent.ConcurrentHashMap<>(); // app|class -> outline
    private final Map<String, java.util.Set<String>> wantedOutlines = new java.util.concurrent.ConcurrentHashMap<>(); // app -> classes
    private final Map<String, java.util.TreeSet<String>> classesByApp = new java.util.concurrent.ConcurrentHashMap<>();
    private final String agentKey;
    private final ReadThrottle reads = new ReadThrottle();
    private volatile ClientAddress clients = ClientAddress.DIRECT;
    private volatile RequestLog requestLog;
    private volatile java.util.Set<String> allowedOrigins = java.util.Set.of();

    public HttpApi(ProbeBook probes, EventLog events, AuditLog audit, AgentDirectory agents,
                   Users users, Accounts accounts, String agentKey) {
        this.accounts = accounts;
        this.probes = probes;
        this.events = events;
        this.audit = audit;
        this.agents = agents;
        this.users = users;
        this.agentKey = agentKey;
        accounts.watcher((name, address, locked) -> {
            String who = name == null ? "(unknown name)" : name;
            audit.record(who, "session.refused", "wrong password, from " + address);
            if (locked) {
                audit.record(who, "session.locked", "too many wrong passwords from " + address + "; locked for a minute");
            }
        });
    }

    /**
     * Web pages served from another address may call this server. Only the exact origins given here are
     * answered; there is no wildcard, and the token travels in a header, never in a cookie.
     */
    public void allowOrigins(java.util.Collection<String> origins) {
        java.util.Set<String> exact = new java.util.HashSet<>();
        for (String origin : origins) {
            String trimmed = origin == null ? "" : origin.trim().replaceAll("/+$", "");
            if (!trimmed.isEmpty()) {
                exact.add(trimmed);
            }
        }
        this.allowedOrigins = java.util.Set.copyOf(exact);
    }

    /**
     * The reverse proxies in front of this server, as addresses or ranges separated by commas. Only then is the
     * address they report used for counting wrong passwords; see {@link ClientAddress}.
     */
    public void trustProxies(String proxies) {
        this.clients = ClientAddress.trusting(proxies);
    }

    private String address(HttpExchange exchange) {
        return clients.of(exchange.getRemoteAddress().getAddress(), exchange.getRequestHeaders().get("X-Forwarded-For"));
    }

    /** Adds the cross-origin headers for an allowed origin. True when the call was a preflight and is already answered. */
    private boolean crossOrigin(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null || !allowedOrigins.contains(origin)) {
            return false;
        }
        com.sun.net.httpserver.Headers out = exchange.getResponseHeaders();
        out.set("Access-Control-Allow-Origin", origin);
        out.add("Vary", "Origin");
        if (!"OPTIONS".equals(exchange.getRequestMethod())) {
            return false;
        }
        out.set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        out.set("Access-Control-Allow-Headers", "Authorization, Content-Type");
        out.set("Access-Control-Max-Age", "600");
        exchange.sendResponseHeaders(204, -1);
        return true;
    }

    public void start(String bind, int port, javax.net.ssl.SSLContext tls) throws IOException {
        HttpServer server;
        if (tls == null) {
            server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        } else {
            com.sun.net.httpserver.HttpsServer secure = com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress(bind, port), 0);
            secure.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
            server = secure;
        }
        server.createContext("/health", exchange -> guarded(exchange, () -> respond(exchange, 200, "{\"status\":\"ok\"}")));
        server.createContext("/agent/sync", exchange -> guarded(exchange, () -> sync(exchange)));
        server.createContext("/apps", exchange -> guarded(exchange, () -> apps(exchange)));
        server.createContext("/discover", exchange -> guarded(exchange, () -> discover(exchange)));
        server.createContext("/agent/lupa-agent.jar", exchange -> guarded(exchange, () -> agentJar(exchange)));
        server.createContext("/agent/host", exchange -> guarded(exchange, () -> host(exchange)));
        server.createContext("/probes", exchange -> guarded(exchange, () -> probes(exchange)));
        server.createContext("/events", exchange -> guarded(exchange, () -> events(exchange)));
        server.createContext("/requests", exchange -> guarded(exchange, () -> requests(exchange)));
        server.createContext("/replay", exchange -> guarded(exchange, () -> replay(exchange)));
        server.createContext("/audit", exchange -> guarded(exchange, () -> audit(exchange)));
        server.createContext("/me", exchange -> guarded(exchange, () -> me(exchange)));
        server.createContext("/me/password", exchange -> guarded(exchange, () -> ownPassword(exchange)));
        server.createContext("/classes", exchange -> guarded(exchange, () -> classes(exchange)));
        server.createContext("/describe", exchange -> guarded(exchange, () -> describe(exchange)));
        server.createContext("/source", exchange -> guarded(exchange, () -> source(exchange)));
        server.createContext("/session", exchange -> guarded(exchange, () -> session(exchange)));
        server.createContext("/people", exchange -> guarded(exchange, () -> people(exchange)));
        server.createContext("/settings/masking", exchange -> guarded(exchange, () -> maskingSettings(exchange)));
        server.createContext("/", exchange -> guarded(exchange, () -> page(exchange)));
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
    }

    private interface Handler {
        void handle() throws IOException;
    }

    private void guarded(HttpExchange exchange, Handler handler) throws IOException {
        try {
            if (crossOrigin(exchange)) {
                return;
            }
            handler.handle();
        } catch (IllegalArgumentException invalid) {
            respond(exchange, 400, error(invalid.getMessage()));
        } catch (RuntimeException failure) {
            respond(exchange, 500, error("internal error"));
            System.err.println("request failed: " + failure);
        } finally {
            exchange.close();
        }
    }

    // ---- agents

    /** The agent, as the one copy this server carries: an application that has the starter fetches it here, so it always matches the server. */
    private void agentJar(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, error("use GET"));
            return;
        }
        String key = exchange.getRequestHeaders().getFirst("X-Lupa-Agent-Key");
        if (key == null || !same(key, agentKey)) {
            respond(exchange, 401, error("wrong or missing agent key"));
            return;
        }
        byte[] jar;
        try {
            jar = discovery == null ? null : java.nio.file.Files.readAllBytes(discovery.agentJarFile());
        } catch (IOException missing) {
            jar = null;
        }
        if (jar == null) {
            respond(exchange, 404, error("this server does not carry the agent"));
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/java-archive");
        exchange.sendResponseHeaders(200, jar.length);
        try (java.io.OutputStream out = exchange.getResponseBody()) {
            out.write(jar);
        }
    }

    @SuppressWarnings("unchecked")
    private void sync(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, error("use POST"));
            return;
        }
        String key = exchange.getRequestHeaders().getFirst("X-Lupa-Agent-Key");
        if (key == null || !same(key, agentKey)) {
            respond(exchange, 401, error("wrong or missing agent key"));
            return;
        }
        Map<String, Object> request = Json.parseObject(body(exchange));
        String agent = Json.string(request, "agent", "");
        String app = Json.string(request, "app", "");
        if (agent.isEmpty() || agent.length() > 64 || !ProbeBook.validApp(app)) {
            respond(exchange, 400, error("'agent' and a valid 'app' are required"));
            return;
        }
        if (agents.dismissed(agent)) {
            respond(exchange, 200, Json.write(Json.object("disconnect", true, "probes", new ArrayList<>(), "describe", new ArrayList<>())));
            return;
        }
        String host = clip(Json.string(request, "host", "unknown"), 120);
        agents.seen(agent, app, host, Json.number(request, "pid", 0), Json.string(request, "commit", ""));
        for (Object item : Json.list(request, "described")) {
            if (item instanceof Map) {
                Map<String, Object> outline = (Map<String, Object>) item;
                outline.put("at", System.currentTimeMillis());
                outlines.put(app + '|' + Json.string(outline, "class", ""), outline);
            }
        }
        List<Object> loaded = Json.list(request, "classes");
        if (request.containsKey("classes")) {
            // Names of the application's own classes, so that people can pick one instead of typing it.
            java.util.TreeSet<String> names = classesByApp.computeIfAbsent(app, name -> new java.util.TreeSet<>());
            synchronized (names) {
                for (Object loadedName : loaded) {
                    String text = String.valueOf(loadedName);
                    if (names.size() < 20_000 && text.length() <= 200 && text.matches("[\\w.$]+")) {
                        names.add(text);
                    }
                }
            }
        }
        for (Object item : Json.list(request, "probes")) {
            if (item instanceof Map) {
                Map<String, Object> report = (Map<String, Object>) item;
                probes.report(app, agent, Json.string(report, "id", ""), clip(Json.string(report, "status", "UNKNOWN"), 30),
                        Json.number(report, "hits", 0), clip(Json.string(report, "note", ""), 500), clip(Json.string(report, "code", ""), 40));
            }
        }
        probes.endWhereCodeChanged(app, agents::online);
        int accepted = 0;
        for (Object item : Json.list(request, "events")) {
            if (!(item instanceof Map) || accepted == MAX_EVENTS_PER_SYNC) {
                continue;
            }
            Map<String, Object> event = (Map<String, Object>) item;
            String probe = Json.string(event, "probe", "");
            // an agent can only add events to probes of its own application, and only from the code they were set on
            if (probes.belongsTo(probe, app) && !probes.codeChanged(probe, agent)) {
                events.add(app, agent, host, probe, Json.string(event, "time", ""), Json.string(event, "location", ""),
                        Json.string(event, "text", ""), Json.number(event, "run", 0));
                accepted++;
            }
        }
        RequestLog kept = requestLog;
        boolean capture = kept != null && kept.capturing(app);
        if (capture) {
            int taken = 0;
            for (Object item : Json.list(request, "requests")) {
                if (item instanceof Map && taken++ < MAX_REQUESTS_PER_SYNC) {
                    kept.add(app, agent, host, (Map<String, Object>) item);
                }
            }
        }
        List<Object> wanted = new ArrayList<>();
        for (Map<String, Object> probe : probes.active(app, agent)) {
            long remaining = Math.max(1, Duration.between(Instant.now(), Instant.parse(Json.string(probe, "expiresAt", ""))).getSeconds());
            wanted.add(Json.object("id", probe.get("id"), "kind", probe.get("kind"), "class", probe.get("class"),
                    "line", probe.get("line"), "endLine", probe.getOrDefault("endLine", 0L), "expr", probe.get("expr"),
                    "when", probe.getOrDefault("when", ""),
                    "rate", probe.getOrDefault("rate", 10L), "maxHits", probe.get("maxHits"), "ttl", remaining));
        }
        java.util.Set<String> describe = wantedOutlines.remove(app);
        // Class names live in memory only. After a restart the server has none, and an application that loads
        // no new classes would never send them again: ask. An older agent ignores the question.
        boolean sendClasses = !classesByApp.containsKey(app);
        // The hiding rules travel to an agent whenever its copy is not the current one.
        Object rules = masking != null && Json.number(request, "masking", 0) != masking.version() ? masking.forAgents() : "";
        respond(exchange, 200, Json.write(Json.object("probes", wanted, "masking", rules, "sendClasses", sendClasses, "capture", capture, "perMinute", requestLog == null ? 1200 : requestLog.perMinute(app),
                "slowMs", requestLog == null ? 800 : requestLog.slowMs(app),
                "trace", requestLog == null || requestLog.traceFor(app) == null ? "" : requestLog.traceFor(app),
                "describe", describe == null ? new ArrayList<>() : new ArrayList<>(describe))));
    }

    // ---- people and tools

    /** Who the token belongs to and what it may do, so that a screen can show the right controls. */
    private void me(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        respond(exchange, 200, Json.write(Json.object("name", user.name, "allApplications", user.seesEverything(),
                "applications", user.apps == null ? new ArrayList<>() : new ArrayList<>(user.apps), "write", user.write)));
    }

    /** A signed-in person changes their own password: the current one is required, and their other sessions end. */
    private void ownPassword(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, error("unsupported request"));
            return;
        }
        User user = user(exchange);
        if (user == null) {
            return;
        }
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        String token = header.substring("Bearer ".length()).trim();
        if (!accounts.isSession(token)) {
            respond(exchange, 400, error("this sign-in uses a token given when the server was started; it has no password to change"));
            return;
        }
        Map<String, Object> request = Json.parseObject(body(exchange));
        String address = address(exchange);
        if (!accounts.changeOwnPassword(user.name, Json.string(request, "current", null), Json.string(request, "password", null), token, address)) {
            respond(exchange, 403, error("the current password is not right"));
            return;
        }
        audit.record(user.name, "account.password", "own password changed; other sessions ended");
        respond(exchange, 200, "{}");
    }

    /**
     * The methods of one class, asked from a running instance. The first call answers 202 while the
     * question travels to the application; a moment later the same call answers with the methods.
     */
    private dev.lupa.server.sources.Sources sources = new dev.lupa.server.sources.Sources(null);

    /** Where the watched applications' source files are, if the server was told. */
    /** Keeps the web requests applications report. Without it, requests are accepted and dropped. */
    public void requests(RequestLog configured) {
        this.requestLog = configured;
    }

    private volatile dev.lupa.server.requests.Replay replay;

    public void masking(dev.lupa.server.settings.MaskingSettings configured) {
        this.masking = configured;
    }

    /** Sends stored requests again to listed test environments. Without it, replay is off. */
    public void replay(dev.lupa.server.requests.Replay configured) {
        this.replay = configured;
    }

    public void sources(dev.lupa.server.sources.Sources configured) {
        this.sources = configured;
    }

    /** The source file of a class, for people who may see its application. */
    private void source(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        Map<String, String> query = query(exchange);
        String app = query.getOrDefault("app", "");
        String name = query.getOrDefault("class", "");
        if (app.isEmpty() && !user.seesEverything() || !name.matches("[\\w.$]{1,200}")) {
            respond(exchange, 400, error("say which application and class: /source?app=...&class=..."));
            return;
        }
        if (!user.sees(app)) {
            respond(exchange, 403, error("you are not allowed to read this application"));
            return;
        }
        if (!sources.configured()) {
            respond(exchange, 200, Json.write(Json.object("connected", false)));
            return;
        }
        dev.lupa.server.sources.Sources.Found found = sources.find(name);
        if (found == null) {
            respond(exchange, 200, Json.write(Json.object("connected", true, "found", false)));
            return;
        }
        respond(exchange, 200, Json.write(Json.object("connected", true, "found", true, "file", found.file,
                "commit", found.commit, "running", agents.commits(app), "lines", new ArrayList<Object>(found.lines))));
    }

    private void describe(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        Map<String, String> query = query(exchange);
        String app = query.getOrDefault("app", "");
        String name = query.getOrDefault("class", "");
        if (app.isEmpty() || !name.matches("[\\w.$]{1,200}")) {
            respond(exchange, 400, error("say which application and class: /describe?app=...&class=..."));
            return;
        }
        if (!user.sees(app)) {
            respond(exchange, 403, error("you are not allowed to read this application"));
            return;
        }
        Map<String, Object> known = outlines.get(app + '|' + name);
        if (known != null && System.currentTimeMillis() - Json.number(known, "at", 0) < 60_000) {
            respond(exchange, 200, Json.write(known));
            return;
        }
        wantedOutlines.computeIfAbsent(app, key -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(name);
        respond(exchange, 202, Json.write(Json.object("pending", true)));
    }

    /** Signing in with a name and password, creating the first account, and signing out. */
    private void session(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        if ("GET".equals(method)) {
            respond(exchange, 200, Json.write(Json.object("firstAccountNeeded", accounts.isEmpty())));
            return;
        }
        if ("DELETE".equals(method)) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header != null && header.startsWith("Bearer ")) {
                accounts.signOut(header.substring("Bearer ".length()).trim());
            }
            respond(exchange, 200, "{}");
            return;
        }
        Map<String, Object> request = Json.parseObject(body(exchange));
        String name = Json.string(request, "name", "");
        String password = Json.string(request, "password", "");
        if (accounts.isEmpty()) {
            if (!accounts.setupCodeMatches(Json.string(request, "setupCode", null))) {
                respond(exchange, 403, error("the setup code is not right; it is printed in the server's output"));
                return;
            }
            accounts.create(name, password, null, true);
            audit.record(name, "account.create", name + " (first account)");
        }
        String token = accounts.signIn(name, password, address(exchange));
        if (token == null) {
            respond(exchange, 401, error("the name or the password is not right"));
            return;
        }
        audit.record(name, "session.open", "from " + address(exchange));
        respond(exchange, 200, Json.write(Json.object("token", token, "name", name)));
    }

    /** People with a name and password. Only someone who sees every application and may change things manages them. */
    /** What the agents hide. Anyone signed in can read it; only someone who sees and changes every application can change it. */
    private void maskingSettings(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        dev.lupa.server.settings.MaskingSettings rules = masking;
        if (rules == null) {
            respond(exchange, 404, error("hiding rules are not available"));
            return;
        }
        String method = exchange.getRequestMethod();
        if ("GET".equals(method)) {
            Map<String, Object> answer = rules.get();
            answer.put("defaults", rules.defaultRules());
            respond(exchange, 200, Json.write(answer));
        } else if ("POST".equals(method)) {
            if (!user.seesEverything() || !user.write) {
                respond(exchange, 403, error("only people who can see and change every application set what is hidden"));
                return;
            }
            Map<String, Object> request = Json.parseObject(body(exchange));
            Map<String, Object> before = rules.get();
            Map<String, Object> saved = rules.update(request);
            audit.record(user.name, "masking.update", dev.lupa.server.settings.MaskingSettings.difference(before, saved));
            respond(exchange, 200, Json.write(saved));
        } else {
            respond(exchange, 405, error("unsupported request"));
        }
    }

    /** The people given with --user or --users-file are not accounts, but their names are taken all the same. */
    private void notGiven(String name) {
        for (User given : users.byToken().values()) {
            if (given.name.equalsIgnoreCase(name)) {
                throw new IllegalArgumentException("there is already someone called " + given.name);
            }
        }
    }

    private void people(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        if (!user.seesEverything() || !user.write) {
            respond(exchange, 403, error("only people who can see and change every application manage accounts"));
            return;
        }
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if ("GET".equals(method)) {
            respond(exchange, 200, lines(accounts.list()));
        } else if ("POST".equals(method) && path.startsWith("/people/") && path.endsWith("/password")) {
            String name = path.substring("/people/".length(), path.length() - "/password".length());
            if (name.equals(user.name)) {
                respond(exchange, 400, error("change your own password under Your account; it asks for the current one"));
                return;
            }
            Map<String, Object> request = Json.parseObject(body(exchange));
            if (accounts.setPasswordFor(name, Json.string(request, "password", null))) {
                audit.record(user.name, "account.password", name + " (set by an administrator; their sessions ended)");
                respond(exchange, 200, "{}");
            } else {
                respond(exchange, 404, error("there is nobody called " + name));
            }
        } else if ("POST".equals(method)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            notGiven(Json.string(request, "name", ""));
            accounts.create(Json.string(request, "name", null), Json.string(request, "password", null),
                    Json.list(request, "apps"), !Boolean.FALSE.equals(request.get("write")));
            audit.record(user.name, "account.create", Json.string(request, "name", ""));
            respond(exchange, 201, "{}");
        } else if ("DELETE".equals(method) && path.startsWith("/people/")) {
            String name = path.substring("/people/".length());
            if (name.equals(user.name)) {
                respond(exchange, 400, error("you cannot remove yourself"));
            } else if (accounts.remove(name)) {
                audit.record(user.name, "account.delete", name);
                respond(exchange, 200, "{}");
            } else {
                respond(exchange, 404, error("there is nobody called " + name));
            }
        } else {
            respond(exchange, 405, error("unsupported request"));
        }
    }

    /** Class names of an application that contain the query, simple-name matches first. At most 30. */
    private void classes(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        Map<String, String> query = query(exchange);
        String app = query.getOrDefault("app", "");
        if (!user.sees(app)) {
            respond(exchange, 403, error("you are not allowed to read this application"));
            return;
        }
        String wanted = query.getOrDefault("q", "").toLowerCase(java.util.Locale.ROOT);
        List<Object> first = new ArrayList<>();
        List<Object> rest = new ArrayList<>();
        java.util.TreeSet<String> names = classesByApp.get(app);
        if (names != null && wanted.length() >= 2) {
            synchronized (names) {
                for (String name : names) {
                    String lower = name.toLowerCase(java.util.Locale.ROOT);
                    if (lower.substring(lower.lastIndexOf('.') + 1).startsWith(wanted)) {
                        first.add(name);
                    } else if (lower.contains(wanted)) {
                        rest.add(name);
                    }
                }
            }
        }
        first.addAll(rest);
        respond(exchange, 200, Json.write(first.subList(0, Math.min(30, first.size()))));
    }

    private dev.lupa.server.discover.Discovery discovery;

    public void discovery(dev.lupa.server.discover.Discovery configured) {
        this.discovery = configured;
    }

    /**
     * GET: the programs found on the server's machine, and what someone needs to connect one by hand.
     * POST {pid, app}: connect that program now. POST {disconnect: instance}: make an instance drop its
     * watches and stop. For people who may change things in every application.
     */
    @SuppressWarnings("unchecked")
    private void discover(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        if (!user.seesEverything() || !user.write) {
            respond(exchange, 403, error("GET".equals(exchange.getRequestMethod())
                    ? "the programs of a machine are listed for people who may change every application"
                    : "connecting applications is for people who may change every application"));
            return;
        }
        String here = java.net.InetAddress.getLocalHost().getHostName();
        Map<String, Object> found = discovery.list(java.util.Set.of());
        mark(Json.list(found, "processes"), here);
        if ("GET".equals(exchange.getRequestMethod())) {
            found.put("key", agentKey);
            found.put("host", here);
            List<Object> elsewhere = new ArrayList<>();
            for (Object host : hosts.list()) {
                mark(Json.list((Map<String, Object>) host, "processes"), Json.string((Map<String, Object>) host, "host", ""));
                // an agent on the server's own machine would list the same programs twice
                boolean same = here.equals(((Map<?, ?>) host).get("host")) && discovery.enabled() && Boolean.TRUE.equals(found.get("available"));
                if (!same) {
                    elsewhere.add(host);
                }
            }
            found.put("hosts", elsewhere);
            respond(exchange, 200, Json.write(found));
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, error("use GET or POST"));
            return;
        }
        Map<String, Object> request = Json.parseObject(body(exchange));
        String leaving = Json.string(request, "disconnect", "");
        if (!leaving.isEmpty()) {
            // Works for any instance, wherever it runs: it is told to drop its watches and stop calling.
            if (!agents.dismiss(leaving)) {
                respond(exchange, 404, error("there is no such instance"));
                return;
            }
            audit.record(user.name, "app.disconnect", leaving);
            respond(exchange, 200, Json.write(Json.object("disconnected", leaving)));
            return;
        }
        long pid = Json.number(request, "pid", 0);
        String app = Json.string(request, "app", "");
        if (!ProbeBook.validApp(app)) {
            respond(exchange, 400, error("the application needs a name of letters, digits, dots, dashes or underscores"));
            return;
        }
        String elsewhere = Json.string(request, "host", "");
        if (!elsewhere.isEmpty()) {
            String refused = hosts.ask(elsewhere, pid, app);
            if (refused != null) {
                respond(exchange, 409, error(refused));
                return;
            }
            audit.record(user.name, "app.connect", app + " (process " + pid + " on " + elsewhere + ")");
            respond(exchange, 202, Json.write(Json.object("app", app, "pid", pid, "host", elsewhere)));
            return;
        }
        String language = "";
        for (Object process : Json.list(found, "processes")) {
            Map<String, Object> one = (Map<String, Object>) process;
            if (Json.number(one, "pid", -1) == pid && !Boolean.TRUE.equals(one.get("connected"))
                    && ("java".equals(one.get("language")) || Boolean.TRUE.equals(one.get("joinable")))) {
                language = Json.string(one, "language", "");
            }
        }
        if (language.isEmpty()) {
            respond(exchange, 404, error("process " + pid + " is not a program waiting to be connected on this machine"));
            return;
        }
        String problem = "python".equals(language) ? discovery.connectPython(pid, app) : discovery.connect(pid, app);
        if (problem != null) {
            respond(exchange, 409, error(problem));
            return;
        }
        audit.record(user.name, "app.connect", app + " (process " + pid + ")");
        respond(exchange, 201, Json.write(Json.object("app", app, "pid", pid)));
    }

    private final dev.lupa.server.discover.Hosts hosts = new dev.lupa.server.discover.Hosts();

    /**
     * Marks the found programs that are already connected. An instance says which machine it is on
     * and its process number there; for a program in a container those are the container's name
     * for itself and the number it has inside, which the listing carries as 'at' and 'inner'.
     */
    @SuppressWarnings("unchecked")
    private void mark(List<Object> processes, String machine) {
        java.util.Set<String> connected = new java.util.HashSet<>();
        for (Map<String, Object> application : agents.applications()) {
            for (Object agent : Json.list(application, "agents")) {
                Map<String, Object> one = (Map<String, Object>) agent;
                if (Boolean.TRUE.equals(one.get("online"))) {
                    connected.add(one.get("host") + "#" + Json.number(one, "pid", 0));
                }
            }
        }
        for (Object process : processes) {
            Map<String, Object> one = (Map<String, Object>) process;
            String on = Json.string(one, "at", machine) + "#";
            // gunicorn and uvicorn do not run the application themselves: their workers do, and those are connected
            one.put("connected", connected.contains(on + Json.number(one, "inner", Json.number(one, "pid", 0)))
                    || Json.list(one, "workers").stream().anyMatch(worker -> worker instanceof Number number && connected.contains(on + number.longValue())));
        }
    }

    /**
     * How often a watched block was entered. Hits count its lines, so a list could only say "352 line hits" until the
     * watch was opened. Said only while every capture of the watch is still here, or the number would be too small.
     */
    private static void addRuns(Map<String, Object> probe, Map<String, long[]> runs) {
        long[] counted = runs.get(Json.string(probe, "id", ""));
        if (counted != null && counted[0] > 0 && Json.number(probe, "endLine", 0) > Json.number(probe, "line", 0)
                && counted[1] >= Json.number(probe, "hits", 0) && counted[1] <= MOST_EVENTS_READ) {
            probe.put("runs", counted[0]);
        }
    }

    /** A host agent says which programs run on its machine, and is told which of them to connect. */
    private void host(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            respond(exchange, 405, error("use POST"));
            return;
        }
        String key = exchange.getRequestHeaders().getFirst("X-Lupa-Agent-Key");
        if (key == null || !same(key, agentKey)) {
            respond(exchange, 401, error("wrong or missing agent key"));
            return;
        }
        Map<String, Object> request = Json.parseObject(body(exchange));
        String name = Json.string(request, "host", "");
        String id = Json.string(request, "id", "");
        if (name.isEmpty() || name.length() > 200 || id.isEmpty() || id.length() > 300 || Json.list(request, "processes").size() > 500) {
            respond(exchange, 400, error("'id', 'host' and a list of at most 500 'processes' are required"));
            return;
        }
        List<Object> wanted = hosts.report(id, name, Json.string(request, "user", ""), request, Json.list(request, "results"));
        respond(exchange, 200, Json.write(Json.object("connect", wanted)));
    }

    private void apps(HttpExchange exchange) throws IOException {
        User user = user(exchange);
        if (user == null) {
            return;
        }
        List<Map<String, Object>> visible = new ArrayList<>();
        for (Map<String, Object> application : agents.applications()) {
            if (user.sees(Json.string(application, "app", ""))) {
                visible.add(application);
            }
        }
        respond(exchange, 200, lines(visible));
    }

    private void probes(HttpExchange exchange) throws IOException {
        User account = user(exchange);
        if (account == null) {
            return;
        }
        String user = account.name;
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if ("GET".equals(method) && "/probes".equals(path)) {
            // Everything the person may see, narrowed by what was asked: app, by (who started it), class,
            // state (running or finished), kind and q (a word in the class, label or name). With limit the
            // answer is one page plus the totals, so a screen never has to hold a thousand watches at once.
            Map<String, String> query = query(exchange);
            String app = query.getOrDefault("app", "");
            String by = query.getOrDefault("by", "");
            String ofClass = query.getOrDefault("class", "");
            String state = query.getOrDefault("state", "");
            String kind = query.getOrDefault("kind", "");
            String word = query.getOrDefault("q", "").trim().toLowerCase();
            List<Map<String, Object>> visible = new ArrayList<>();
            Map<String, Long> perClass = new java.util.TreeMap<>();
            Map<String, Long> perPerson = new java.util.TreeMap<>();
            long running = 0;
            long capturing = 0;
            Map<String, long[]> runs = events.runs();
            for (Map<String, Object> probe : probes.all(agents::online)) {
                addRuns(probe, runs);
                String probeApp = Json.string(probe, "app", "");
                if (!account.sees(probeApp) || (!app.isEmpty() && !app.equals(probeApp))) {
                    continue;
                }
                boolean finished = "EXPIRED".equals(probe.get("status"));
                String probeClass = Json.string(probe, "class", "");
                String person = Json.string(probe, "createdBy", "");
                perClass.merge(probeClass, 1L, Long::sum);
                perPerson.merge(person, 1L, Long::sum);
                running += finished ? 0 : 1;
                capturing += !finished && Json.number(probe, "hits", 0) > 0 ? 1 : 0;
                if ((!by.isEmpty() && !by.equals(person)) || (!ofClass.isEmpty() && !ofClass.equals(probeClass))
                        || (!kind.isEmpty() && !kind.equals(probe.get("kind")))
                        || ("running".equals(state) && finished) || ("finished".equals(state) && !finished)
                        || (!word.isEmpty() && !(probeClass + " " + Json.string(probe, "label", "") + " " + person + " " + probe.get("line")).toLowerCase().contains(word))) {
                    continue;
                }
                visible.add(probe);
            }
            if (!query.containsKey("limit")) {
                respond(exchange, 200, lines(visible));
                return;
            }
            int limit = (int) Math.max(1, Math.min(500, parse(query.get("limit"), 40)));
            int offset = (int) Math.max(0, Math.min(visible.size(), parse(query.get("offset"), 0)));
            // Newest first: a page of a long list should start with what was just set.
            java.util.Collections.reverse(visible);
            List<Map<String, Object>> page = visible.subList(offset, Math.min(visible.size(), offset + limit));
            respond(exchange, 200, "{\"total\":" + visible.size() + ",\"offset\":" + offset + ",\"running\":" + running + ",\"capturing\":" + capturing
                    + ",\"classes\":" + Json.write(new java.util.LinkedHashMap<String, Object>(perClass)) + ",\"people\":" + Json.write(new java.util.LinkedHashMap<String, Object>(perPerson))
                    + ",\"items\":" + lines(new ArrayList<>(page)) + "}");
        } else if ("POST".equals(method) && "/probes".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            if (!account.changes(Json.string(request, "app", ""))) {
                respond(exchange, 403, error("you are not allowed to set probes in this application"));
                return;
            }
            Map<String, Object> same = probes.running(request, user);
            if (same != null) {
                // Pressed twice, or started again by hand: one watch is enough, a second would read every value twice.
                same.put("existing", true);
                respond(exchange, 200, Json.write(same));
                return;
            }
            Map<String, Object> created = probes.create(request, user);
            audit.record(user, "probe.create", created.get("id") + " " + created.get("app") + " " + created.get("kind") + " "
                    + created.get("class") + ("line".equals(created.get("kind")) ? ":" + created.get("line") : "")
                    + " expr=" + created.get("expr") + " maxHits=" + created.get("maxHits") + " ttl=" + created.get("ttl"));
            respond(exchange, 201, Json.write(created));
        } else if ("DELETE".equals(method) && path.startsWith("/probes/")) {
            String id = path.substring("/probes/".length());
            String owner = probes.appOf(id);
            if (owner != null && !account.changes(owner)) {
                respond(exchange, account.sees(owner) ? 403 : 404,
                        error(account.sees(owner) ? "you are not allowed to remove probes in this application" : "no probe with id " + id));
                return;
            }
            Map<String, Object> removed = probes.remove(id);
            if (removed == null) {
                respond(exchange, 404, error("no probe with id " + id));
                return;
            }
            audit.record(user, "probe.delete", id + " " + removed.get("app") + " " + removed.get("class"));
            respond(exchange, 200, Json.write(Json.object("removed", id)));
        } else {
            respond(exchange, 405, error("unsupported request"));
        }
    }

    private void events(HttpExchange exchange) throws IOException {
        User account = user(exchange);
        if (account == null) {
            return;
        }
        String user = account.name;
        Map<String, String> query = query(exchange);
        if (query.get("app") == null ? !account.seesEverything() : !account.sees(query.get("app"))) {
            respond(exchange, 403, error(query.get("app") == null
                    ? "say which application: /events?app=..." : "you are not allowed to read this application"));
            return;
        }
        int limit = (int) Math.max(1, Math.min(1000, parse(query.get("limit"), 100)));
        // Captured values can be sensitive even after masking, so reading them is recorded too.
        // A screen that refreshes would otherwise fill the log: one entry a minute per user and application.
        // Watches that never existed share one entry, so that made-up ids cannot push the rest out of the log.
        String asked = query.get("probe");
        String probe = asked == null ? "*" : probes.given(asked) ? asked : "(no such watch)";
        String app = query.get("app") == null ? "*" : clip(query.get("app"), 64);
        if (reads.firstInAMinute(user + '|' + app + '|' + probe, System.currentTimeMillis())) {
            audit.record(user, "events.read", "app=" + app + " probe=" + probe + " limit=" + limit);
        }
        respond(exchange, 200, lines(events.latest(query.get("app"), query.get("probe"), limit)));
    }

    /** A sentence when a number of a request is not from 1 to {@code most}; empty when it is, or is not there. */
    private static String outside(Map<String, Object> request, String name, int most) {
        long value = Json.number(request, name, 0);
        return request.containsKey(name) && (value < 1 || value > most) ? " '" + name + "' must be from 1 to " + most : "";
    }

    private void requests(HttpExchange exchange) throws IOException {
        User account = user(exchange);
        if (account == null) {
            return;
        }
        RequestLog kept = requestLog;
        if (kept == null) {
            respond(exchange, 404, error("this server does not keep requests"));
            return;
        }
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = query(exchange);
        if ("GET".equals(method) && "/requests/settings".equals(path)) {
            String app = query.getOrDefault("app", "");
            if (!account.sees(app)) {
                respond(exchange, 403, error("you are not allowed to read this application"));
                return;
            }
            respond(exchange, 200, Json.write(kept.overview(app)));
        } else if ("POST".equals(method) && "/requests/pick".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            Map<String, Object> found = kept.get(Json.string(request, "id", ""));
            if (found == null || !account.changes(Json.string(found, "app", ""))) {
                respond(exchange, found == null ? 404 : 403, error(found == null ? "no such request" : "you are not allowed to change this application"));
                return;
            }
            boolean on = !Boolean.FALSE.equals(request.get("picked"));
            if (!kept.pick(Json.string(request, "id", ""), on)) {
                respond(exchange, 409, error("at most " + RequestLog.MAX_PICKED + " requests can be picked for one application"));
                return;
            }
            audit.record(account.name, on ? "requests.pick" : "requests.unpick", Json.string(request, "id", ""));
            respond(exchange, 200, Json.write(kept.get(Json.string(request, "id", ""))));
        } else if ("POST".equals(method) && "/requests/trace".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            String app = Json.string(request, "app", "");
            if (!ProbeBook.validApp(app) || !account.changes(app)) {
                respond(exchange, ProbeBook.validApp(app) ? 403 : 400, error(ProbeBook.validApp(app) ? "you are not allowed to change this application" : "say which application"));
                return;
            }
            String endpoint = Json.string(request, "endpoint", "");
            String mode = "lines".equals(Json.string(request, "mode", "")) ? "lines" : "tree";
            if (endpoint.isEmpty() || endpoint.length() > 200 || !endpoint.matches("[A-Z]+ /.*")) {
                respond(exchange, 400, error("'endpoint' must look like GET /orders/{id}"));
                return;
            }
            String className = Json.string(request, "class", "");
            String member = Json.string(request, "method", "");
            long from = Json.number(request, "from", 0);
            long to = Json.number(request, "to", 0);
            if ("lines".equals(mode) && (!className.matches("[\\w.$]+") || !member.matches("[\\w$<>]+") || from < 1 || to < from || to - from > 400)) {
                respond(exchange, 400, error("lines need a class, a method and a range of at most 400 lines"));
                return;
            }
            audit.record(account.name, "requests.trace", app + " " + endpoint + " " + mode + ("lines".equals(mode) ? " " + className + "." + member : ""));
            respond(exchange, 200, Json.write(kept.arm(app, endpoint, mode, className, member, from, to)));
        } else if ("GET".equals(method) && "/requests/trace".equals(path)) {
            String app = query.getOrDefault("app", "");
            if (app.isEmpty() || !account.sees(app)) {
                respond(exchange, app.isEmpty() ? 400 : 403, error(app.isEmpty() ? "say which application" : "you are not allowed to read this application"));
                return;
            }
            Map<String, Object> state = kept.traceState(app);
            respond(exchange, 200, Json.write(state == null ? Json.object() : state));
        } else if ("POST".equals(method) && "/requests/settings".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            if (request.containsKey("days")) {
                int days = (int) Json.number(request, "days", 0);
                if (!account.seesEverything() || !account.write) {
                    respond(exchange, 403, error("only an administrator, who sees every application and may change them, can set how long requests are kept"));
                    return;
                }
                if (days < 1 || days > RequestLog.MAX_DAYS) {
                    respond(exchange, 400, error("'days' must be from 1 to " + RequestLog.MAX_DAYS));
                    return;
                }
                kept.keepDays(days);
                audit.record(account.name, "requests.retention", "days=" + days);
                respond(exchange, 200, Json.write(Json.object("days", kept.days())));
                return;
            }
            String app = Json.string(request, "app", "");
            boolean limits = request.containsKey("slowMs") || request.containsKey("maxMb") || request.containsKey("perMinute");
            if (ProbeBook.validApp(app) && limits && !request.containsKey("capture")) {
                if (!account.changes(app)) {
                    respond(exchange, 403, error("you are not allowed to change this application"));
                    return;
                }
                // All of them are looked at first, so that a wrong one changes nothing.
                String wrong = outside(request, "slowMs", 600_000) + outside(request, "maxMb", 102_400) + outside(request, "perMinute", 10_000);
                if (!wrong.isEmpty()) {
                    respond(exchange, 400, error(wrong.trim()));
                    return;
                }
                StringBuilder set = new StringBuilder(app);
                if (request.containsKey("slowMs")) {
                    kept.slowMs(app, (int) Json.number(request, "slowMs", 0));
                    set.append(" slowMs=").append(kept.slowMs(app));
                }
                if (request.containsKey("maxMb")) {
                    kept.maxMb(app, (int) Json.number(request, "maxMb", 0));
                    set.append(" maxMb=").append(kept.maxMb(app));
                }
                if (request.containsKey("perMinute")) {
                    kept.perMinute(app, (int) Json.number(request, "perMinute", 0));
                    set.append(" perMinute=").append(kept.perMinute(app));
                }
                audit.record(account.name, "requests.limit", set.toString());
                respond(exchange, 200, Json.write(kept.overview(app)));
                return;
            }
            if (!ProbeBook.validApp(app) || !(request.get("capture") instanceof Boolean)) {
                respond(exchange, 400, error("'app' and a true or false 'capture' are required"));
                return;
            }
            if (!account.changes(app)) {
                respond(exchange, 403, error("you are not allowed to change this application"));
                return;
            }
            boolean on = (Boolean) request.get("capture");
            kept.capture(app, on);
            audit.record(account.name, on ? "requests.start" : "requests.stop", app);
            respond(exchange, 200, Json.write(kept.overview(app)));
        } else if ("GET".equals(method) && "/requests/queries".equals(path)) {
            String app = query.getOrDefault("app", "");
            if (app.isEmpty() || !account.sees(app)) {
                respond(exchange, app.isEmpty() ? 400 : 403, error(app.isEmpty() ? "say which application" : "you are not allowed to read this application"));
                return;
            }
            audit(account, "requests.queries", "app=" + app);
            respond(exchange, 200, lines(kept.queries(app, 50)));
        } else if ("GET".equals(method) && "/requests".equals(path)) {
            String app = query.getOrDefault("app", "");
            if (app.isEmpty() || !account.sees(app)) {
                respond(exchange, app.isEmpty() ? 400 : 403, error(app.isEmpty()
                        ? "say which application: /requests?app=..." : "you are not allowed to read this application"));
                return;
            }
            int limit = (int) Math.max(1, Math.min(500, parse(query.get("limit"), 100)));
            audit(account, "requests.read", "app=" + app + " status=" + (query.getOrDefault("status", "*").matches("\\*|[1-5]xx|\\d{3}|error|ok|slow") ? query.getOrDefault("status", "*") : "(other)"));
            respond(exchange, 200, lines(kept.list(app, query.getOrDefault("status", ""), query.getOrDefault("method", ""),
                    query.getOrDefault("q", ""), query.getOrDefault("since", ""), limit)));
        } else if ("GET".equals(method) && path.startsWith("/requests/")) {
            Map<String, Object> found = kept.get(path.substring("/requests/".length()));
            if (found == null || !account.sees(Json.string(found, "app", ""))) {
                respond(exchange, 404, error("no such request, or it was removed because it is old"));
                return;
            }
            audit(account, "requests.open", "id=" + found.get("id") + " app=" + found.get("app"));
            respond(exchange, 200, Json.write(found));
        } else {
            respond(exchange, 405, error("unsupported request"));
        }
    }

    private void replay(HttpExchange exchange) throws IOException {
        User account = user(exchange);
        if (account == null) {
            return;
        }
        dev.lupa.server.requests.Replay sender = replay;
        RequestLog kept = requestLog;
        if (sender == null || kept == null) {
            respond(exchange, 404, error("this server does not replay requests"));
            return;
        }
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        Map<String, String> query = query(exchange);
        if ("GET".equals(method) && "/replay/targets".equals(path)) {
            String app = query.getOrDefault("app", "");
            if (!account.sees(app)) {
                respond(exchange, 403, error("you are not allowed to read this application"));
                return;
            }
            respond(exchange, 200, Json.write(sender.targets(app)));
        } else if ("POST".equals(method) && "/replay/targets".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            if (!account.seesEverything() || !account.write) {
                respond(exchange, 403, error("only an administrator can list the places requests may be sent to"));
                return;
            }
            if (!ProbeBook.validApp(Json.string(request, "app", ""))) {
                respond(exchange, 400, error("'app' is required"));
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object>[] created = new Map[1];
            String problem = sender.add(request, created);
            if (problem != null) {
                respond(exchange, 400, error(problem));
                return;
            }
            audit.record(account.name, "replay.target.add", Json.string(request, "app", "") + " " + created[0].get("url"));
            respond(exchange, 200, Json.write(created[0]));
        } else if ("POST".equals(method) && "/replay/targets/remove".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            if (!account.seesEverything() || !account.write) {
                respond(exchange, 403, error("only an administrator can change the places requests may be sent to"));
                return;
            }
            boolean removed = sender.remove(Json.string(request, "app", ""), Json.string(request, "id", ""));
            if (removed) {
                audit.record(account.name, "replay.target.remove", Json.string(request, "id", ""));
            }
            respond(exchange, removed ? 200 : 404, Json.write(Json.object("removed", removed)));
        } else if ("POST".equals(method) && "/replay".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            Map<String, Object> stored = kept.get(Json.string(request, "request", ""));
            Map<String, Object> target = sender.target(Json.string(request, "target", ""));
            if (stored == null || target == null || !Json.string(stored, "app", "").equals(Json.string(target, "app", ""))) {
                respond(exchange, 404, error("no such request or target for this application"));
                return;
            }
            String app = Json.string(stored, "app", "");
            if (!account.changes(app)) {
                respond(exchange, 403, error("you are not allowed to replay requests of this application"));
                return;
            }
            audit.record(account.name, "replay.send", "request=" + stored.get("id") + " target=" + target.get("url"));
            respond(exchange, 200, Json.write(sender.one(stored, target, Boolean.TRUE.equals(request.get("confirmWrites")))));
        } else if ("POST".equals(method) && "/replay/check".equals(path)) {
            Map<String, Object> request = Json.parseObject(body(exchange));
            Map<String, Object> target = sender.target(Json.string(request, "target", ""));
            String app = Json.string(request, "app", "");
            if (target == null || !app.equals(Json.string(target, "app", ""))) {
                respond(exchange, 404, error("no such target for this application"));
                return;
            }
            if (!account.changes(app)) {
                respond(exchange, 403, error("you are not allowed to replay requests of this application"));
                return;
            }
            int days = (int) Math.max(1, Math.min(RequestLog.MAX_DAYS, Json.number(request, "days", 5)));
            audit.record(account.name, "replay.check", app + " target=" + target.get("url") + " days=" + days);
            respond(exchange, 200, Json.write(sender.startCheck(app, target, days)));
        } else if ("GET".equals(method) && path.startsWith("/replay/check/")) {
            Map<String, Object> check = sender.check(path.substring("/replay/check/".length()));
            if (check == null || !account.sees(Json.string(check, "app", ""))) {
                respond(exchange, 404, error("no such check"));
                return;
            }
            respond(exchange, 200, Json.write(check));
        } else {
            respond(exchange, 405, error("unsupported request"));
        }
    }

    /** Reading requests is recorded, at most once a minute for the same person and kind of reading. */
    private void audit(User account, String action, String detail) {
        if (reads.firstInAMinute(account.name + '|' + action + '|' + detail, System.currentTimeMillis())) {
            audit.record(account.name, action, detail);
        }
    }

    private void audit(HttpExchange exchange) throws IOException {
        User account = user(exchange);
        if (account == null) {
            return;
        }
        if (!account.seesEverything()) {
            respond(exchange, 403, error("the audit log is for users who can see every application"));
            return;
        }
        respond(exchange, 200, lines(audit.latest((int) Math.max(1, Math.min(1000, parse(query(exchange).get("limit"), 100))))));
    }

    /** The web screen: the files of the built interface. It holds no data; everything it shows comes from the interface above. */
    private void page(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("/favicon.ico".equals(path)) {
            exchange.sendResponseHeaders(204, -1); // no icon; an empty answer keeps browsers quiet
            return;
        }
        String file = "/".equals(path) ? "index.html" : path.substring(1);
        if (!"GET".equals(exchange.getRequestMethod()) || !file.matches("[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*(\\.[A-Za-z0-9]+)?")) {
            respond(exchange, 404, error("not found"));
            return;
        }
        boolean font = file.endsWith(".woff2");
        String type = font ? "font/woff2" : file.endsWith(".js") ? "text/javascript; charset=utf-8"
                : file.endsWith(".css") ? "text/css; charset=utf-8" : file.endsWith(".svg") ? "image/svg+xml" : "text/html; charset=utf-8";
        try (InputStream in = HttpApi.class.getResourceAsStream("/dev/lupa/server/web/" + file)) {
            if (in == null) {
                respond(exchange, 404, error("not found"));
                return;
            }
            byte[] bytes = in.readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", type);
            // Only this server's own files may load or be called, and the page cannot be framed.
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            boolean fingerprinted = file.startsWith("assets/");
            exchange.getResponseHeaders().set("Cache-Control", font || fingerprinted ? "public, max-age=86400" : "no-store");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /**
     * A person or tool with a token. {@code apps} null means every application; {@code write} false
     * means the user can look but cannot create or remove probes.
     */
    public static final class User {
        final String name;
        final Set<String> apps;
        final boolean write;

        public User(String name, Set<String> apps, boolean write) {
            this.name = name;
            this.apps = apps;
            this.write = write;
        }

        boolean seesEverything() {
            return apps == null;
        }

        boolean sees(String app) {
            return apps == null || apps.contains(app);
        }

        boolean changes(String app) {
            return write && sees(app);
        }
    }

    /** The user the bearer token belongs to. Answers 401 and returns null if there is none. */
    private User user(HttpExchange exchange) throws IOException {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring("Bearer ".length()).trim();
            User found = accounts.bySession(token);
            for (Map.Entry<String, User> entry : users.byToken().entrySet()) { // compare with every token: no early exit
                if (same(token, entry.getKey())) {
                    found = entry.getValue();
                }
            }
            if (found != null) {
                return found;
            }
        }
        respond(exchange, 401, error("a valid 'Authorization: Bearer <token>' header is required"));
        return null;
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // ---- plumbing

    private static String body(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
                if (buffer.size() > MAX_BODY) {
                    throw new IllegalArgumentException("request body is too large");
                }
            }
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> values = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int equals = pair.indexOf('=');
                if (equals > 0) {
                    values.put(URLDecoder.decode(pair.substring(0, equals), StandardCharsets.UTF_8),
                            URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8));
                }
            }
        }
        return values;
    }

    private static long parse(String text, long fallback) {
        try {
            return text == null ? fallback : Long.parseLong(text.trim());
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** A JSON array with one element per line, which reads well in a terminal. */
    private static String lines(List<Map<String, Object>> items) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            out.append(i == 0 ? "\n  " : ",\n  ").append(Json.write(items.get(i)));
        }
        return out.append("\n]").toString();
    }

    private static String error(String message) {
        return Json.write(Json.object("error", message));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = (body + "\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        // A screen asks for the same lists every few seconds. A large answer that has not changed is
        // not sent again, and one that has is sent compressed to whoever can read that.
        if (status == 200 && "GET".equals(exchange.getRequestMethod()) && bytes.length > 2048) {
            String tag = "\"" + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + "-" + bytes.length + "\"";
            exchange.getResponseHeaders().set("ETag", tag);
            exchange.getResponseHeaders().set("Cache-Control", "private, no-cache");
            if (tag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                exchange.sendResponseHeaders(304, -1);
                exchange.close();
                return;
            }
            String accepts = exchange.getRequestHeaders().getFirst("Accept-Encoding");
            if (accepts != null && accepts.contains("gzip")) {
                java.io.ByteArrayOutputStream packed = new java.io.ByteArrayOutputStream(bytes.length / 4);
                try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(packed)) {
                    gzip.write(bytes);
                }
                bytes = packed.toByteArray();
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            }
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
