package dev.lupa.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The options of the command line. */
class LupaServerTest {

    @Test
    void aNumberOutsideItsLimitsIsRefusedOrTheNearestIsUsed() throws Exception {
        assertEquals(7400, LupaServer.number("--port", "7400", 1, 65_535, true));
        assertEquals("--port has to be from 1 to 65535, not 99999",
                assertThrows(LupaServer.Usage.class, () -> LupaServer.number("--port", "99999", 1, 65_535, true)).getMessage());
        assertEquals("--port needs a number, not 'abc'",
                assertThrows(LupaServer.Usage.class, () -> LupaServer.number("--port", "abc", 1, 65_535, true)).getMessage());
        assertEquals(14, LupaServer.number("--request-days", "99", 1, 14, false));
        assertEquals(1000, LupaServer.number("--keep-events", "-5", 1000, Integer.MAX_VALUE, false));
        assertEquals(Integer.MAX_VALUE, LupaServer.number("--keep-events", "99999999999", 1000, Integer.MAX_VALUE, false));
    }

    @Test
    void theHelpNamesTheLimitThatIsUsed() {
        assertTrue(LupaServer.HELP.contains("1 to " + dev.lupa.server.requests.RequestLog.MAX_DAYS));
    }
}
