package io.fginc.syncr.engine.peer;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The two datagrams discovery speaks. A probe asks who is here; an announcement answers, and while
 * its sender has armed an offer it carries the invite a second device would otherwise have to be
 * given by hand.
 *
 * <p>Neither datagram is authenticated, and neither needs to be. What an announcement carries is a
 * route: the address either presents the fingerprint the joining device pins a moment later, or the
 * session is refused. Signing these would add a key distribution problem to prove something the
 * pinned session proves anyway.
 *
 * <p>Everything here is bounded before it is read. A datagram arrives from anyone on the network,
 * so the decoder allocates nothing it has not already checked a length for, and a message that does
 * not fit the layout is dropped rather than answered.
 */
final class DiscoveryWire {
    /** Distinct from every other syncr protocol name, so a stray datagram is never half-read. */
    static final byte[] MAGIC = "syncrdisc1".getBytes(StandardCharsets.US_ASCII);

    static final int VERSION_PROBE = 1;
    static final int VERSION_ANNOUNCE = 2;

    /** One datagram stays inside an ordinary path MTU; discovery never fragments. */
    static final int MAX_DATAGRAM = 1200;

    static final int DEVICE_BYTES = 32;
    static final int NONCE_BYTES = 16;
    static final int MAX_LABEL = 64;
    static final int MAX_INVITE = 512;

    /** The invite plus its nonce and tag; bounded before anything is allocated for it. */
    static final int MAX_SEALED = MAX_INVITE + 28;

    static final int MAX_OFFERS = 8;

    private DiscoveryWire() {}

    /** What a browsing device sends: its own identity, and a nonce it will require back. */
    record Probe(String deviceId, byte[] nonce) {
        Probe {
            PeerWire.hex(deviceId, DEVICE_BYTES);
            if (nonce.length != NONCE_BYTES) throw new IllegalArgumentException("a probe nonce is 16 bytes");
        }
    }

    /**
     * An offer as it travels: a label someone chose, in the clear so that a browse can be read,
     * and the invite sealed under the repository's passphrase with the salt beside it.
     */
    record Offer(String label, byte[] salt, byte[] sealed) {
        Offer {
            label = label == null ? "" : label;
            if (label.getBytes(StandardCharsets.UTF_8).length > MAX_LABEL) {
                throw new IllegalArgumentException("an offer label is at most " + MAX_LABEL + " bytes");
            }
            if (salt.length != OfferSeal.SALT_BYTES) throw new IllegalArgumentException("an offer salt is 16 bytes");
            if (sealed.length == 0 || sealed.length > MAX_SEALED) {
                throw new IllegalArgumentException("a sealed offer is 1 to " + MAX_SEALED + " bytes");
            }
        }
    }

    /**
     * What a responder says about itself. The nonce is echoed from the probe that asked, so a reply
     * cannot be replayed out of an earlier exchange into a later browse; an announcement nobody
     * asked for carries zeroes.
     */
    record Announcement(String deviceId, byte[] nonce, int port, int pairing, String label, List<Offer> offers) {
        Announcement {
            PeerWire.hex(deviceId, DEVICE_BYTES);
            if (nonce.length != NONCE_BYTES) throw new IllegalArgumentException("an announcement nonce is 16 bytes");
            if (port < 0 || port > 0xFFFF) throw new IllegalArgumentException("a port is 0 to 65535");
            if (pairing < 0 || pairing > 0xFFFF) throw new IllegalArgumentException("a port is 0 to 65535");
            label = label == null ? "" : label;
            if (label.getBytes(StandardCharsets.UTF_8).length > MAX_LABEL) {
                throw new IllegalArgumentException("a device label is at most " + MAX_LABEL + " bytes");
            }
            if (offers.size() > MAX_OFFERS) throw new IllegalArgumentException("at most " + MAX_OFFERS + " offers");
            offers = List.copyOf(offers);
        }
    }

    static byte[] encode(Probe probe) {
        ByteBuffer out = ByteBuffer.allocate(MAGIC.length + 1 + DEVICE_BYTES + NONCE_BYTES);
        out.put(MAGIC).put((byte) VERSION_PROBE);
        out.put(HexFormat.of().parseHex(probe.deviceId()));
        out.put(probe.nonce());
        return out.array();
    }

    /**
     * Encodes as much as fits. An announcement that cannot carry every armed offer carries the ones
     * it can rather than fragmenting or failing: the alternative is a browse that shows nothing
     * because one label was too long.
     */
    static byte[] encode(Announcement announcement) {
        ByteBuffer out = ByteBuffer.allocate(MAX_DATAGRAM);
        out.put(MAGIC).put((byte) VERSION_ANNOUNCE);
        out.put(HexFormat.of().parseHex(announcement.deviceId()));
        out.put(announcement.nonce());
        out.putShort((short) announcement.port());
        out.putShort((short) announcement.pairing());
        putText(out, announcement.label(), MAX_LABEL);
        int countAt = out.position();
        out.put((byte) 0);
        int written = 0;
        for (Offer offer : announcement.offers()) {
            byte[] label = offer.label().getBytes(StandardCharsets.UTF_8);
            int size = 1 + label.length + OfferSeal.SALT_BYTES + 2 + offer.sealed().length;
            if (written == MAX_OFFERS || out.remaining() < size) break;
            out.put((byte) label.length).put(label);
            out.put(offer.salt());
            out.putShort((short) offer.sealed().length).put(offer.sealed());
            written++;
        }
        out.put(countAt, (byte) written);
        return java.util.Arrays.copyOf(out.array(), out.position());
    }

    /** A probe, if that is what these bytes are. Anything else is not an error worth reporting. */
    static Optional<Probe> probe(byte[] datagram, int length) {
        ByteBuffer in = reader(datagram, length, VERSION_PROBE);
        if (in == null) return Optional.empty();
        try {
            String device = HexFormat.of().formatHex(take(in, DEVICE_BYTES));
            byte[] nonce = take(in, NONCE_BYTES);
            if (in.hasRemaining()) return Optional.empty();
            return Optional.of(new Probe(device, nonce));
        } catch (BufferUnderflowException | IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** An announcement, if that is what these bytes are. */
    static Optional<Announcement> announcement(byte[] datagram, int length) {
        ByteBuffer in = reader(datagram, length, VERSION_ANNOUNCE);
        if (in == null) return Optional.empty();
        try {
            String device = HexFormat.of().formatHex(take(in, DEVICE_BYTES));
            byte[] nonce = take(in, NONCE_BYTES);
            int port = Short.toUnsignedInt(in.getShort());
            int pairing = Short.toUnsignedInt(in.getShort());
            String label = text(in, MAX_LABEL);
            int count = Byte.toUnsignedInt(in.get());
            if (count > MAX_OFFERS) return Optional.empty();
            List<Offer> offers = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String offerLabel = text(in, MAX_LABEL);
                byte[] salt = take(in, OfferSeal.SALT_BYTES);
                int size = Short.toUnsignedInt(in.getShort());
                if (size == 0 || size > MAX_SEALED) return Optional.empty();
                offers.add(new Offer(offerLabel, salt, take(in, size)));
            }
            if (in.hasRemaining()) return Optional.empty();
            return Optional.of(new Announcement(device, nonce, port, pairing, label, offers));
        } catch (BufferUnderflowException | IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static ByteBuffer reader(byte[] datagram, int length, int version) {
        if (length < MAGIC.length + 1 || length > MAX_DATAGRAM) return null;
        for (int i = 0; i < MAGIC.length; i++) {
            if (datagram[i] != MAGIC[i]) return null;
        }
        if (datagram[MAGIC.length] != (byte) version) return null;
        return ByteBuffer.wrap(datagram, MAGIC.length + 1, length - MAGIC.length - 1);
    }

    private static void putText(ByteBuffer out, String value, int max) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > max) throw new IllegalArgumentException("text is longer than " + max + " bytes");
        out.put((byte) bytes.length).put(bytes);
    }

    private static String text(ByteBuffer in, int max) {
        int length = Byte.toUnsignedInt(in.get());
        if (length > max) throw new IllegalArgumentException("text is longer than " + max + " bytes");
        return new String(take(in, length), StandardCharsets.UTF_8);
    }

    private static byte[] take(ByteBuffer in, int count) {
        byte[] bytes = new byte[count];
        in.get(bytes);
        return bytes;
    }
}
