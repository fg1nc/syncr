package io.fginc.syncr.engine.peer;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The client half of RELAY.md sections 3–4 against a scripted relay endpoint. */
class RelayTransportTest {
    @TempDir
    Path dir;

    private static final String REPO = "44".repeat(16);
    private static final String PEER_DEVICE = "66".repeat(32);

    private PeerIdentity identity() throws Exception {
        return PeerIdentity.create(dir.resolve("device").resolve("identity"));
    }

    @Test
    void registrationProvesDeviceKeyPossessionOverTheExactCredentialBytes() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        PeerIdentity identity = identity();
        RelayCredential credential = fixture.credential(REPO, identity.deviceId(), PEER_DEVICE);
        AtomicReference<Map<String, Object>> seen = new AtomicReference<>();
        List<RelayEvent> events = Collections.synchronizedList(new ArrayList<>());

        try (RelayStub stub = new RelayStub(fixture.relayTls, channel -> {
            seen.set(channel.read());
            channel.registered();
            assertEquals("BIND", channel.read().get("op"));
            channel.ready(PEER_DEVICE);
        })) {
            RelayConfiguration.Entry entry = fixture.entry(REPO, stub.address(), "a.credential");
            try (RelayRoute route = new RelayTransport(identity, events::add).open(entry, credential)) {
                assertEquals(PEER_DEVICE, route.peerDeviceId());
                assertEquals(REPO, route.repoId());
                assertEquals(identity.deviceId().compareTo(PEER_DEVICE) > 0, route.initiator());
                assertTrue(route.expiresAt().isAfter(Instant.now()));
            }
            stub.finished().get(10, java.util.concurrent.TimeUnit.SECONDS);
        }

        Map<String, Object> register = seen.get();
        assertEquals(
                Set.of("op", "minMajor", "maxMajor", "credential", "deviceId", "certificate", "nonce", "proof"),
                register.keySet());
        assertEquals("REGISTER", register.get("op"));
        assertEquals(1L, register.get("minMajor"));
        assertEquals(1L, register.get("maxMajor"));
        assertEquals(identity.deviceId(), register.get("deviceId"));
        // Byte-exact: the issuer signature and the device proof cover these credential bytes.
        assertArrayEquals(credential.encoded(), RelayJson.encode(RelayJson.object(register.get("credential"))));
        assertArrayEquals(
                identity.certificate().getEncoded(),
                Base64.getUrlDecoder().decode((String) register.get("certificate")));

        byte[] nonce = RelayCredential.parseHex((String) register.get("nonce"), 32);
        byte[] encoded = credential.encoded();
        byte[] relayId = RelayCredential.parseHex(fixture.relayId, 32);
        byte[] domain = "syncr/relay/v1/register".getBytes(StandardCharsets.US_ASCII);
        byte[] signed = ByteBuffer.allocate(domain.length + 4 + encoded.length + nonce.length + relayId.length)
                .put(domain)
                .putInt(encoded.length)
                .put(encoded)
                .put(nonce)
                .put(relayId)
                .array();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(identity.certificate().getPublicKey());
        verifier.update(signed);
        assertTrue(verifier.verify(RelayCredential.parseHex((String) register.get("proof"), 64)));

        assertEquals(
                List.of(
                        RelayEvent.Phase.CONNECTING,
                        RelayEvent.Phase.REGISTERED,
                        RelayEvent.Phase.BOUND,
                        RelayEvent.Phase.READY,
                        RelayEvent.Phase.CLOSED),
                events.stream().map(RelayEvent::phase).toList());
        String log = events.stream().map(RelayEvent::toString).reduce("", (a, b) -> a + "\n" + b);
        for (String secret : List.of(
                credential.claims().credentialId(),
                (String) register.get("nonce"),
                (String) register.get("proof"),
                (String) register.get("certificate"))) {
            assertFalse(log.contains(secret), "a relay event must not disclose " + secret);
        }
    }

    @Test
    void aReadyForAnotherDeviceIsAMisrouteAndNeverBecomesATunnel() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        PeerIdentity identity = identity();
        RelayCredential credential = fixture.credential(REPO, identity.deviceId(), PEER_DEVICE);
        try (RelayStub stub = new RelayStub(fixture.relayTls, channel -> {
            channel.read();
            channel.registered();
            channel.read();
            channel.ready("77".repeat(32));
        })) {
            RelayConfiguration.Entry entry = fixture.entry(REPO, stub.address(), "a.credential");
            RelayException failure =
                    assertThrows(RelayException.class, () -> new RelayTransport(identity).open(entry, credential));
            assertEquals(RelayCode.PAIR_MISMATCH, failure.code());
            assertFalse(failure.retryable());
        }
    }

    @Test
    void relayRefusalsBecomeBoundedCodesWithTheContractsRetryAdvice() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        PeerIdentity identity = identity();
        RelayCredential credential = fixture.credential(REPO, identity.deviceId(), PEER_DEVICE);
        assertEquals(RelayCode.CREDENTIAL_REVOKED, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.reject("CREDENTIAL_REVOKED", false);
        }));
        assertEquals(RelayCode.DUPLICATE_CHANNEL, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.reject("DUPLICATE_CHANNEL", true);
        }));
        assertEquals(RelayCode.SESSION_EXPIRED, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.registered();
            channel.read();
            channel.closed("SESSION_EXPIRED", true);
        }));
        assertEquals(RelayCode.CLOSED, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.registered();
            channel.read();
            channel.closed("RELAY_SHUTDOWN", true);
        }));
        // A relay is not allowed to invent an operation, a code or a local-only diagnostic.
        assertEquals(RelayCode.PROTOCOL, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.reject("CONFIGURATION", false);
        }));
        assertEquals(RelayCode.PROTOCOL, refusal(fixture, identity, credential, channel -> {
            channel.read();
            channel.send(new java.util.LinkedHashMap<>(Map.of("op", "PONG")));
        }));
        assertEquals(RelayCode.UNSUPPORTED_VERSION, refusal(fixture, identity, credential, channel -> {
            channel.read();
            Map<String, Object> registered = new java.util.LinkedHashMap<>();
            registered.put("op", "REGISTERED");
            registered.put("major", 2);
            registered.put("registrationId", RelayFixture.hex(16));
            registered.put("channelToken", RelayFixture.hex(32));
            registered.put("expiresAt", Long.toString(Instant.now().getEpochSecond() + 30));
            channel.send(registered);
        }));
        assertEquals(RelayCode.CLOSED, refusal(fixture, identity, credential, channel -> {
            channel.read();
        }));
    }

    @Test
    void anEndpointWithoutThePinnedKeyNeverReceivesTheRegistration() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        PeerIdentity identity = identity();
        RelayCredential credential = fixture.credential(
                REPO,
                identity.deviceId(),
                PEER_DEVICE,
                "ab".repeat(32),
                fixture.pairId,
                Instant.now().minusSeconds(10),
                Instant.now().plusSeconds(600));
        AtomicReference<Map<String, Object>> seen = new AtomicReference<>();
        try (RelayStub stub = new RelayStub(fixture.relayTls, channel -> seen.set(channel.read()))) {
            RelayConfiguration.Entry entry = fixture.entry(REPO, stub.address(), "a.credential", "ab".repeat(32));
            RelayException failure =
                    assertThrows(RelayException.class, () -> new RelayTransport(identity).open(entry, credential));
            assertEquals(RelayCode.RELAY_NOT_TRUSTED, failure.code());
            assertNull(seen.get(), "a relay that is not the pinned relay must not see a credential");
        }
    }

    @Test
    void localCredentialProblemsAreRefusedBeforeAnyRelayIsContacted() throws Exception {
        RelayFixture fixture = new RelayFixture(dir.resolve("operator"));
        PeerIdentity identity = identity();
        // Nothing listens here: reaching the network at all would fail differently.
        InetSocketAddress unreachable = new InetSocketAddress("127.0.0.1", 1);
        RelayConfiguration.Entry entry = fixture.entry(REPO, unreachable, "a.credential");
        RelayTransport transport = new RelayTransport(identity);

        assertEquals(
                RelayCode.CONFIGURATION,
                code(() -> transport.open(entry, fixture.credential(REPO, PEER_DEVICE, identity.deviceId()))));
        assertEquals(
                RelayCode.CONFIGURATION,
                code(() ->
                        transport.open(entry, fixture.credential("55".repeat(16), identity.deviceId(), PEER_DEVICE))));
        assertEquals(
                RelayCode.CONFIGURATION,
                code(() -> transport.open(
                        entry,
                        fixture.credential(
                                REPO,
                                identity.deviceId(),
                                PEER_DEVICE,
                                "ab".repeat(32),
                                fixture.pairId,
                                Instant.now().minusSeconds(10),
                                Instant.now().plusSeconds(600)))));
        assertEquals(
                RelayCode.CREDENTIAL_EXPIRED,
                code(() -> transport.open(
                        entry,
                        fixture.credential(
                                REPO,
                                identity.deviceId(),
                                PEER_DEVICE,
                                fixture.relayId,
                                fixture.pairId,
                                Instant.now().minusSeconds(600),
                                Instant.now().minusSeconds(60)))));

        RelayCredential forged = fixture.credential(REPO, identity.deviceId(), PEER_DEVICE);
        RelayCredential resigned = new RelayCredential(forged.claims(), new byte[64]);
        assertEquals(RelayCode.INVALID_CREDENTIAL, code(() -> transport.open(entry, resigned)));
    }

    private interface Attempt {
        void run() throws Exception;
    }

    private static RelayCode code(Attempt attempt) {
        try {
            attempt.run();
            return fail("the route must be refused");
        } catch (RelayException e) {
            return e.code();
        } catch (Exception e) {
            return fail("unexpected failure: " + e);
        }
    }

    private RelayCode refusal(
            RelayFixture fixture, PeerIdentity identity, RelayCredential credential, RelayStub.Script script)
            throws IOException {
        try (RelayStub stub = new RelayStub(fixture.relayTls, script)) {
            RelayConfiguration.Entry entry = fixture.entry(REPO, stub.address(), "a.credential");
            RelayException failure =
                    assertThrows(RelayException.class, () -> new RelayTransport(identity).open(entry, credential));
            return failure.code();
        }
    }
}
