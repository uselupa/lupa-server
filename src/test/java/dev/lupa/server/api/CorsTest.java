// Copyright The Lupa Authors
// SPDX-License-Identifier: Apache-2.0
package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.*;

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
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CorsTest {
    private static final String TOKEN = "admintoken_0123456789";
    private static final String WEB = "https://web.example.com";
    private static final List<String> ALLOWED = List.of(WEB, "tauri://localhost", "http://tauri.localhost",
            "https://tauri.localhost", "http://localhost:5173");
    @TempDir Path folder;
    private HttpApi api;
    private String base;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Users users = new Users();
        users.add("admin:" + TOKEN);
        api = new HttpApi(new ProbeBook(new JsonLines(folder.resolve("probes.jsonl"))),
                new EventLog(new JsonLines(folder.resolve("events.jsonl")), 1000),
                new AuditLog(new JsonLines(folder.resolve("audit.jsonl"))), new AgentDirectory(), users,
                new Accounts(new JsonLines(folder.resolve("accounts.jsonl")), new JsonLines(folder.resolve("sessions.jsonl"))),
                "agentkey_0123456789");
        api.start("127.0.0.1", port, null);
        base = "http://127.0.0.1:" + port;
    }

    private HttpResponse<String> call(String method, String origin, boolean auth) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "/me"))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (origin != null) request.header("Origin", origin);
        if (auth) request.header("Authorization", "Bearer " + TOKEN);
        if ("OPTIONS".equals(method)) {
            request.header("Access-Control-Request-Method", "GET");
            request.header("Access-Control-Request-Headers", "authorization, content-type");
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertOrigin(HttpResponse<String> response, String origin) {
        assertEquals(origin, response.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        assertTrue(response.headers().allValues("Access-Control-Allow-Credentials").isEmpty());
    }

    @Test
    void webAndDesktopPreflightsAndAuthenticatedRequests() throws Exception {
        api.allowOrigins(ALLOWED);
        for (String origin : ALLOWED) {
            var preflight = call("OPTIONS", origin, false);
            assertEquals(204, preflight.statusCode());
            assertEquals("", preflight.body());
            assertOrigin(preflight, origin);
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Authorization"));
            assertTrue(preflight.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("GET"));
            var authorized = call("GET", origin, true);
            assertEquals(200, authorized.statusCode());
            assertOrigin(authorized, origin);
            var unauthorized = call("GET", origin, false);
            assertEquals(401, unauthorized.statusCode());
            assertOrigin(unauthorized, origin);
        }
    }

    @Test
    void refusesUnlistedOriginsAndKeepsDefaultOff() throws Exception {
        assertOrigin(call("GET", WEB, true), null);
        api.allowOrigins(ALLOWED);
        for (String origin : List.of("https://web.example.com.evil.test", "http://web.example.com",
                "https://web.example.com:444", "tauri://other", "null", "*")) {
            assertOrigin(call("GET", origin, true), null);
            assertOrigin(call("OPTIONS", origin, false), null);
        }
        var absent = call("GET", null, true);
        assertEquals(200, absent.statusCode());
        assertOrigin(absent, null);
        assertTrue(absent.headers().allValues("Vary").contains("Origin"));
        assertTrue(call("GET", "https://other.example.com", true).headers().allValues("Vary").contains("Origin"));
        var duplicate = HttpRequest.newBuilder(URI.create(base + "/me"))
                .header("Origin", WEB).header("Origin", "https://other.example.com")
                .header("Authorization", "Bearer " + TOKEN).GET().build();
        assertOrigin(client.send(duplicate, HttpResponse.BodyHandlers.ofString()), null);
    }

    @Test
    void rejectsInvalidConfigurationWithoutReplacingThePreviousAllowlist() throws Exception {
        api.allowOrigins(List.of("  " + WEB + "/  ", "", "http://[::1]:5173"));
        for (String invalid : List.of("*", "null", "https://*.example.com", "https://example.com/path",
                "https://user@example.com", "https://example.com?query", "https://example.com#fragment",
                "http://localhost:99999", "https://example.com:", "tauri://other", "file://localhost")) {
            assertThrows(IllegalArgumentException.class, () -> api.allowOrigins(List.of(WEB, invalid)), invalid);
        }
        assertOrigin(call("GET", WEB, true), WEB);
        assertOrigin(call("GET", "http://[::1]:5173", true), "http://[::1]:5173");
        api.allowOrigins(List.of());
        assertOrigin(call("GET", WEB, true), null);
    }
}
