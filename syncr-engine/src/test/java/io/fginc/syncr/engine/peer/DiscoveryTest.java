package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.DatagramSocket;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Two daemons on one host, talking over the loopback address exactly as two machines talk over a
 * tailnet: the probe is unicast to an enumerated address, and the answer comes back to whoever
 * asked. The multicast half of the same code runs here too and is allowed to find nothing, because
 * a build machine with multicast disabled must not turn into a failing test.
 */
class DiscoveryTest {
    private static final String ANSWERING = "ab".repeat(32);
    private static final String ASKING = "cd".repeat(32);

    private static char[] passphrase() {
        return "a repository passphrase".toCharArray();
    }

    /**
     * The two sides deliberately use different multicast groups, so the only probe that arrives is
     * the unicast one. A build machine where multicast works would otherwise have the responder
     * answer twice, once from loopback and once from the host's own LAN address, and the test
     * would be asserting which datagram won a race.
     */
    private static Discovery.Settings answering(int port) {
        return new Discovery.Settings(port, "239.255.42.44", "ff02::42:44", "mini", false, List.of());
    }

    private static Discovery.Settings asking(int port) {
        return new Discovery.Settings(port, "239.255.42.43", "ff02::42:43", "book", false, List.of("127.0.0.1"));
    }

    private static int freePort() throws IOException {
        try (DatagramSocket probe = new DatagramSocket(0)) {
            return probe.getLocalPort();
        }
    }

    @Test
    void aDeviceThatIsOfferingNothingSaysOnlyThatItIsHere() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            responder.start();
            List<Discovery.Found> found = browser.browse(Duration.ofSeconds(2));
            assertEquals(1, found.size(), found.toString());
            assertEquals(ANSWERING, found.getFirst().deviceId());
            assertEquals("mini", found.getFirst().label());
            assertEquals(4242, found.getFirst().endpoint().getPort());
            assertTrue(found.getFirst().offers().isEmpty());
        }
    }

    /**
     * The address in an invite is chosen per asker, from the route to it. That is what lets a
     * listener stay bound to a wildcard: a device on the tailnet is told the tailnet address and a
     * device on the LAN the LAN one, without anybody deciding in advance which network this is.
     */
    @Test
    void anOfferCarriesAnInviteBuiltForTheAddressThatReachesTheAsker() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            responder.start();
            responder.offer(
                    "/Users/me/notes",
                    "Notes",
                    Duration.ofMinutes(5),
                    passphrase(),
                    local -> "syncrp1:at=" + local.getHostAddress());
            List<Discovery.Found> found = browser.browse(Duration.ofSeconds(2));
            assertEquals(1, found.size(), found.toString());
            assertEquals(1, found.getFirst().offers().size());
            Discovery.Found device = found.getFirst();
            // The label is readable by anyone who asks; the invite is not.
            assertEquals("Notes", device.offers().getFirst().label());
            assertEquals(
                    "syncrp1:at=127.0.0.1",
                    Discovery.open(device, device.offers().getFirst(), passphrase())
                            .orElseThrow());
            assertTrue(
                    Discovery.open(device, device.offers().getFirst(), "not it".toCharArray())
                            .isEmpty(),
                    "a stranger's passphrase opens nothing");
        }
    }

    @Test
    void anOfferThatHasExpiredOrBeenRevokedIsNotAnnounced() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            responder.start();
            responder.offer("/Users/me/expired", "Expired", Duration.ofMillis(1), passphrase(), l -> "syncrp1:gone");
            responder.offer(
                    "/Users/me/revoked", "Revoked", Duration.ofMinutes(5), passphrase(), l -> "syncrp1:revoked");
            assertTrue(responder.revoke("/Users/me/revoked"));
            assertFalse(responder.revoke("/Users/me/revoked"));
            Thread.sleep(5);
            List<Discovery.Found> found = browser.browse(Duration.ofSeconds(2));
            assertEquals(1, found.size(), found.toString());
            assertTrue(found.getFirst().offers().isEmpty(), "announced an offer that had ended");
        }
    }

    /**
     * A 59-byte probe must not buy a kilobyte of answer for a spoofed source as often as it asks.
     * The limit is per source address, which is why the second browse here sees nothing even
     * though it asks from a new socket.
     */
    @Test
    void oneSourceIsAnsweredOnceASecond() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            responder.start();
            assertEquals(1, browser.browse(Duration.ofMillis(300)).size());
            assertEquals(List.of(), browser.browse(Duration.ofMillis(300)));
        }
    }

    @Test
    void aDeviceNeverAnswersItselfAndNeverFindsItself() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery itself = new Discovery(asking(port), ANSWERING, 4243)) {
            responder.start();
            assertEquals(List.of(), itself.browse(Duration.ofSeconds(1)));
        }
    }

    /**
     * A machine on both a LAN and a tailnet answers both probes from two addresses. It is one
     * machine, and which of its answers arrives first is weather; the entry names every route it
     * answered on and takes its address from the best one.
     */
    @Test
    void aDeviceReachableTwoWaysIsOneEntryOnTheBetterRoute() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(
                        new Discovery.Settings(
                                port, "239.255.42.43", "ff02::42:43", "book", false, List.of("127.0.0.1", "localhost")),
                        ASKING,
                        4243)) {
            responder.start();
            List<Discovery.Found> found = browser.browse(Duration.ofSeconds(2));
            assertEquals(1, found.size(), "two probes to the same device are still one device: " + found);
            assertEquals("local", found.getFirst().route());
        }
    }

    /**
     * Opening an offer costs a 64 MiB key derivation, and what answers a probe is whatever is on
     * the network. A device that announces its maximum of offers must not be able to choose how
     * much work our browse does.
     */
    @Test
    void aBrowseOpensOnlyAsManyOffersAsItIsWillingToPayFor() throws Exception {
        int port = freePort();
        try (Discovery responder = new Discovery(answering(port), ANSWERING, 4242);
                Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            responder.start();
            for (int i = 0; i < 6; i++) {
                responder.offer("/root/" + i, "folder " + i, Duration.ofMinutes(5), passphrase(), l -> "syncrp1:x");
            }
            List<Discovery.Found> found = browser.browse(Duration.ofSeconds(2));
            assertEquals(6, found.getFirst().offers().size(), "every armed offer was announced");
            List<String> lines = Discovery.lines(found, passphrase(), 2);
            assertEquals(2, lines.stream().filter(l -> l.contains("invite=")).count(), lines.toString());
            assertTrue(
                    lines.stream().anyMatch(l -> l.contains("not opened")),
                    "the offers past the budget are listed, not opened");
        }
    }

    @Test
    void browsingDoesNotRequireAnsweringAndFindsNobodyWhenNobodyIsThere() throws Exception {
        int port = freePort();
        try (Discovery browser = new Discovery(asking(port), ASKING, 4243)) {
            assertFalse(browser.running());
            assertEquals(List.of(), browser.browse(Duration.ofSeconds(1)));
        }
    }
}
