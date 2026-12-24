package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.protocol.Json;
import dev.lupa.server.agents.AgentDirectory;
import dev.lupa.server.audit.AuditLog;
import dev.lupa.server.events.EventLog;
import dev.lupa.server.probes.ProbeBook;
import dev.lupa.server.storage.JsonLines;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The server as agents and people meet it, over HTTP. */
class ServerTest {
    private static final String TOKEN = "admintoken_0123456789";
    private static final String KEY = "agentkey_0123456789";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    Path folder;
    private String base;
    private AgentDirectory agents;

    @BeforeEach
    void start() throws Exception {
        start(null);
    }

    /** Starting again on the same folder is what a restart of the server is. */
    private void start(String proxies) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Users users = new Users();
        users.add("admin:" + TOKEN);
        users.add("murad:muradtoken_0123456789");
        agents = new AgentDirectory();
        Accounts accounts = new Accounts(new JsonLines(folder.resolve("accounts.jsonl")), new JsonLines(folder.resolve("sessions.jsonl")));
        if (accounts.isEmpty()) {
            accounts.create("ayla", "long-password-1", null, true);
        }
        HttpApi api = new HttpApi(new ProbeBook(new JsonLines(folder.resolve("probes.jsonl"))),
                new EventLog(new JsonLines(folder.resolve("events.jsonl")), 1000),
                new AuditLog(new JsonLines(folder.resolve("audit.jsonl"))), agents, users, accounts, KEY);
        api.trustProxies(proxies);
        api.start("127.0.0.1", port, null);
        base = "http://127.0.0.1:" + port;
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + path)).header("Authorization", "Bearer " + TOKEN));
    }

    private HttpResponse<String> watch(String token, String more) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + "/probes")).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString("{\"app\":\"orders\",\"class\":\"shop.OrderService\",\"line\":12" + more + "}")));
    }

    private Map<String, Object> sync(String more) throws Exception {
        HttpResponse<String> answer = send(HttpRequest.newBuilder(URI.create(base + "/agent/sync")).header("X-Lupa-Agent-Key", KEY)
                .POST(HttpRequest.BodyPublishers.ofString("{\"agent\":\"a1\",\"app\":\"orders\"" + more + "}")));
        assertEquals(200, answer.statusCode(), answer.body());
        return Json.parseObject(answer.body());
    }

    private int signIn(String password, String forwarded) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + "/session")).header("X-Forwarded-For", forwarded)
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"ayla\",\"password\":\"" + password + "\"}"))).statusCode();
    }

    @Test
    void theClassSearchWorksAgainAfterTheServerRestarts() throws Exception {
        assertEquals(true, sync("").get("sendClasses"), "a server without names asks for them");
        assertEquals(false, sync(",\"classes\":[\"shop.OrderService\"]").get("sendClasses"));
        assertTrue(get("/classes?app=orders&q=order").body().contains("shop.OrderService"));

        start(null);
        assertFalse(get("/classes?app=orders&q=order").body().contains("shop.OrderService"));
        assertEquals(true, sync("").get("sendClasses"));
        sync(",\"classes\":[\"shop.OrderService\"]");
        assertTrue(get("/classes?app=orders&q=order").body().contains("shop.OrderService"));
    }

    @Test
    void anApplicationWithoutClassesIsAskedOnlyOnce() throws Exception {
        assertEquals(true, sync("").get("sendClasses"));
        assertEquals(false, sync(",\"classes\":[]").get("sendClasses"));
        assertEquals(false, sync("").get("sendClasses"));
    }

    @Test
    void aDisconnectedApplicationLeavesItsWatchWaiting() throws Exception {
        watch(TOKEN, "");
        sync(",\"probes\":[{\"id\":\"p1\",\"status\":\"ACTIVE\",\"hits\":3}]");
        assertTrue(get("/probes").body().contains("\"status\":\"ACTIVE\",\"hits\":3"), get("/probes").body());
        agents.dismiss("a1");
        assertTrue(get("/probes").body().contains("\"status\":\"WAITING_FOR_AGENTS\",\"hits\":3"), get("/probes").body());
    }

    @Test
    void capturesKeepTheNumberOfTheirRun() throws Exception {
        watch(TOKEN, "");
        sync(",\"events\":[{\"time\":\"t1\",\"probe\":\"p1\",\"location\":\"Orders:4\",\"text\":\"a=1\",\"run\":7},"
                + "{\"time\":\"t2\",\"probe\":\"p1\",\"location\":\"Orders:5\",\"text\":\"a=1\"}]");
        String body = get("/events?app=orders&probe=p1").body();
        assertTrue(body.contains("\"location\":\"Orders:4\",\"text\":\"a=1\",\"run\":7"), body);
        assertTrue(body.contains("\"location\":\"Orders:5\",\"text\":\"a=1\"}"), "an older agent sends no number: " + body);
    }

    @Test
    void pressingWatchTwiceKeepsOneWatch() throws Exception {
        assertEquals(201, watch(TOKEN, "").statusCode());
        HttpResponse<String> again = watch(TOKEN, "");
        assertEquals(200, again.statusCode());
        assertEquals("p1", Json.parseObject(again.body()).get("id"));
        assertEquals(true, Json.parseObject(again.body()).get("existing"));
        assertEquals(201, watch("muradtoken_0123456789", "").statusCode(), "another person gets their own");
        assertEquals(201, watch(TOKEN, ",\"when\":\"total > 3\"").statusCode());
        assertEquals(400, watch(TOKEN, ",\"endLine\":500").statusCode());
    }

    @Test
    void madeUpWatchIdsDoNotFillTheHistory() throws Exception {
        watch(TOKEN, "");
        for (int i = 0; i < 300; i++) {
            assertEquals(200, get("/events?app=orders&probe=x" + i).statusCode());
        }
        get("/events?app=orders&probe=p1");
        get("/events?app=orders&probe=p1");
        List<String> reads = Files.readAllLines(folder.resolve("audit.jsonl")).stream().filter(line -> line.contains("events.read")).toList();
        assertEquals(2, reads.size(), reads.toString());
        assertTrue(reads.get(1).contains("probe=p1"), reads.toString());
    }

    @Test
    void aStrangerBehindATrustedProxyDoesNotLockOutTheRealPerson() throws Exception {
        start("127.0.0.1");
        for (int i = 0; i < 6; i++) {
            signIn("wrong-password", "198.51.100.66");
        }
        assertEquals(400, signIn("long-password-1", "198.51.100.66"), "the stranger's address is locked");
        assertEquals(200, signIn("long-password-1", "203.0.113.5"));
    }

    @Test
    void aForgedHeaderDoesNotGetAroundTheLock() throws Exception {
        for (int i = 0; i < 6; i++) {
            signIn("wrong-password", "198.51.100." + i);
        }
        assertEquals(400, signIn("long-password-1", "203.0.113.5"), "no proxy is trusted, so all of these come from one address");
    }
}
