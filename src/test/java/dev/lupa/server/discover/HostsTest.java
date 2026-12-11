package dev.lupa.server.discover;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.protocol.Json;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HostsTest {
    private static Map<String, Object> report(long pid) {
        return Json.object("available", true, "why", "", "processes",
                List.of(Json.object("pid", pid, "name", "orders", "app", "orders", "language", "java"),
                        Json.object("pid", pid + 1, "name", "worker", "app", "worker", "language", "python")));
    }

    @Test
    void aPickedProgramIsHandedToItsMachineOnce() {
        Hosts hosts = new Hosts();
        assertTrue(hosts.report("box/app", "box", "app", report(40), List.of()).isEmpty());
        assertNull(hosts.ask("box/app", 40, "orders"));
        List<Object> wanted = hosts.report("box/app", "box", "app", report(40), List.of());
        assertEquals(1, wanted.size());
        assertEquals("orders", ((Map<?, ?>) wanted.get(0)).get("app"));
        assertTrue(hosts.report("box/app", "box", "app", report(40), List.of()).isEmpty());
    }

    @Test
    void onlyListedJavaProgramsOnKnownMachinesAreAccepted() {
        Hosts hosts = new Hosts();
        hosts.report("box/app", "box", "app", report(40), List.of());
        assertNotNull(hosts.ask("box/app", 41, "worker"));
        assertNotNull(hosts.ask("box/app", 99, "orders"));
        assertNotNull(hosts.ask("elsewhere/app", 40, "orders"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theListCarriesTheLastProblemUntilATryWorks() {
        Hosts hosts = new Hosts();
        hosts.report("box/app", "box", "app", report(40), List.of(Json.object("pid", 40L, "problem", "did not take the agent")));
        Map<String, Object> box = (Map<String, Object>) hosts.list().get(0);
        List<Object> processes = Json.list(box, "processes");
        assertEquals("did not take the agent", ((Map<String, Object>) processes.get(0)).get("problem"));
        hosts.report("box/app", "box", "app", report(40), List.of(Json.object("pid", 40L, "problem", "")));
        box = (Map<String, Object>) hosts.list().get(0);
        assertNull(((Map<String, Object>) Json.list(box, "processes").get(0)).get("problem"));
    }
}
