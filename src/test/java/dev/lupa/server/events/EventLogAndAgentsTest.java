package dev.lupa.server.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.server.agents.AgentDirectory;
import dev.lupa.server.storage.JsonLines;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventLogAndAgentsTest {
    @TempDir
    Path folder;

    @Test
    void eventsAreKeptPerApplicationAndWatch() {
        EventLog log = new EventLog(new JsonLines(folder.resolve("events.jsonl")), 1000);
        log.add("orders", "agent-a", "host-1", "p1", "2026-12-11T10:00:00.000Z", "OrderService:12", "total=1", 0);
        log.add("orders", "agent-a", "host-1", "p2", "2026-12-11T10:00:01.000Z", "OrderService:13", "total=2", 0);
        log.add("billing", "agent-b", "host-2", "p3", "2026-12-11T10:00:02.000Z", "Invoice:5", "sum=3", 0);
        assertEquals(2, log.latest("orders", null, 10).size());
        assertEquals(1, log.latest("orders", "p2", 10).size());
        assertEquals("total=2", log.latest("orders", "p2", 10).get(0).get("text"));
        assertEquals(1, log.latest("orders", null, 1).size());
        assertTrue(log.latest("nothing", null, 10).isEmpty());
    }

    @Test
    void runsOfAWatchAreCountedFromTheirNumbers() {
        EventLog log = new EventLog(new JsonLines(folder.resolve("events.jsonl")), 1000);
        for (int run = 1; run <= 3; run++) {
            log.add("orders", "agent-a", "host-1", "p1", "", "OrderService:12", "", run);
            log.add("orders", "agent-a", "host-1", "p1", "", "OrderService:13", "", run);
        }
        log.add("orders", "agent-b", "host-1", "p1", "", "OrderService:12", "", 1); // another instance numbers its own runs
        log.add("orders", "agent-a", "host-1", "p2", "", "OrderService:12", "", 0); // an older agent does not number them
        String now = "2026-12-11T10:00:00.000Z";
        log.add("orders", "agent-a", "host-1", "p3", now, "OrderService:20", "", 4);
        log.add("orders", "agent-a", "host-1", "p3", now, "OrderService.lambda:20", "", 5); // the lambda ran on another thread
        log.add("orders", "agent-a", "host-1", "p3", now, "OrderService.lambda:31", "", 6); // nobody saw who handed this one over
        assertEquals(4, log.runs().get("p1")[0]);
        assertEquals(7, log.runs().get("p1")[1]);
        assertEquals(0, log.runs().get("p2")[0]);
        assertEquals(2, log.runs().get("p3")[0]);
    }

    @Test
    void eventsAndTheHighestWatchNumberSurviveARestart() {
        JsonLines file = new JsonLines(folder.resolve("events.jsonl"));
        EventLog log = new EventLog(file, 1000);
        log.add("orders", "agent-a", "host-1", "p7", "2026-12-11T10:00:00.000Z", "OrderService:12", "total=1", 0);
        log.add("orders", "agent-a", "host-1", "p12", "2026-12-11T10:00:01.000Z", "OrderService:13", "total=2", 0);
        EventLog again = new EventLog(new JsonLines(folder.resolve("events.jsonl")), 1000);
        assertEquals(2, again.latest("orders", null, 10).size());
        assertEquals(12, again.highestProbeNumber());
    }

    @Test
    void instancesAreGroupedByApplicationWithTheirCommit() {
        AgentDirectory agents = new AgentDirectory();
        agents.seen("a1", "orders", "host-1", 100, "0a7bfc6d2e4f");
        agents.seen("a2", "orders", "host-2", 200, "not a commit");
        agents.seen("b1", "billing", "host-3", 300);
        assertTrue(agents.known("a1"));
        assertFalse(agents.known("zz"));
        assertEquals(List.of("0a7bfc6"), agents.commits("orders"));
        assertTrue(agents.dismiss("a2"));
        assertFalse(agents.dismiss("a2"));
        assertTrue(agents.dismissed("a2"));
        assertFalse(agents.known("a2"));
        agents.seen("a2", "orders", "host-2", 200, "");
        assertTrue(agents.commits("billing").isEmpty());
        List<Map<String, Object>> applications = agents.applications();
        assertEquals(2, applications.size());
        Map<String, Object> orders = applications.stream().filter(app -> "orders".equals(app.get("app"))).findFirst().orElseThrow();
        assertEquals(2, ((List<?>) orders.get("agents")).size());
    }
}
