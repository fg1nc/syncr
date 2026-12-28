package io.fginc.syncr.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Everything the second device needs to prepare a direct peer enrollment, in one string: the
 * repository it is joining, the first device's identity, and where to reach it.
 *
 * <p>None of this is secret. It is the descriptor {@code peer init} already prints for someone to
 * read aloud, which is why losing one costs nothing on its own: without the passphrase a holder
 * cannot read the repository, and without an approval on the first device they cannot open a
 * session at all. The passphrase deliberately travels by another route.
 *
 * <p>The address is a route rather than an identity. A device that moves needs a new address and
 * the same approval; a device presenting the right address and the wrong fingerprint is refused.
 */
public record PeerInvite(
        String repoId, int objectSize, int epoch, String bootstrapHash, String deviceId, String actor, String address) {

    /** Distinct from the backend {@code syncr1:} prefix so the wrong invite is refused by name. */
    public static final String PREFIX = "syncrp1:";

    private static final String HEX32 = "[0-9a-f]{32}";
    private static final String HEX64 = "[0-9a-f]{64}";

    public PeerInvite {
        if (repoId == null || !repoId.matches(HEX32)) throw new IllegalArgumentException("repository id must be hex32");
        if (bootstrapHash == null || !bootstrapHash.matches(HEX64)) {
            throw new IllegalArgumentException("bootstrap hash must be hex64");
        }
        if (deviceId == null || !deviceId.matches(HEX64)) throw new IllegalArgumentException("device id must be hex64");
        if (actor == null || !actor.matches(HEX32)) throw new IllegalArgumentException("actor must be hex32");
        if (objectSize <= 0) throw new IllegalArgumentException("object size must be positive");
        if (epoch <= 0) throw new IllegalArgumentException("epoch must be positive");
        if (address == null || address.isBlank()) throw new IllegalArgumentException("address is required");
    }

    public String encode() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("r", repoId);
        fields.put("b", Integer.toString(objectSize));
        fields.put("e", Integer.toString(epoch));
        fields.put("h", bootstrapHash);
        fields.put("d", deviceId);
        fields.put("a", actor);
        fields.put("at", address);
        return InviteCodec.encode(PREFIX, fields);
    }

    public static PeerInvite decode(String text) {
        Map<String, String> fields = InviteCodec.decode(PREFIX, text);
        try {
            return new PeerInvite(
                    InviteCodec.required(fields, "r", HEX32),
                    Integer.parseInt(InviteCodec.required(fields, "b", "[0-9]{1,9}")),
                    Integer.parseInt(InviteCodec.required(fields, "e", "[0-9]{1,9}")),
                    InviteCodec.required(fields, "h", HEX64),
                    InviteCodec.required(fields, "d", HEX64),
                    InviteCodec.required(fields, "a", HEX32),
                    InviteCodec.required(fields, "at", ".+"));
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("invite is damaged; copy the whole value", malformed);
        }
    }

    /** Never prints the address or identities in full; a status line is not a place to leak a route. */
    @Override
    public String toString() {
        return "PeerInvite[" + repoId + " device " + deviceId.substring(0, 8) + "… at " + address + "]";
    }
}
