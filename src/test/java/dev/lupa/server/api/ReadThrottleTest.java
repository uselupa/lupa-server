package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ReadThrottleTest {
    private final ReadThrottle reads = new ReadThrottle();

    @Test
    void theSameReadingIsWrittenOnceAMinute() {
        assertTrue(reads.firstInAMinute("ayla|orders|p1", 1_000));
        assertFalse(reads.firstInAMinute("ayla|orders|p1", 61_000));
        assertTrue(reads.firstInAMinute("murad|orders|p1", 61_000));
        assertTrue(reads.firstInAMinute("ayla|orders|p1", 61_001), "a minute after it was written, not after it was last asked");
    }

    @Test
    void entriesOlderThanAMinuteAreForgotten() {
        for (int i = 0; i < 500; i++) {
            reads.firstInAMinute("ayla|orders|p" + i, 1_000);
        }
        reads.firstInAMinute("ayla|orders|p1", 100_000);
        assertEquals(1, reads.size());
    }

    @Test
    void thereIsACeiling() {
        for (int i = 0; i < ReadThrottle.MAX_ENTRIES + 2_000; i++) {
            reads.firstInAMinute("ayla|orders|p" + i, 1_000);
        }
        assertEquals(ReadThrottle.MAX_ENTRIES, reads.size());
    }
}
