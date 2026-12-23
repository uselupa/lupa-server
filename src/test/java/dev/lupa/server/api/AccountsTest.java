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
    void aStrangerCannotLockOutTheRealPerson() {
        for (int i = 0; i < 5; i++) {
            assertNull(accounts.signIn("ayla", "wrong-password", "203.0.113.9"));
        }
        assertThrows(IllegalArgumentException.class, () -> accounts.signIn("ayla", "wrong-password", "203.0.113.9"), "the stranger is locked");
        assertNotNull(accounts.signIn("ayla", "long-password-1", "198.51.100.4"), "ayla signs in from her own address");
    }

    @Test
    void oneAddressTryingManyNamesIsStoppedToo() {
        for (int i = 0; i < 30; i++) {
            assertNull(accounts.signIn("name" + i, "wrong-password", "203.0.113.9"));
        }
        assertThrows(IllegalArgumentException.class, () -> accounts.signIn("name99", "wrong-password", "203.0.113.9"));
        assertThrows(IllegalArgumentException.class, () -> accounts.signIn("ayla", "long-password-1", "203.0.113.9"), "that address is shut for every name");
        assertNotNull(accounts.signIn("ayla", "long-password-1", "198.51.100.4"));
    }

    @Test
    void countersOfNamesThatDoNotExistAreDroppedAfterAWhile() {
        long[] now = {1_000_000};
        accounts.useClock(() -> now[0]);
        for (int i = 0; i < 100; i++) {
            assertNull(accounts.signIn("ghost" + i, "wrong-password", "203.0.113." + (i % 5)));
        }
        assertTrue(accounts.counters() >= 100, "kept while they can still matter");
        now[0] += 11 * 60_000;
        assertNull(accounts.signIn("ghost-late", "wrong-password", "203.0.113.200"));
        assertTrue(accounts.counters() <= 2, "only the new one is kept, was " + accounts.counters());
    }

    @Test
    void aLockThatHasEndedIsDroppedAndTheNameWorksAgain() {
        long[] now = {1_000_000};
        accounts.useClock(() -> now[0]);
        for (int i = 0; i < 5; i++) {
            assertNull(accounts.signIn("ayla", "wrong-password", "203.0.113.9"));
        }
        now[0] += 61_000;
        assertNotNull(accounts.signIn("ayla", "long-password-1", "203.0.113.9"));
        now[0] += 11 * 60_000;
        assertNull(accounts.signIn("ayla", "wrong-password", "203.0.113.9"));
        assertEquals(2, accounts.counters(), "one for the name and address, one for the address");
    }

    @Test
    void theNumberOfCountersHasACeiling() {
        long[] now = {1_000_000};
        accounts.useClock(() -> now[0]);
        for (int i = 0; i < 12_000; i++) {
            accounts.signIn("x" + i, "wrong-password", "10." + (i / 250 % 250) + "." + (i % 250) + ".1");
            now[0] += 1;
        }
        assertTrue(accounts.counters() <= 10_000 + 2, "was " + accounts.counters());
    }

    @Test
    void namesAndPasswordsHaveRules() {
        assertThrows(IllegalArgumentException.class, () -> accounts.create("a", "long-password-1", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("has space", "long-password-1", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("leyla", "short", List.of(), true));
        assertThrows(IllegalArgumentException.class, () -> accounts.create("ayla", "long-password-2", List.of(), true));
    }
    @Test
    void accountNamesAreCaseInsensitiveWhenCreating() {
        IllegalArgumentException exception = assertThrows(
            IllegalArgumentException.class,
            () -> accounts.create("AYLA", "long-password-2", List.of(), true)
        );

        assertEquals("there is already someone called AYLA", exception.getMessage());

        // Original account remains unchanged
        assertNotNull(accounts.signIn("ayla", "long-password-1"));

        // Sign-in remains case-sensitive
        assertNull(accounts.signIn("AYLA", "long-password-1"));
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

    @Test
    void changingYourOwnPasswordNeedsTheCurrentOneAndEndsYourOtherSessions() {
        String here = accounts.signIn("ayla", "long-password-1");
        String elsewhere = accounts.signIn("ayla", "long-password-1");
        String someoneElse;
        accounts.create("boris", "boris-password-1", List.of(), true);
        someoneElse = accounts.signIn("boris", "boris-password-1");

        assertFalse(accounts.changeOwnPassword("ayla", "not-the-password", "new-password-22", here, "10.0.0.1"));
        assertNotNull(accounts.bySession(elsewhere), "a wrong current password changes nothing");

        assertTrue(accounts.changeOwnPassword("ayla", "long-password-1", "new-password-22", here, "10.0.0.1"));
        assertNotNull(accounts.bySession(here), "the session that made the change stays");
        assertNull(accounts.bySession(elsewhere), "the other session of that person ends");
        assertNotNull(accounts.bySession(someoneElse), "other people are not signed out");
        assertNull(accounts.signIn("ayla", "long-password-1"));
        assertNotNull(accounts.signIn("ayla", "new-password-22"));
        assertNotNull(open().signIn("ayla", "new-password-22"), "the new password is stored");
    }

    @Test
    void theNewPasswordHasToBeLongEnoughAndDifferent() {
        String token = accounts.signIn("ayla", "long-password-1");
        assertThrows(IllegalArgumentException.class, () -> accounts.changeOwnPassword("ayla", "long-password-1", "short", token, "10.0.0.1"));
        assertThrows(IllegalArgumentException.class, () -> accounts.changeOwnPassword("ayla", "long-password-1", "long-password-1", token, "10.0.0.1"));
        assertNotNull(accounts.signIn("ayla", "long-password-1"));
    }

    @Test
    void guessingTheCurrentPasswordIsLockedLikeSigningIn() {
        String token = accounts.signIn("ayla", "long-password-1");
        for (int attempt = 0; attempt < 5; attempt++) {
            assertFalse(accounts.changeOwnPassword("ayla", "guess-" + attempt + "-xx", "new-password-22", token, "10.0.0.9"));
        }
        assertThrows(IllegalArgumentException.class, () -> accounts.changeOwnPassword("ayla", "long-password-1", "new-password-22", token, "10.0.0.9"));
    }

    @Test
    void anAdministratorSettingAPasswordEndsEverySessionOfThatPerson() {
        String one = accounts.signIn("ayla", "long-password-1");
        String two = accounts.signIn("ayla", "long-password-1");
        assertTrue(accounts.setPasswordFor("ayla", "reset-password-33"));
        assertNull(accounts.bySession(one));
        assertNull(accounts.bySession(two));
        assertNull(accounts.signIn("ayla", "long-password-1"));
        assertNotNull(accounts.signIn("ayla", "reset-password-33"));
        assertFalse(accounts.setPasswordFor("nobody", "reset-password-33"));
        assertThrows(IllegalArgumentException.class, () -> accounts.setPasswordFor("ayla", "short"));
    }
}
