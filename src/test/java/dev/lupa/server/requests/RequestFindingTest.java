package dev.lupa.server.requests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;

/** Looking for requests by their status, and the sentence before one that changed data is sent again. */
class RequestFindingTest {

    @TempDir
    Path folder;
    private RequestLog log;

    @BeforeEach
    void three() {
        log = new RequestLog(new JsonLines(folder.resolve("requests.jsonl")), new JsonLines(folder.resolve("settings.jsonl")), 5, 1000);
        log.capture("orders", true);
        for (Object[] one : new Object[][] {{"/orders/1", 200}, {"/orders/2", 500}, {"/orders/500", 200}, {"/orders/3", 503}}) {
            log.add("orders", "a1", "host", Json.object("time", java.time.Instant.now().toString(), "method", "GET", "path", one[0], "status", one[1], "ms", 3));
        }
    }

    private List<String> paths(String status, String word) {
        return log.list("orders", status, "", word, "", 100).stream().map(found -> String.valueOf(found.get("path"))).sorted().toList();
    }

    @Test
    void aStatusNumberIsFound() {
        assertEquals(List.of("/orders/2", "/orders/500"), paths("", "500"));
        assertEquals(List.of("/orders/2"), paths("500", ""));
        assertEquals(List.of("/orders/2", "/orders/3"), paths("5xx", ""));
        assertEquals(List.of("/orders/1"), paths("", "orders/1"));
    }

    @Test
    void oneStatementChangesAndTwoChange() {
        Map<String, Object> insert = Json.object("kind", "update", "sql", "insert into orders values (1)");
        Map<String, Object> target = Json.object("name", "test", "url", "http://127.0.0.1:1", "allowChanges", true);
        Replay replay = new Replay(new JsonLines(folder.resolve("targets.jsonl")), log);
        String one = replay.one(Json.object("id", "r1", "method", "GET", "path", "/x", "calls", List.of(insert)), target).toString();
        String two = replay.one(Json.object("id", "r1", "method", "GET", "path", "/x", "calls", List.of(insert, insert)), target).toString();
        assertTrue(one.contains("ran 1 statement that changes data."), one);
        assertTrue(two.contains("ran 2 statements that change data."), two);
    }
}
