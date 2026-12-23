package dev.lupa.server.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Screens ask for the same values every few seconds. This lets one audit entry a minute through for the same
 * reading. What it remembers is bounded: entries older than a minute are forgotten, and there is a ceiling.
 */
final class ReadThrottle {

    static final long QUIET_MILLIS = 60_000;
    static final int MAX_ENTRIES = 10_000;

    // In the order they were written down, so the oldest is always first.
    private final Map<String, Long> written = new LinkedHashMap<>();

    /** True if this reading has not been written down in the last minute; it then counts as written now. */
    synchronized boolean firstInAMinute(String reading, long now) {
        var oldest = written.entrySet().iterator();
        while (oldest.hasNext()) {
            if (now - oldest.next().getValue() <= QUIET_MILLIS) {
                break;
            }
            oldest.remove();
        }
        if (written.containsKey(reading)) {
            return false;
        }
        if (written.size() >= MAX_ENTRIES) {
            var first = written.entrySet().iterator();
            first.next();
            first.remove();
        }
        written.put(reading, now);
        return true;
    }

    synchronized int size() {
        return written.size();
    }
}
