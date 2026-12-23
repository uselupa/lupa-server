package dev.lupa.server.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClientAddressTest {
    private static final String PROXY = "10.1.2.3";

    private static String of(ClientAddress clients, String connection, String... forwarded) throws Exception {
        return clients.of(InetAddress.getByName(connection), forwarded.length == 0 ? null : List.of(forwarded));
    }

    @Test
    void withoutTheSettingTheHeaderIsIgnored() throws Exception {
        assertEquals("203.0.113.9", of(ClientAddress.DIRECT, "203.0.113.9", "198.51.100.1"));
        assertEquals(PROXY, of(ClientAddress.trusting(" , "), PROXY, "198.51.100.1"));
    }

    @Test
    void aHeaderFromSomeoneWhoIsNotATrustedProxyChangesNothing() throws Exception {
        assertEquals("203.0.113.9", of(ClientAddress.trusting(PROXY), "203.0.113.9", "198.51.100.1"));
    }

    @Test
    void theLastAddressATrustedProxyAddedCounts() throws Exception {
        ClientAddress clients = ClientAddress.trusting("10.1.0.0/16");
        assertEquals("198.51.100.1", of(clients, PROXY, "198.51.100.1"));
        assertEquals("198.51.100.1", of(clients, PROXY, "1.1.1.1, 198.51.100.1"), "what the client wrote itself stands further left");
        assertEquals("198.51.100.1", of(clients, PROXY, "1.1.1.1", "198.51.100.1, 10.1.9.9"), "two proxies, two headers");
        assertEquals("198.51.100.1", of(clients, PROXY, "198.51.100.1:52011"));
        assertEquals("10.2.0.1", of(clients, PROXY, "10.2.0.1"), "outside the range");
    }

    @Test
    void anythingThatIsNotAnAddressFallsBackToTheConnection() throws Exception {
        ClientAddress clients = ClientAddress.trusting(PROXY);
        for (String odd : new String[] {"", "unknown", "example.com", "999.1.1.1", "1.1.1.1, evil", "[::1"}) {
            assertEquals(PROXY, of(clients, PROXY, odd), odd);
        }
        assertEquals(PROXY, of(clients, PROXY, PROXY), "only proxies in the header");
    }

    @Test
    void addressesOfVersionSixWorkToo() throws Exception {
        ClientAddress clients = ClientAddress.trusting("::1, fd00::/8");
        assertEquals("2001:db8:0:0:0:0:0:7", of(clients, "::1", "[2001:db8::7]:443, fd00::5"));
        assertEquals("198.51.100.1", of(clients, "::1", "198.51.100.1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy.internal", "10.0.0", "10.0.0.0/33", "10.0.0.0/x", "10.0.0.0/", "300.1.1.1"})
    void aSettingThatIsNotAnAddressIsRefused(String wrong) {
        assertThrows(IllegalArgumentException.class, () -> ClientAddress.trusting(wrong));
    }
}
