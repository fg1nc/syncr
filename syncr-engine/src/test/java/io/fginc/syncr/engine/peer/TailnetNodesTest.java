package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The tailnet half is enumerate-and-ask, so everything here is about reading a local tool's answer
 * without ever depending on a live tailnet: the fixture is the schema, not somebody's network.
 */
class TailnetNodesTest {
    private static final String STATUS = """
            {
              "Version": "1.80.0",
              "BackendState": "Running",
              "TailscaleIPs": ["100.100.1.1", "fd7a:115c:a1e0::1"],
              "Self": {"HostName": "mini", "TailscaleIPs": ["100.100.1.1"], "Online": true},
              "MagicDNSSuffix": "example-tailnet.ts.net",
              "Peer": {
                "nodekey:aaaa": {
                  "HostName": "macbook",
                  "DNSName": "macbook.example-tailnet.ts.net.",
                  "TailscaleIPs": ["100.100.1.2", "fd7a:115c:a1e0::2"],
                  "Online": true,
                  "RxBytes": 0,
                  "Active": false
                },
                "nodekey:bbbb": {
                  "HostName": "asleep",
                  "TailscaleIPs": ["100.100.1.3"],
                  "Online": false,
                  "LastSeen": "2026-09-18T21:12:03Z"
                }
              }
            }
            """;

    @Test
    void readsThePeerAddressesOfTheNodesThatCanAnswer() {
        List<InetAddress> addresses = TailnetNodes.addressesFrom(STATUS);
        List<String> text = addresses.stream().map(InetAddress::getHostAddress).toList();
        assertEquals(2, text.size(), text.toString());
        assertTrue(text.contains("100.100.1.2"));
        assertFalse(text.contains("100.100.1.3"), "an offline node cannot answer a probe");
    }

    @Test
    void asksEverybodyWhenNobodyClaimsToBeOnline() {
        String withoutOnline = STATUS.replace("\"Online\": true,", "").replace("\"Online\": false,", "");
        List<String> text = TailnetNodes.addressesFrom(withoutOnline).stream()
                .map(InetAddress::getHostAddress)
                .toList();
        assertTrue(text.contains("100.100.1.2"));
        assertTrue(text.contains("100.100.1.3"));
    }

    @Test
    void anAnswerThisDoesNotUnderstandIsAnEmptyTailnetRatherThanAFailure() {
        assertEquals(List.of(), TailnetNodes.addressesFrom("not json at all"));
        assertEquals(List.of(), TailnetNodes.addressesFrom("{}"));
        assertEquals(List.of(), TailnetNodes.addressesFrom("{\"Peer\": \"unexpected\"}"));
        assertEquals(List.of(), TailnetNodes.addressesFrom("{\"Peer\": {\"nodekey:a\": {\"TailscaleIPs\": 7}}}"));
    }

    @Test
    void recognisesTheRangesTailscaleAssignsAndNoOthers() throws Exception {
        assertTrue(TailnetNodes.isTailnetAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(TailnetNodes.isTailnetAddress(InetAddress.getByName("100.127.255.254")));
        assertTrue(TailnetNodes.isTailnetAddress(InetAddress.getByName("fd7a:115c:a1e0::2")));
        assertFalse(TailnetNodes.isTailnetAddress(InetAddress.getByName("100.63.0.1")));
        assertFalse(TailnetNodes.isTailnetAddress(InetAddress.getByName("100.128.0.1")));
        assertFalse(TailnetNodes.isTailnetAddress(InetAddress.getByName("192.168.1.10")));
        assertFalse(TailnetNodes.isTailnetAddress(InetAddress.getByName("fd00::1")));
    }
}
