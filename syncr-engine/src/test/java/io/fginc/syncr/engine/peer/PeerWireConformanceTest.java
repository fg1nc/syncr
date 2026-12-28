package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.engine.PeerEpochAccess;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Fixed wire-major-1 fixtures and hostile-input checks independent of the network dispatcher. */
class PeerWireConformanceTest {
    private static final String HASH = "5".repeat(64);
    private static final String ACTOR = "a".repeat(26);
    private static final String REPO = "000102030405060708090a0b0c0d0e0f";
    private static final int B = 262_144;

    @Test
    void frameFixtureUsesPayloadLengthAndBigEndianRequestId() throws IOException {
        byte[] payload = utf8("{\"op\":\"PING\"}");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PeerWire.write(new DataOutputStream(bytes), new PeerWire.Frame(1, 0x0102030405060708L, payload), 1024);
        assertEquals(
                "0000000d0101020304050607087b226f70223a2250494e47227d",
                HexFormat.of().formatHex(bytes.toByteArray()));
        PeerWire.Frame decoded = PeerWire.read(input(bytes.toByteArray()), 1024);
        assertEquals(1, decoded.kind());
        assertEquals(0x0102030405060708L, decoded.requestId());
        assertArrayEquals(payload, decoded.payload());
        byte[] returned = decoded.payload();
        returned[0] = 0;
        assertArrayEquals(payload, decoded.payload());
    }

    @Test
    void frameRejectsInvalidHeadersBeforeReadingPayloadAndRefusesTruncation() throws IOException {
        // These have no body: rejecting the header must yield PeerException, not EOFException.
        for (int size : new int[] {0, 1025, -1, Integer.MIN_VALUE}) {
            invalid(() -> PeerWire.read(input(frame(size, 1, 1, new byte[0])), 1024));
        }
        for (int kind : new int[] {0, 3, 255}) {
            invalid(() -> PeerWire.read(input(frame(1, kind, 1, new byte[0])), 1024));
        }
        invalid(() -> PeerWire.read(input(frame(1, 1, -1, new byte[0])), 1024));
        assertThrows(EOFException.class, () -> PeerWire.read(input(frame(2, 2, 1, new byte[] {1})), 1024));
        assertThrows(EOFException.class, () -> PeerWire.read(input(new byte[12]), 1024));

        byte[] maximum = new byte[PeerWire.MAX_FRAME];
        Arrays.fill(maximum, (byte) 42);
        assertArrayEquals(
                maximum,
                PeerWire.read(input(frame(maximum.length, 2, 1, maximum)), PeerWire.MAX_FRAME)
                        .payload());
        ByteArrayOutputStream untouched = new ByteArrayOutputStream();
        invalid(() -> PeerWire.write(new DataOutputStream(untouched), new PeerWire.Frame(2, 1, new byte[1025]), 1024));
        invalid(() -> PeerWire.write(new DataOutputStream(untouched), new PeerWire.Frame(2, 1, new byte[0]), 1024));
        assertEquals(0, untouched.size());
    }

    @Test
    void jsonRejectsDuplicateFieldsUnknownOperationsInvalidUtf8AndDeepInput() {
        for (String json : List.of(
                "{\"op\":\"PING\",\"op\":\"PING\"}",
                "{\"op\":\"PING\",\"adminToken\":\"private\"}",
                "{\"op\":\"EXEC\"}",
                "{\"op\":\"PING\",}",
                "{\"op\":\"PING\"}{}",
                "[\"PING\"]")) {
            invalid(() -> PeerWire.decode(utf8(json)));
        }
        invalid(() -> PeerWire.decode(new byte[] {(byte) 0xc3, 0x28}));
        invalid(() -> PeerWire.decode(new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80}));
        invalid(() -> PeerWire.decode(new byte[PeerWire.MAX_FRAME + 1]));
        // Still below the frame limit, but far beyond the depth limit; must not overflow the Java stack.
        String deep = "{\"op\":\"HELLO\",\"limits\":" + "[".repeat(4096) + "0" + "]".repeat(4096) + "}";
        invalid(() -> PeerWire.decode(utf8(deep)));
    }

    @Test
    void unicodeEscapesRequireFourHexDigitsAndPairedSurrogates() throws IOException {
        String escape = "\\" + "u";
        assertEquals(
                "PING",
                PeerWire.decode(utf8("{\"op\":\"" + escape + "0050ING\"}")).get("op"));
        // A signed parseInt previously accepted +050 as P, turning malformed JSON into a valid PING.
        for (String escaped : List.of("+050ING", "-050ING", "005GING", "D800", "DC00", "D800" + escape + "0041")) {
            invalid(() -> PeerWire.decode(utf8("{\"op\":\"" + escape + escaped + "\"}")));
        }
        invalid(() -> PeerWire.decode(utf8("{\"op\":\"PING\",\"" + escape + "006fp\":\"PING\"}")));
    }

    @Test
    void overflowAndMalformedIdentifiersHaveBoundedWireErrors() throws IOException {
        Map<String, Object> hello = PeerWire.decode(utf8(hello("1", "2")));
        hello.put("minMajor", 2_147_483_648L);
        invalid(() -> PeerWire.encode(hello));
        invalid(() -> PeerWire.decode(
                utf8(hello("1", "2").replace("\"maxFrameBytes\":65536", "\"maxFrameBytes\":2147483648"))));
        invalid(() -> PeerWire.decode(utf8(hello("1", "2").replace("\"minMajor\":1", "\"minMajor\":1.0"))));
        invalid(() -> PeerWire.decode(utf8(hello("1", "2").replace("\"minMajor\":1", "\"minMajor\":1e0"))));
        for (String name : List.of("not-an-identifier", "A".repeat(26), "a".repeat(25) + "b")) {
            Map<String, Object> request =
                    PeerWire.message("GET_OBJECT", "namespace", "objects/aa", "name", name, "expectedHash", HASH);
            invalid(() -> PeerWire.encode(request));
            invalid(() -> PeerWire.decode(utf8("{\"op\":\"GET_OBJECT\",\"namespace\":\"objects/aa\",\"name\":\"" + name
                    + "\",\"expectedHash\":\"" + HASH + "\"}")));
        }
    }

    @Test
    void decimalCountersAndHelloLimitsEnforceTheirExactWireTypes() throws IOException {
        PeerWire.encode(PeerWire.message("INVENTORY", "after", "0", "through", "9223372036854775807"));
        for (Object counter : List.of("01", "-1", "+1", "1e0", "9223372036854775808", 1L)) {
            invalid(() -> PeerWire.encode(PeerWire.message("INVENTORY", "after", counter, "through", null)));
        }
        for (Map<String, Object> limits : List.of(
                PeerWire.message(null, "maxFrameBytes", 1023, "maxEntries", 1, "maxRequests", 1, "maxObjectStreams", 1),
                PeerWire.message(
                        null, "maxFrameBytes", 65537, "maxEntries", 1, "maxRequests", 1, "maxObjectStreams", 1),
                PeerWire.message(
                        null, "maxFrameBytes", 65536, "maxEntries", 129, "maxRequests", 8, "maxObjectStreams", 2),
                PeerWire.message(
                        null, "maxFrameBytes", 65536, "maxEntries", 128, "maxRequests", 1, "maxObjectStreams", 2))) {
            Map<String, Object> message = PeerWire.decode(utf8(hello("1", "2")));
            message.put("limits", limits);
            invalid(() -> PeerWire.encode(message));
        }
    }

    @Test
    void controlAndObjectNamesKeepTheExistingCanonicalFormatGrammar() throws IOException {
        for (String name : List.of("bootstrap", "bootstrap.2", "bootstrap.1024")) {
            assertTrue(PeerWire.controlKey("meta", name));
        }
        assertTrue(PeerWire.controlKey("membership", "0000000002"));
        assertTrue(PeerWire.controlKey("membership", "0000001024"));
        for (String name : List.of("bootstrap.1", "bootstrap.02", "bootstrap.1025", "recreated", "../bootstrap")) {
            assertFalse(PeerWire.controlKey("meta", name));
        }
        for (String name : List.of("2", "0000000001", "0000001025", "00000000002")) {
            assertFalse(PeerWire.controlKey("membership", name));
        }
        PeerWire.encode(PeerWire.message(
                "GET_OBJECT", "namespace", "commits/" + ACTOR + "/1", "name", sequence(1000), "expectedHash", HASH));
        PeerWire.encode(PeerWire.message(
                "GET_OBJECT", "namespace", "checkpoints/" + ACTOR, "name", sequence(0), "expectedHash", HASH));
        for (String namespace : List.of(
                "commits/" + ACTOR + "/0",
                "commits/" + ACTOR + "/01",
                "commits/" + ACTOR + "/1/",
                "checkpoints/" + ACTOR + "/0")) {
            invalid(() -> PeerWire.encode(PeerWire.message(
                    "GET_OBJECT", "namespace", namespace, "name", sequence(1000), "expectedHash", HASH)));
        }
        invalid(() -> PeerWire.encode(
                PeerWire.message("GET_OBJECT", "namespace", "objects/ab", "name", ACTOR, "expectedHash", HASH)));
        invalid(() -> PeerWire.encode(
                PeerWire.message("CONTROL_GET", "repoId", REPO, "namespace", "objects/aa", "name", ACTOR)));
    }

    @Test
    void inventoryContainsOnlyRootsAndStatusRequiresUniqueCommitReferences() throws IOException {
        Map<String, Object> commit = ref("commits/" + ACTOR + "/0", sequence(1));
        Map<String, Object> checkpoint = ref("checkpoints/" + ACTOR, sequence(0));
        PeerWire.encode(page(List.of(
                PeerWire.message(null, "offset", "1", "root", commit),
                PeerWire.message(null, "offset", "2", "root", checkpoint))));
        for (Map<String, Object> nonRoot :
                List.of(ref("objects/aa", ACTOR), ref("meta", "bootstrap"), ref("membership", "0000000002"))) {
            invalid(() -> PeerWire.encode(page(List.of(PeerWire.message(null, "offset", "1", "root", nonRoot)))));
        }
        PeerWire.encode(PeerWire.message("STATUS", "commits", List.of(commit)));
        invalid(() -> PeerWire.encode(PeerWire.message("STATUS", "commits", List.of(checkpoint))));
        invalid(() -> PeerWire.encode(PeerWire.message("STATUS", "commits", List.of(commit, Map.copyOf(commit)))));
        invalid(() -> PeerWire.encode(PeerWire.message("STATUS", "commits", List.of())));
        Map<String, Object> extraField = new java.util.LinkedHashMap<>(commit);
        extraField.put("path", "/private");
        invalid(() -> PeerWire.encode(PeerWire.message("STATUS", "commits", List.of(extraField))));

        List<Map<String, Object>> entries = new ArrayList<>();
        for (int i = 1; i <= 128; i++) {
            entries.add(PeerWire.message(
                    null, "offset", Integer.toString(i), "root", ref("commits/" + ACTOR + "/0", sequence(i))));
        }
        assertEquals(
                128, ((List<?>) PeerWire.decode(PeerWire.encode(page(entries))).get("entries")).size());
        entries.add(PeerWire.message(null, "offset", "129", "root", ref("commits/" + ACTOR + "/0", sequence(129))));
        invalid(() -> PeerWire.encode(page(entries)));
    }

    @Test
    void keyTranscriptAndRoleProofMatchIndependentGoldenFixture() throws IOException {
        // Generated independently with Python hashlib/hmac and u32 big-endian length/epoch fields.
        byte[] epochRoot = new byte[32];
        for (int i = 0; i < epochRoot.length; i++) epochRoot[i] = (byte) i;
        byte[] key = PeerEpochAccess.deriveAuthKey(
                epochRoot, new Identifier(HexFormat.of().parseHex(REPO)), 7);
        assertEquals("04f798b7e2bbe221bcbfd5b3ae21d77ddfbc1133b45c573b67aa4f7fdae85532", hex(key));
        byte[][] messages = fixture();
        for (byte[] message : messages) PeerWire.decode(message);
        byte[] transcript = PeerProof.transcript(messages[0], messages[1], messages[2], messages[3]);
        assertEquals("15945db70c57907d22fdbc4c0e15bd7483942abecd28dac24c09ff973f1d903e", hex(transcript));
        assertEquals(
                "17230416fb455db56c3dc45e359cabda9f5e7d6c6bfe905a2100934dc648f0de",
                hex(PeerProof.mac(key, transcript, true)));
        assertEquals(
                "daefd4ef464ec9a91f0311efd7f0285a1b5e1b26f3823cbbb20c734f5468c239",
                hex(PeerProof.mac(key, transcript, false)));
        assertEquals(
                "a726e7ed53ec4fc17279c4d167b042d1cc937116f6a294e53749ff0bd95b4030", PeerProof.sessionId(transcript));
    }

    @Test
    void proofsBindExactJsonBothNoncesRolesAndOpenIdentity() throws IOException {
        byte[][] messages = fixture();
        byte[] key = HexFormat.of().parseHex("04f798b7e2bbe221bcbfd5b3ae21d77ddfbc1133b45c573b67aa4f7fdae85532");
        byte[] original = PeerProof.transcript(messages[0], messages[1], messages[2], messages[3]);
        String originalMac = hex(PeerProof.mac(key, original, true));
        byte[] whitespace = utf8(" " + new String(messages[0], StandardCharsets.UTF_8));
        assertEquals(PeerWire.decode(messages[0]), PeerWire.decode(whitespace));
        List<byte[][]> changes = List.of(
                new byte[][] {whitespace, messages[1], messages[2], messages[3]},
                new byte[][] {utf8(hello("1", "a")), messages[1], messages[2], messages[3]},
                new byte[][] {messages[0], utf8(hello("3", "b")), messages[2], messages[3]},
                new byte[][] {messages[0], messages[1], utf8(open("a", "8")), messages[3]},
                new byte[][] {messages[0], messages[1], messages[2], utf8(open("7", "b"))},
                new byte[][] {messages[1], messages[0], messages[3], messages[2]});
        for (byte[][] changed : changes) {
            byte[] transcript = PeerProof.transcript(changed[0], changed[1], changed[2], changed[3]);
            assertNotEquals(hex(original), hex(transcript));
            assertNotEquals(originalMac, hex(PeerProof.mac(key, transcript, true)));
            assertNotEquals(PeerProof.sessionId(original), PeerProof.sessionId(transcript));
        }
        assertNotEquals(originalMac, hex(PeerProof.mac(key, original, false)));
        // Identical concatenated bytes split into different messages must have different transcripts.
        assertNotEquals(
                hex(PeerProof.transcript(utf8("ab"), utf8("c"), utf8("d"), utf8("e"))),
                hex(PeerProof.transcript(utf8("a"), utf8("bc"), utf8("d"), utf8("e"))));
    }

    private static void invalid(Executable operation) {
        PeerException failure = assertThrows(PeerException.class, operation);
        assertEquals(PeerException.Code.INVALID_OBJECT, failure.code());
        assertEquals("peer connection refused: INVALID_OBJECT", failure.getMessage());
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }

    private static DataInputStream input(byte[] value) {
        return new DataInputStream(new ByteArrayInputStream(value));
    }

    private static byte[] frame(int size, int kind, long id, byte[] payload) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeInt(size);
        output.writeByte(kind);
        output.writeLong(id);
        output.write(payload);
        return bytes.toByteArray();
    }

    private static String sequence(long value) {
        return String.format(java.util.Locale.ROOT, "%020d", value);
    }

    private static Map<String, Object> ref(String namespace, String name) {
        return PeerWire.message(null, "namespace", namespace, "name", name, "B", B, "hash", HASH);
    }

    private static Map<String, Object> page(List<Map<String, Object>> entries) {
        return PeerWire.message(
                "INVENTORY_PAGE",
                "storeGeneration",
                "8".repeat(32),
                "through",
                Integer.toString(entries.size()),
                "entries",
                entries,
                "next",
                Integer.toString(entries.size()),
                "done",
                true);
    }

    private static byte[][] fixture() {
        return new byte[][] {utf8(hello("1", "2")), utf8(hello("3", "4")), utf8(open("6", "8")), utf8(open("7", "9"))};
    }

    private static String hello(String device, String nonce) {
        return "{\"op\":\"HELLO\",\"deviceId\":\"" + device.repeat(64) + "\",\"nonce\":\"" + nonce.repeat(64)
                + "\",\"minMajor\":1,\"maxMajor\":1,\"limits\":{\"maxFrameBytes\":65536,\"maxEntries\":128,\"maxRequests\":1,\"maxObjectStreams\":1}}";
    }

    private static String open(String actor, String generation) {
        return "{\"op\":\"OPEN\",\"repoId\":\"" + REPO
                + "\",\"formatMajor\":2,\"B\":262144,\"epoch\":7,\"bootstrapHash\":\"" + HASH + "\",\"actorId\":\""
                + actor.repeat(32) + "\",\"storeGeneration\":\"" + generation.repeat(32)
                + "\",\"keyState\":\"UNLOCKED\"}";
    }
}
