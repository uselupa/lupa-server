package dev.lupa.server;

import java.io.IOException;
import java.net.SocketException;
import java.nio.channels.UnresolvedAddressException;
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
 * Web requests that applications report are kept for {@code --request-days} days (default 5, at most 14)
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
 * An empty {@code apps} part ({@code name:token::read}) or an empty item in a {@code +} list
 * ({@code a++b}) is refused as a bad entry; write {@code *} for every application instead.
 *
 * Users and the agent key can also come from the environment: LUPA_USERS (name:token,name:token)
 * and LUPA_AGENT_KEY. Whatever is missing is generated and printed once at startup.
 */
public final class LupaServer {

    private LupaServer() {
    }

    static final String HELP = """
            The Lupa server: put watches on running applications and read what they catch, on http://127.0.0.1:7400

            java -jar lupa-server.jar [options]

              --port 7400                the port
              --bind 127.0.0.1           the address to listen on; 0.0.0.0 lets other machines in
              --data ./lupa-data         the folder for everything that is kept
              --sources /path,/another   folders with the code of your applications, to show it (or LUPA_SOURCES)
              --agent-key KEY            the key of the agents; without it one is made and kept (or LUPA_AGENT_KEY)
              --user name:token[:apps[:read]]   a person or tool with a token; may be given more than once (or LUPA_USERS)
              --users-file FILE          the same, one in a line; read again whenever it changes
              --discover on|off          connect programs of this machine from the screen (or LUPA_DISCOVER)
              --public-url URL           the address applications use, when it is another one (or LUPA_PUBLIC_URL)
              --allow-origin URL,URL     web pages from there may use this server (or LUPA_ALLOW_ORIGIN)
              --trust-proxy ADDRESS,...  the reverse proxies in front of this server (or LUPA_TRUST_PROXY)
              --tls-keystore FILE        speak https; the password is read from LUPA_TLS_PASSWORD
              --keep-events 100000       how many captured events stay, 1000 or more
              --request-days 5           how many days web requests are kept, 1 to 14
              --keep-requests 50000      how many web requests are kept, 100 or more
              --keep-audit 100000        how many entries the history holds, 1000 or more
              --version                  the version
              --help                     this text

            Guide: https://github.com/uselupa/lupa""";

    /** Something in the options is wrong: one sentence for the person who typed them. */
    static final class Usage extends Exception {
        private static final long serialVersionUID = 1L;

        Usage(String message) {
            super(message);
        }
    }

    public static void main(String[] args) throws Exception {
        try {
            run(args);
        } catch (Usage wrong) {
            System.err.println("lupa server: " + wrong.getMessage());
            System.exit(2);
        }
    }

    /** A number option. Outside its limits it is refused, or the nearest one is used and said. */
    static int number(String option, String value, int least, int most, boolean strict) throws Usage {
        long given;
        try {
            given = Long.parseLong(value.trim());
        } catch (NumberFormatException wrong) {
            throw new Usage(option + " needs a number, not '" + value + "'");
        }
        int used = (int) Math.max(least, Math.min(most, given));
        if (used != given) {
            String limits = most == Integer.MAX_VALUE ? least + " or more" : "from " + least + " to " + most;
            if (strict) {
                throw new Usage(option + " has to be " + limits + ", not " + value);
            }
            System.err.println(option + " has to be " + limits + ", not " + value + ": " + used + " is used");
        }
        return used;
    }

    private static String version() {
        String version = LupaServer.class.getPackage().getImplementationVersion();
        return version == null ? "(built from source)" : version;
    }

    private static void run(String[] args) throws Exception {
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
        for (int i = 0; i < args.length; i += 2) {
            String option = args[i];
            if (option.equals("--help") || option.equals("-h") || option.equals("help")) {
                System.out.println(HELP);
                return;
            }
            if (option.equals("--version") || option.equals("version")) {
                System.out.println("lupa server " + version());
                return;
            }
            if (!HELP.contains("\n  " + option + " ")) {
                throw new Usage("unknown option " + option + ". See --help for the list");
            }
            if (i + 1 == args.length) {
                throw new Usage(option + " needs a value. See --help");
            }
            String value = args[i + 1];
            switch (option) {
                case "--port": port = number(option, value, 1, 65_535, true); break;
                case "--sources": sources = value; break;
                case "--allow-origin": allowOrigin = value; break;
                case "--bind": bind = value; break;
                case "--discover": discover = value; break;
                case "--public-url": publicUrl = value; break;
                case "--data": data = Path.of(value); break;
                case "--user": users.add(value); break;
                case "--users-file":
                    if (!Files.isReadable(Path.of(value)) || Files.isDirectory(Path.of(value))) {
                        throw new Usage("--users-file: there is no file " + value + " that can be read");
                    }
                    users.file(Path.of(value));
                    break;
                case "--tls-keystore":
                    keystore = Path.of(value);
                    if (!Files.isRegularFile(keystore)) {
                        throw new Usage("--tls-keystore: there is no file " + value);
                    }
                    break;
                case "--keep-events": keepEvents = number(option, value, 1000, Integer.MAX_VALUE, false); break;
                case "--request-days": requestDays = number(option, value, 1, RequestLog.MAX_DAYS, false); break;
                case "--keep-requests": keepRequests = number(option, value, 100, Integer.MAX_VALUE, false); break;
                case "--keep-audit": keepAudit = number(option, value, 1000, Integer.MAX_VALUE, false); break;
                case "--trust-proxy": trustProxy = value; break;
                case "--agent-key": agentKey = value; break;
                default: throw new Usage("unknown option " + option + ". See --help for the list");
            }
        }
        if (sources != null) {
            for (String folder : sources.split(",")) {
                if (!folder.isBlank() && !Files.isDirectory(Path.of(folder.trim()))) {
                    System.err.println("--sources: there is no folder " + folder.trim() + ", so no code is shown from it");
                }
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
                JsonLines.ownerOnly(kept);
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
            } catch (IOException wrong) {
                throw new Usage("--tls-keystore: " + keystore + " could not be opened; check the file and the password in LUPA_TLS_PASSWORD");
            }
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password.toCharArray());
            tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
        }
        try {
            api.start(bind, port, tls);
        } catch (java.net.BindException taken) {
            boolean inUse = String.valueOf(taken.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("in use");
            throw new Usage(inUse ? "port " + port + " is in use by another program. Stop that one, or choose another port with --port"
                    : "cannot listen on " + bind + ":" + port + " (" + taken.getMessage() + ")");
        } catch (SocketException | UnresolvedAddressException wrong) {
            throw new Usage("cannot listen on " + bind + ":" + port + (wrong.getMessage() == null ? ", there is no such address" : " (" + wrong.getMessage() + ")"));
        }
        System.out.println("lupa server listening on " + (tls == null ? "http" : "https") + "://" + bind + ":" + port + " (web screen at /), data in "
                + data.toAbsolutePath());
    }

    private static String random() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
