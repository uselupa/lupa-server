package dev.lupa.server.probes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.protocol.Json;
import dev.lupa.server.storage.JsonLines;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProbeBookTest {
    @TempDir
    Path folder;
    private ProbeBook book;

    @BeforeEach
    void emptyBook() {
        book = new ProbeBook(new JsonLines(folder.resolve("probes.jsonl")));
    }

    private Map<String, Object> line(Object... more) {
        Map<String, Object> request = Json.object("app", "orders", "kind", "line", "class", "shop.OrderService", "line", 12L);
        for (int i = 0; i < more.length; i += 2) {
            request.put((String) more[i], more[i + 1]);
        }
        return request;
    }

    @Test
    void aLineWatchGetsItsDefaults() {
        Map<String, Object> probe = book.create(line(), "ayla");
        assertEquals("p1", probe.get("id"));
        assertEquals("ayla", probe.get("createdBy"));
        assertEquals(1000L, Json.number(probe, "maxHits", 0));
        assertEquals(100L, Json.number(probe, "rate", 0));
        assertEquals(600L, Json.number(probe, "ttl", 0));
        assertEquals("WAITING_FOR_AGENTS", book.all().get(0).get("status"), "no instance has reported yet");
        book.report("orders", "agent-a", "p1", "ACTIVE", 0, "");
        assertEquals("ACTIVE", book.all().get(0).get("status"));
    }

    @Test
    void blocksAndErrorWatchesHaveTheirOwnDefaults() {
        Map<String, Object> block = book.create(line("endLine", 20L), "ayla");
        assertEquals(1000L, Json.number(block, "maxHits", 0));
        assertEquals(100L, Json.number(block, "rate", 0));
        Map<String, Object> errors = book.create(Json.object("app", "orders", "kind", "exception", "class", "shop.Coupons"), "ayla");
        assertEquals(200L, Json.number(errors, "maxHits", 0));
    }

    @Test
    void limitsAreKeptWithinBounds() {
        Map<String, Object> probe = book.create(line("maxHits", 999999L, "ttl", 999999L, "rate", 999999L), "ayla");
        assertEquals(1000L, Json.number(probe, "maxHits", 0));
        assertEquals(3600L, Json.number(probe, "ttl", 0));
        assertEquals(100L, Json.number(probe, "rate", 0));
    }

    @Test
    void requestsThatMakeNoSenseAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> book.create(line("app", "not an app!"), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("kind", "sideways"), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("class", "not a class"), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("class", "java.lang.String"), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("line", 0L), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("endLine", 12L), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("endLine", 200L), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("expr", List.of("a + b")), "a"));
        assertThrows(IllegalArgumentException.class, () -> book.create(line("when", "x".repeat(300)), "a"));
        assertThrows(IllegalArgumentException.class,
                () -> book.create(Json.object("app", "orders", "kind", "exception", "class", "shop.Coupons", "when", "a > 1"), "a"));
        assertTrue(book.all().isEmpty());
    }

    @Test
    void oneClassHasOneErrorWatchAtATime() {
        Map<String, Object> request = Json.object("app", "orders", "kind", "exception", "class", "shop.Coupons");
        book.create(request, "ayla");
        assertThrows(IllegalArgumentException.class, () -> book.create(Json.object("app", "orders", "kind", "exception", "class", "shop.Coupons"), "b"));
        book.create(Json.object("app", "billing", "kind", "exception", "class", "shop.Coupons"), "b");
    }

    @Test
    void agentsOnlyGetTheWatchesOfTheirApplication() {
        book.create(line(), "ayla");
        book.create(line("app", "billing"), "ayla");
        assertEquals(1, book.active("orders").size());
        assertEquals(1, book.active("billing").size());
        assertTrue(book.active("nothing").isEmpty());
        assertEquals("orders", book.appOf("p1"));
        assertTrue(book.belongsTo("p2", "billing"));
        assertFalse(book.belongsTo("p2", "orders"));
        assertNull(book.appOf("p9"));
    }

    @Test
    void theHitBudgetIsSharedByAllInstances() {
        book.create(line("maxHits", 10L), "ayla");
        book.report("orders", "agent-a", "p1", "ACTIVE", 6, "");
        assertEquals(1, book.active("orders").size());
        book.report("orders", "agent-b", "p1", "ACTIVE", 5, "");
        assertTrue(book.active("orders").isEmpty(), "6 + 5 hits used up a budget of 10");
        Map<String, Object> view = book.all().get(0);
        assertEquals("EXPIRED", view.get("status"));
        assertEquals(11L, Json.number(view, "hits", 0));
    }

    @Test
    void aReportFromAnotherApplicationIsIgnored() {
        book.create(line(), "ayla");
        book.report("billing", "agent-x", "p1", "ACTIVE", 500, "");
        assertEquals(0L, Json.number(book.all().get(0), "hits", -1));
    }

    @Test
    void removedWatchesAreGone() {
        book.create(line(), "ayla");
        assertEquals("p1", book.remove("p1").get("id"));
        assertNull(book.remove("p1"));
        assertTrue(book.all().isEmpty());
    }

    @Test
    void watchesAndNumberingSurviveARestart() {
        book.create(line(), "ayla");
        book.create(line(), "ayla");
        book.remove("p2");
        ProbeBook again = new ProbeBook(new JsonLines(folder.resolve("probes.jsonl")));
        assertEquals(1, again.all().size());
        again.startAfter(2);
        assertEquals("p3", again.create(line(), "ayla").get("id"), "a number is never given out twice, or old captures would show under a new watch");
        assertNotEquals("p2", again.all().get(1).get("id"));
    }
}
