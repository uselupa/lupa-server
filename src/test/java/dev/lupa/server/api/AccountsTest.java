package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.lupa.server.storage.JsonLines;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AccountsTest {
    @TempDir
    Path folder;
    private Accounts accounts;

    private Accounts open() {
        return new Accounts(new JsonLines(folder.resolve("accounts.jsonl")), new JsonLines(folder.resolve("sessions.jsonl")));
    }

    @BeforeEach
    void oneAccount() {
        accounts = open();
        accounts.create("ayla", "long-password-1", List.of(), true);
    }

    @Test
    void theRightPasswordGivesASessionAndTheWrongOneDoesNot() {
        String token = accounts.signIn("ayla", "long-password-1");
        assertNotNull(token);
        assertEquals("ayla", accounts.bySession(token).name);
        assertNull(accounts.signIn("ayla", "wrong-password"));
        assertNull(accounts.signIn("nobody", "long-password-1"));
        assertNull(accounts.bySession("s_made-up"));
    }

    @Test
    void passwordsAndTokensAreNotWrittenToDisk() throws Exception {
        String token = accounts.signIn("ayla", "long-password-1");
        String stored = Files.readString(folder.resolve("accounts.jsonl")) + Files.readString(folder.resolve("sessions.jsonl"));
        assertFalse(stored.contains("long-password-1"));
        assertFalse(stored.contains(token));
    }

    @Test
    void aSessionSurvivesARestartAndSigningOutEndsIt() {
        String token = accounts.signIn("ayla", "long-password-1");
        Accounts restarted = open();
        assertEquals("ayla", restarted.bySession(token).name);
        restarted.signOut(token);
        assertNull(restarted.bySession(token));
        assertNull(open().bySession(token));
    }

    @Test
    void fiveWrongPasswordsLockTheNameForAWhile() {
        for (int i = 0; i < 5; i++) {
            assertNull(accounts.signIn("ayla", "wrong-password"));
        }
        assertThrows(IllegalArgumentException.class, () -> accounts.signIn("ayla", "long-password-1"), "locked even for the right password");
        assertNotNull(open().signIn("ayla", "long-password-1"), "the lock is not a way to shut someone out for good");
    }

    @Test
    void namesAndPasswordsHaveRules() {
        assertThrows(IllegalArgumentException.class, () -> accounts.create("a", "long-password-1", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("has space", "long-password-1", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("leyla", "short", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("ayla", "long-password-2", List.of(), true));
    }

    @Test
    void rightsComeFromTheAccount() {
        accounts.create("reader", "long-password-2", List.of("orders"), false);
        HttpApi.User user = accounts.bySession(accounts.signIn("reader", "long-password-2"));
        assertFalse(user.write);
        assertEquals(java.util.Set.of("orders"), user.apps);
        assertTrue(accounts.bySession(accounts.signIn("ayla", "long-password-1")).write);
    }

    @Test
    void removingSomeoneEndsTheirSessions() {
        String token = accounts.signIn("ayla", "long-password-1");
        assertTrue(accounts.remove("ayla"));
        assertNull(accounts.bySession(token));
        assertNull(accounts.signIn("ayla", "long-password-1"));
        assertFalse(accounts.remove("ayla"));
    }

    @Test
    void theSetupCodeIsNeededOnlyWhileThereIsNobody() {
        Accounts empty = new Accounts(new JsonLines(folder.resolve("other.jsonl")));
        assertTrue(empty.isEmpty());
        assertTrue(empty.setupCodeMatches(empty.setupCode()));
        assertFalse(empty.setupCodeMatches("guess"));
        assertFalse(accounts.isEmpty());
    }
}
