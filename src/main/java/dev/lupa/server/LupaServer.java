package dev.lupa.server;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.Base64;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import dev.lupa.server.agents.AgentDirectory;
import dev.lupa.server.api.Accounts;
import dev.lupa.server.api.HttpApi;
import dev.lupa.server.api.Users;
import dev.lupa.server.audit.AuditLog;
import dev.lupa.server.events.EventLog;
import dev.lupa.server.probes.ProbeBook;
import dev.lupa.server.requests.RequestLog;
import dev.lupa.server.storage.JsonLines;

/**
 * Starts the Lupa server: one place to set probes for every instance of an application, to read
 * what they capture, and to see who did what.
 *
 * <pre>
 * java -jar lupa-server.jar [--port 7400] [--bind 127.0.0.1] [--data ./lupa-data]
 *                           [--user name:token[:apps[:read]]]... [--users-file file] [--agent-key key]
 *                           [--tls-keystore file.p12] [--keep-events 100000]
 *                           [--request-days 5] [--keep-requests 50000] [--keep-audit 100000]
 *                           [--trust-proxy 10.0.0.5,10.1.0.0/16]
 * </pre>
 *
 * With {@code --tls-keystore} the server speaks HTTPS; the keystore is PKCS12 and its password
 * comes from the LUPA_TLS_PASSWORD environment variable. A users file is read again whenever it
 * changes. {@code --keep-events} is how many captured events stay on disk; older ones are dropped.
 * Web requests that applications report are kept for {@code --request-days} days (default 5, at most 30)
 * and at most {@code --keep-requests} of them.
 * {@code --keep-audit} is how many entries the history of who did what holds; older ones are dropped.
 * {@code --trust-proxy} (or LUPA_TRUST_PROXY) names the reverse proxies in front of this server, so that wrong
 * passwords are counted for the person behind the proxy and not for everyone who comes through it.
 * {@code --sources /path/to/checkout} (several, separated by commas; or LUPA_SOURCES) lets the web
 * screen show the watched application's source files, so a watch can be put on the line itself.
 *
 * A user sees every application unless {@code apps} names some, joined with {@code +}; use
 * {@code *} for all. Adding {@code :read} makes the user read-only.
 * Examples: {@code aysel:token}, {@code murad:token:orders+billing}, {@code auditor:token:*:read}.
 *
 * Users and the agent key can also come from the environment: LUPA_USERS (name:token,name:token)
 * and LUPA_AGENT_KEY. Whatever is missing is generated and printed once at startup.
 */
public final class LupaServer {

    private LupaServer() {
    }

    public static void main(String[] args) throws Exception {
        int port = 7400;
        String bind = "127.0.0.1";
        String discover = System.getenv("LUPA_DISCOVER");
        // the address applications use to reach this server, when it is not the one it listens on (containers, a proxy in front)
        String publicUrl = System.getenv("LUPA_PUBLIC_URL");
        Path data = Path.of("lupa-data");
        String agentKey = System.getenv("LUPA_AGENT_KEY");
        Users users = new Users();
        users.add(System.getenv("LUPA_USERS"));
        Path keystore = null;
        int keepEvents = 100_000;
        int requestDays = 5;
        int keepRequests = 50_000;
        int keepAudit = AuditLog.KEEP;
        String trustProxy = System.getenv("LUPA_TRUST_PROXY");
        String sources = System.getenv("LUPA_SOURCES");
        String allowOrigin = System.getenv("LUPA_ALLOW_ORIGIN");
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
                case "--port": port = Integer.parseInt(args[i + 1]); break;
                case "--sources": sources = args[i + 1]; break;
                case "--allow-origin": allowOrigin = args[i + 1]; break;
                case "--bind": bind = args[i + 1]; break;
                case "--discover": discover = args[i + 1]; break;
                case "--public-url": publicUrl = args[i + 1]; break;
                case "--data": data = Path.of(args[i + 1]); break;
                case "--user": users.add(args[i + 1]); break;
                case "--users-file": users.file(Path.of(args[i + 1])); break;
                case "--tls-keystore": keystore = Path.of(args[i + 1]); break;
                case "--keep-events": keepEvents = Math.max(1000, Integer.parseInt(args[i + 1])); break;
                case "--request-days": requestDays = Math.max(1, Math.min(RequestLog.MAX_DAYS, Integer.parseInt(args[i + 1]))); break;
                case "--keep-requests": keepRequests = Math.max(100, Integer.parseInt(args[i + 1])); break;
                case "--keep-audit": keepAudit = Math.max(1000, Integer.parseInt(args[i + 1])); break;
                case "--trust-proxy": trustProxy = args[i + 1]; break;
                case "--agent-key": agentKey = args[i + 1]; break;
                default:
                    System.err.println("unknown option " + args[i]);
                    System.exit(2);
            }
        }
        Accounts accounts = new Accounts(new JsonLines(data.resolve("accounts.jsonl")), new JsonLines(data.resolve("sessions.jsonl")));
        if (accounts.isEmpty()) {
            System.out.println("no account yet: open the web screen and create the first one with this setup code: "
                    + accounts.setupCode());
        }
        if (agentKey == null || agentKey.isBlank()) {
            // No key given: make one once and keep it with the data, so that applications already
            // connected still get in after the server restarts.
            Path kept = data.resolve("agent-key");
            if (Files.isRegularFile(kept)) {
                agentKey = Files.readString(kept).trim();
            }
            if (agentKey == null || agentKey.isBlank()) {
                agentKey = random();
                Files.createDirectories(data);
                Files.writeString(kept, agentKey + "\n");
                try {
                    Files.setPosixFilePermissions(kept, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException | java.io.IOException notPosix) {
                    // the file keeps the permissions of the data folder
                }
            }
            String address = ("0.0.0.0".equals(bind) ? "<this machine's address>" : bind) + ":" + port;
            System.out.println("to connect an application, start it with this agent option (the key is kept in " + kept + "):");
            System.out.println("  -javaagent:lupa-agent.jar=server=http://" + address + ",app=<a name>,key=" + agentKey);
            System.out.println("or, with the Spring Boot starter, set lupa.server=http://" + address + " and lupa.key=" + agentKey);
        }
        ProbeBook book = new ProbeBook(new JsonLines(data.resolve("probes.jsonl")));
        EventLog eventLog = new EventLog(new JsonLines(data.resolve("events.jsonl")), keepEvents);
        book.startAfter(eventLog.highestProbeNumber());
        HttpApi api = new HttpApi(
                book,
                eventLog,
                new AuditLog(new JsonLines(data.resolve("audit.jsonl")), keepAudit),
                new AgentDirectory(), users, accounts, agentKey);
        if (allowOrigin != null && !allowOrigin.isBlank()) {
            api.allowOrigins(java.util.Arrays.asList(allowOrigin.split(",")));
            System.out.println("web pages from these addresses may use this server: " + allowOrigin);
        }
        if (trustProxy != null && !trustProxy.isBlank()) {
            try {
                api.trustProxies(trustProxy);
            } catch (IllegalArgumentException wrong) {
                System.err.println("--trust-proxy: " + wrong.getMessage());
                System.exit(2);
            }
            System.out.println("the client address is taken from X-Forwarded-For when a request comes from: " + trustProxy);
        }
        api.sources(new dev.lupa.server.sources.Sources(sources));
        RequestLog requestLog = new RequestLog(new JsonLines(data.resolve("requests.jsonl")), new JsonLines(data.resolve("request-settings.jsonl")), requestDays, keepRequests);
        api.requests(requestLog);
        api.masking(new dev.lupa.server.settings.MaskingSettings(new JsonLines(data.resolve("masking-settings.jsonl"))));
        api.replay(new dev.lupa.server.requests.Replay(new JsonLines(data.resolve("replay-targets.jsonl")), requestLog));
        // Connecting the programs running on this machine from the web screen: on by default only
        // when nobody else can reach the server.
        boolean local = "127.0.0.1".equals(bind) || "localhost".equals(bind) || "::1".equals(bind);
        boolean discovering = discover == null || discover.isBlank() ? local : "on".equalsIgnoreCase(discover);
        api.discovery(new dev.lupa.server.discover.Discovery(discovering, data,
                publicUrl != null && !publicUrl.isBlank() ? publicUrl.trim().replaceAll("/+$", "")
                        : (keystore == null ? "http" : "https") + "://" + (local || "0.0.0.0".equals(bind) ? "127.0.0.1" : bind) + ":" + port, agentKey));
        SSLContext tls = null;
        if (keystore != null) {
            String password = System.getenv("LUPA_TLS_PASSWORD");
            if (password == null) {
                System.err.println("--tls-keystore needs the keystore password in LUPA_TLS_PASSWORD");
                System.exit(2);
            }
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keystore)) {
                store.load(in, password.toCharArray());
            }
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password.toCharArray());
            tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
        }
        api.start(bind, port, tls);
        System.out.println("lupa server listening on " + (tls == null ? "http" : "https") + "://" + bind + ":" + port + " (web screen at /), data in "
                + data.toAbsolutePath());
    }

    private static String random() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
