package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A discovery datagram arrives from anyone on the network, so the decoder's job is to answer
 * "is this one of ours, entirely" and to allocate nothing before it knows. Every malformed shape
 * here must read as absent rather than as an exception or a partial message.
 */
class DiscoveryWireTest {
    private static final String DEVICE = "ab".repeat(32);
    private static final String OTHER = "cd".repeat(32);
    private static final byte[] NONCE = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SALT = "fedcba9876543210".getBytes(StandardCharsets.US_ASCII);

    /** Stands in for a sealed invite: the codec never looks inside one. */
    private static DiscoveryWire.Offer offer(String label, int sealedBytes) {
        byte[] sealed = new byte[sealedBytes];
        Arrays.fill(sealed, (byte) 7);
        return new DiscoveryWire.Offer(label, SALT, sealed);
    }

    @Test
    void aProbeSurvivesItsOwnEncoding() {
        byte[] bytes = DiscoveryWire.encode(new DiscoveryWire.Probe(DEVICE, NONCE));
        DiscoveryWire.Probe decoded = DiscoveryWire.probe(bytes, bytes.length).orElseThrow();
        assertEquals(DEVICE, decoded.deviceId());
        assertTrue(Arrays.equals(NONCE, decoded.nonce()));
    }

    @Test
    void anAnnouncementCarriesItsOffersAndTheNonceItWasAskedWith() {
        var announcement =
                new DiscoveryWire.Announcement(OTHER, NONCE, 4242, 5555, "mini", List.of(offer("Notes", 64)));
        byte[] bytes = DiscoveryWire.encode(announcement);
        var decoded = DiscoveryWire.announcement(bytes, bytes.length).orElseThrow();
        assertEquals(OTHER, decoded.deviceId());
        assertEquals(4242, decoded.port());
        assertEquals(5555, decoded.pairing());
        assertEquals("mini", decoded.label());
        assertEquals(1, decoded.offers().size());
        assertEquals("Notes", decoded.offers().getFirst().label());
        assertEquals(64, decoded.offers().getFirst().sealed().length);
        assertTrue(Arrays.equals(SALT, decoded.offers().getFirst().salt()));
        assertTrue(Arrays.equals(NONCE, decoded.nonce()));
    }

    @Test
    void aProbeIsNotAnAnnouncementAndNeitherIsNoise() {
        byte[] probe = DiscoveryWire.encode(new DiscoveryWire.Probe(DEVICE, NONCE));
        assertTrue(DiscoveryWire.announcement(probe, probe.length).isEmpty());
        byte[] noise = "not a syncr datagram at all".getBytes(StandardCharsets.US_ASCII);
        assertTrue(DiscoveryWire.probe(noise, noise.length).isEmpty());
        assertTrue(DiscoveryWire.announcement(noise, noise.length).isEmpty());
        assertTrue(DiscoveryWire.probe(new byte[0], 0).isEmpty());
    }

    @Test
    void aTruncatedOrPaddedDatagramIsNotHalfRead() {
        byte[] probe = DiscoveryWire.encode(new DiscoveryWire.Probe(DEVICE, NONCE));
        for (int length = 0; length < probe.length; length++) {
            assertTrue(DiscoveryWire.probe(probe, length).isEmpty(), "accepted " + length + " bytes");
        }
        byte[] padded = Arrays.copyOf(probe, probe.length + 1);
        assertTrue(DiscoveryWire.probe(padded, padded.length).isEmpty());
    }

    @Test
    void anOversizedDatagramIsRefusedBeforeItIsRead() {
        byte[] huge = new byte[DiscoveryWire.MAX_DATAGRAM + 1];
        System.arraycopy(DiscoveryWire.MAGIC, 0, huge, 0, DiscoveryWire.MAGIC.length);
        huge[DiscoveryWire.MAGIC.length] = DiscoveryWire.VERSION_ANNOUNCE;
        assertTrue(DiscoveryWire.announcement(huge, huge.length).isEmpty());
    }

    @Test
    void aLabelOrInviteBeyondItsBoundIsRefusedWhenItIsBuilt() {
        assertThrows(IllegalArgumentException.class, () -> offer("x".repeat(DiscoveryWire.MAX_LABEL + 1), 64));
        assertThrows(IllegalArgumentException.class, () -> offer("ok", DiscoveryWire.MAX_SEALED + 1));
        assertThrows(IllegalArgumentException.class, () -> offer("ok", 0));
        assertThrows(IllegalArgumentException.class, () -> new DiscoveryWire.Offer("ok", new byte[15], new byte[64]));
        assertThrows(IllegalArgumentException.class, () -> new DiscoveryWire.Probe(DEVICE, new byte[15]));
        assertThrows(IllegalArgumentException.class, () -> new DiscoveryWire.Probe("nothex", NONCE));
    }

    /**
     * More offers than fit must cost the offers that do not fit, never the answer: a browse that
     * showed nothing because one label was long would be the worse failure.
     */
    @Test
    void anAnnouncementThatCannotCarryEveryOfferCarriesTheOnesItCan() {
        List<DiscoveryWire.Offer> many = new ArrayList<>();
        for (int i = 0; i < DiscoveryWire.MAX_OFFERS; i++) {
            many.add(offer("folder " + i, DiscoveryWire.MAX_SEALED));
        }
        byte[] bytes = DiscoveryWire.encode(new DiscoveryWire.Announcement(DEVICE, NONCE, 4242, 0, "mini", many));
        assertTrue(bytes.length <= DiscoveryWire.MAX_DATAGRAM);
        var decoded = DiscoveryWire.announcement(bytes, bytes.length).orElseThrow();
        assertTrue(decoded.offers().size() < many.size());
        assertTrue(decoded.offers().size() >= 1);
        assertEquals("folder 0", decoded.offers().getFirst().label());
    }

    @Test
    void anOfferCountThatLiesIsDropped() {
        var announcement = new DiscoveryWire.Announcement(DEVICE, NONCE, 4242, 0, "mini", List.of(offer("Notes", 64)));
        byte[] bytes = DiscoveryWire.encode(announcement);
        byte[] lying = Arrays.copyOf(bytes, bytes.length);
        int countAt = DiscoveryWire.MAGIC.length + 1 + 32 + 16 + 2 + 2 + 1 + "mini".length();
        lying[countAt] = 4;
        assertTrue(DiscoveryWire.announcement(lying, lying.length).isEmpty());
    }
}
