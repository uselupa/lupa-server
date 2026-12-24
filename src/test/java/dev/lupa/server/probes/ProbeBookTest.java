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
import java.time.Instant;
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
        book.report("orders", "agent-a", "p1", "ACTIVE", 0, "", "");
        assertEquals("ACTIVE", book.all().get(0).get("status"));
    }

    @Test
    void creationAndExpiryUseTheSameInstantAndSurviveRestart() {
        Instant before = Instant.now();
        Map<String, Object> probe = book.create(line("ttl", 120L), "ayla");
        Instant created = Instant.parse((String) probe.get("createdAt"));
        assertFalse(created.isBefore(before));
        assertFalse(created.isAfter(Instant.now()));
        assertEquals(created.plusSeconds(120), Instant.parse((String) probe.get("expiresAt")));
        assertEquals(120L, Json.number(probe, "ttl", 0));
        ProbeBook again = new ProbeBook(new JsonLines(folder.resolve("probes.jsonl")));
        Map<String, Object> stored = again.all().get(0);
        assertEquals(probe.get("createdAt"), stored.get("createdAt"));
        assertEquals(probe.get("expiresAt"), stored.get("expiresAt"));
        assertEquals(120L, Json.number(stored, "ttl", 0));
        assertEquals(stored.get("createdAt"), again.active("orders").get(0).get("createdAt"));
    }

    @Test
    void hitLimitKeepsOriginalCreationAndTtl() {
        Map<String, Object> probe = book.create(line("ttl", 600L, "maxHits", 1L), "ayla");
        book.report("orders", "agent-a", (String) probe.get("id"), "ACTIVE", 1, "", "");
        Map<String, Object> ended = book.all().get(0);
        assertEquals(probe.get("createdAt"), ended.get("createdAt"));
        assertEquals(600L, Json.number(ended, "ttl", 0));
        assertEquals("limit", ended.get("ended"));
        assertTrue(Instant.parse((String) ended.get("expiresAt")).isBefore(
                Instant.parse((String) probe.get("expiresAt"))));
        assertTrue(book.active("orders").isEmpty());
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
        book.report("orders", "agent-a", "p1", "ACTIVE", 6, "", "");
        assertEquals(1, book.active("orders").size());
        book.report("orders", "agent-b", "p1", "ACTIVE", 5, "", "");
        assertTrue(book.active("orders").isEmpty(), "6 + 5 hits used up a budget of 10");
        Map<String, Object> view = book.all().get(0);
        assertEquals("EXPIRED", view.get("status"));
        assertEquals(11L, Json.number(view, "hits", 0));
    }

    @Test
    void aReportFromAnotherApplicationIsIgnored() {
        book.create(line(), "ayla");
        book.report("billing", "agent-x", "p1", "ACTIVE", 500, "", "");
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

    @Test
    void aWatchWaitsForAgentsWhenTheInstancesThatHadItAreGone() {
        book.create(line(), "ayla");
        book.report("orders", "agent-a", "p1", "ACTIVE", 7, "", "");
        assertEquals("ACTIVE", book.all(agent -> true).get(0).get("status"));
        Map<String, Object> alone = book.all(agent -> false).get(0);
        assertEquals("WAITING_FOR_AGENTS", alone.get("status"));
        assertEquals(7L, Json.number(alone, "hits", 0), "what was captured still counts");
        book.report("orders", "agent-b", "p1", "LINE_NOT_FOUND", 0, "", "");
        assertEquals("NOT_ACTIVE", book.all("agent-b"::equals).get(0).get("status"), "only the instance that is connected counts");
    }

    @Test
    void theSameWatchBySamePersonIsFoundAndAnythingElseIsNot() {
        book.create(line("endLine", 15L, "when", "total > 3"), "ayla");
        assertEquals("p1", book.running(line("endLine", 15L, "when", " total > 3 ", "ttl", 60L), "ayla").get("id"));
        assertNull(book.running(line("endLine", 15L, "when", "total > 3"), "murad"), "another person has a watch of their own");
        assertNull(book.running(line("endLine", 15L), "ayla"), "another condition is another watch");
        assertNull(book.running(line("endLine", 16L, "when", "total > 3"), "ayla"));
        assertNull(book.running(line("endLine", 15L, "when", "total > 3", "expr", List.of("total")), "ayla"));
        assertNull(book.running(line("endLine", 15L, "when", "total > 3", "instances", List.of("agent-a")), "ayla"));
        book.remove("p1");
        assertNull(book.running(line("endLine", 15L, "when", "total > 3"), "ayla"));
    }

    @Test
    void aWatchThatNoInstanceCouldPlaceMayBeTriedAgain() {
        book.create(line(), "ayla");
        book.report("orders", "agent-a", "p1", "LINE_NOT_FOUND", 0, "no code there", "");
        assertNull(book.running(line(), "ayla"));
        book.report("orders", "agent-b", "p1", "PENDING", 0, "", "");
        assertEquals("p1", book.running(line(), "ayla").get("id"));
    }

    @Test
    void onlyNumbersThatWereGivenOutAreKnown() {
        book.create(line(), "ayla");
        book.remove("p1");
        assertTrue(book.given("p1"), "captures can outlive their watch");
        for (String id : new String[] {"p2", "p0", "p", "x", "", null, "p99999999999999999999"}) {
            assertFalse(book.given(id), id);
        }
    }

    private static final String BLOCK = "{\"app\":\"orders\",\"class\":\"shop.OrderService\",\"line\":30,\"endLine\":38}";

    @Test
    void aProbeEndsWhenOnlyOtherCodeIsRunning() {
        ProbeBook book = new ProbeBook(new JsonLines(folder.resolve("changed.jsonl")));
        String id = (String) book.create(Json.parseObject(BLOCK), "ayla").get("id");
        java.util.Set<String> online = new java.util.HashSet<>(java.util.Set.of("old", "new"));
        book.report("orders", "old", id, "ACTIVE", 3, "", "python:aaa");
        book.report("orders", "new", id, "ACTIVE", 4, "", "python:bbb");
        assertTrue(book.codeChanged(id, "new"));
        assertFalse(book.codeChanged(id, "old"));
        assertEquals(1, book.active("orders", "old").size());
        assertEquals(0, book.active("orders", "new").size(), "an instance with other code is not asked to watch these lines");
        book.endWhereCodeChanged("orders", online::contains);
        assertEquals(1, book.active("orders").size(), "an instance with the old code is still there, as in a rolling deployment");
        online.remove("old");
        book.endWhereCodeChanged("orders", online::contains);
        assertEquals(0, book.active("orders").size());
        assertEquals("changed", book.all().get(0).get("ended"));
        assertEquals(3L, book.all().get(0).get("hits"), "what the other code reported does not count");
    }

    @Test
    void theSameCodeAfterARestartGoesOn() {
        ProbeBook book = new ProbeBook(new JsonLines(folder.resolve("same.jsonl")));
        String id = (String) book.create(Json.parseObject(BLOCK), "ayla").get("id");
        book.report("orders", "old", id, "ACTIVE", 3, "", "python:aaa");
        book = new ProbeBook(new JsonLines(folder.resolve("same.jsonl")));
        book.report("orders", "again", id, "ACTIVE", 0, "", "python:aaa");
        book.report("orders", "older-agent", id, "ACTIVE", 0, "", "");
        book.report("orders", "other-kind", id, "ACTIVE", 0, "", "java:ccc");
        book.endWhereCodeChanged("orders", agent -> agent.equals("again"));
        assertEquals(1, book.active("orders").size());
        assertFalse(book.codeChanged(id, "older-agent"));
        assertFalse(book.codeChanged(id, "other-kind"));
    }
}
