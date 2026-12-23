package dev.lupa.server.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.server.storage.JsonLines;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditLogTest {
    @TempDir
    Path folder;

    @Test
    void theFileStaysWithinItsLimitAndKeepsTheNewest() throws Exception {
        Path file = folder.resolve("audit.jsonl");
        AuditLog log = new AuditLog(new JsonLines(file), 1000);
        for (int i = 0; i < 3500; i++) {
            log.record("ayla", "events.read", "n=" + i);
        }
        assertTrue(Files.readAllLines(file).size() <= 1100, "a tenth over the limit at most");
        assertEquals("n=3499", log.latest(1).get(0).get("detail"));

        AuditLog again = new AuditLog(new JsonLines(file), 1000);
        assertEquals(1000, Files.readAllLines(file).size(), "trimmed when the server starts");
        assertEquals("n=3499", again.latest(1).get(0).get("detail"));
    }
}
