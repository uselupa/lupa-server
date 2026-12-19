package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/** Parsing of {@code name:token[:apps[:read]]}: an empty apps part or item is refused, not an application called "". */
class UsersTest {
    private static final String TOKEN = "token0123456789ab";

    private static HttpApi.User onlyUser(String entry) {
        Users users = new Users();
        users.add(entry);
        return users.byToken().get(TOKEN);
    }

    @Test
    void anEmptyAppsPartIsRefused() {
        // Writing name:token::read to skip to the role must not create an application called "".
        assertNull(onlyUser("empty:" + TOKEN + "::read"));
        assertNull(onlyUser("empty:" + TOKEN + ":"));
        assertNull(onlyUser("empty:" + TOKEN + "::"));
    }

    @Test
    void anEmptyItemInTheAppsListIsRefused() {
        assertNull(onlyUser("someone:" + TOKEN + ":a++b"));
        assertNull(onlyUser("someone:" + TOKEN + ":a++b:read"));
        assertNull(onlyUser("someone:" + TOKEN + ":+a"));
        assertNull(onlyUser("someone:" + TOKEN + ":a+"));
        assertNull(onlyUser("someone:" + TOKEN + ":+"));
    }

    @Test
    void starMeansEveryApplicationAndReadMeansReadOnly() {
        HttpApi.User user = onlyUser("auditor:" + TOKEN + ":*:read");
        assertNotNull(user);
        assertEquals("auditor", user.name);
        assertNull(user.apps);
        assertTrue(user.seesEverything());
        assertTrue(user.sees("anything"));
        assertFalse(user.write);
    }

    @Test
    void theUsualFormsStillWork() {
        HttpApi.User all = onlyUser("aysel:" + TOKEN);
        assertNotNull(all);
        assertNull(all.apps);
        assertTrue(all.write);

        HttpApi.User limited = onlyUser("murad:" + TOKEN + ":orders+billing");
        assertNotNull(limited);
        assertEquals(Set.of("orders", "billing"), limited.apps);
        assertTrue(limited.write);
        assertTrue(limited.sees("orders"));
        assertFalse(limited.sees("other"));

        HttpApi.User limitedRead = onlyUser("reader:" + TOKEN + ":orders:read");
        assertNotNull(limitedRead);
        assertEquals(Set.of("orders"), limitedRead.apps);
        assertFalse(limitedRead.write);
    }
}
