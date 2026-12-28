package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.peer.PeerEndpoint;
import io.fginc.syncr.engine.peer.PeerException;
import io.fginc.syncr.engine.peer.PeerIdentity;
import io.fginc.syncr.engine.peer.PeerRepository;
import io.fginc.syncr.engine.peer.PeerSession;
import io.fginc.syncr.engine.peer.PeerTrustStore;
import io.fginc.syncr.engine.peer.PeerWire;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.format.Sha256;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.ReplayableSource;
import io.fginc.syncr.storage.spi.StorageException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real mutually authenticated transport between independent retained stores; no shared backend. */
@SuppressWarnings("try")
class PeerReplicationTest {
    @TempDir
    Path dir;

    private static final RepositoryPath NOTE = new RepositoryPath("note.txt");

    @BeforeEach
    void supportedFilesystem() {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void delayedInventoryDoesNotAdvanceTheCursorOrCompleteAnEmptyBaseline() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "pending review");
            pair.captureA();
            AtomicBoolean defer = new AtomicBoolean(true);
            pair.handlerA = delegate -> (session, request) -> {
                if ("INVENTORY".equals(request.get("op")) && defer.get()) {
                    throw new PeerException(PeerException.Code.RETRY_LATER);
                }
                return delegate.handle(session, request);
            };
            pair.connect();
            var waiting = pair.repB.replicate(pair.outgoing, 128);
            assertFalse(waiting.inventoryComplete());
            assertEquals(0, waiting.discovered());
            pair.repB.apply();
            assertFalse(new PeerProgress(pair.b).baselineReady());
            assertTrue(roots(pair.b).isEmpty());
            defer.set(false);
            pair.settle();
            assertEquals("pending review", Files.readString(pair.rootB.resolve("note.txt")));
        }
    }

    @Test
    void initialAndIncrementalReplicationConvergeInBothDirectionsAndKeepUnrelatedFiles() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootB.resolve("unrelated.txt"), "already on the joining device");
            Files.writeString(pair.rootA.resolve("note.txt"), "from Air");
            pair.captureA();
            pair.connect();
            pair.settle();
            assertEquals("from Air", Files.readString(pair.rootB.resolve("note.txt")));
            assertEquals("already on the joining device", Files.readString(pair.rootB.resolve("unrelated.txt")));
            Files.writeString(pair.rootB.resolve("note.txt"), "edited on Mini");
            pair.captureB();
            pair.settle();
            assertEquals("edited on Mini", Files.readString(pair.rootA.resolve("note.txt")));
            assertEquals(historyIds(pair.a), historyIds(pair.b));
            assertEquals(1, heads(pair.a).size());
            assertTrue(new Verifier(pair.a).verify().ok());
            assertTrue(new Verifier(pair.b).verify().ok());
            assertEquals(
                    "NOTHING_TO_PUBLISH",
                    new Publisher(pair.a).publish(Scanner.HashPolicy.ALL).state());
        }
    }

    @Test
    void aNoteAndItsConflictCopyEditedTogetherReachTheOtherPeer() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "agreed");
            pair.captureA();
            pair.connect();
            pair.settle();
            Files.writeString(pair.rootA.resolve("note.txt"), "from Air");
            Files.writeString(pair.rootB.resolve("note.txt"), "from Mini");
            pair.captureA();
            pair.captureB();
            pair.settle();
            Path copy;
            try (var files = Files.list(pair.rootB)) {
                copy = files.filter(p -> p.getFileName().toString().contains(".syncr-conflict-"))
                        .findFirst()
                        .orElseThrow();
            }
            Files.writeString(copy, "copy edited on Mini");
            Files.writeString(pair.rootB.resolve("note.txt"), "note edited on Mini");
            Publisher.Outcome outcome = pair.captureB();
            assertEquals("LOCAL_COMMITTED", outcome.state());
            assertEquals(2, outcome.files());
            pair.settle();
            for (Workspace ws : List.of(pair.a, pair.b)) {
                java.util.Set<String> contents = new java.util.HashSet<>();
                for (var head : heads(ws)) {
                    assertEquals(1, head.version().parents().size(), "each edit supersedes its own source");
                    Path restored = Files.createTempDirectory(dir, "edit-");
                    new History(ws).extract(NOTE, head.version().id(), restored);
                    contents.add(Files.readString(restored.resolve("note.txt")));
                }
                assertEquals(java.util.Set.of("copy edited on Mini", "note edited on Mini"), contents);
                assertEquals(
                        "NOTHING_TO_PUBLISH",
                        new Publisher(ws).publish(Scanner.HashPolicy.ALL).state());
                assertTrue(new Verifier(ws).verify().ok());
            }
            assertEquals(historyIds(pair.a), historyIds(pair.b));
        }
    }

    @Test
    void joiningBaselinePreservesSamePathLocalContentAndBlocksPublicationAcrossRestart() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "remote repository version");
            pair.captureA();
            Files.writeString(pair.rootB.resolve("note.txt"), "preexisting Mini version");
            assertEquals("PEER_BASELINE_PENDING", pair.captureB().state());
            assertEquals(0, roots(pair.b).size());
            pair.reopenB();
            assertEquals("PEER_BASELINE_PENDING", pair.captureB().state());
            pair.connect();
            for (int i = 0; i < 4; i++) pair.repB.replicate(pair.outgoing, 128);
            assertEquals("preexisting Mini version", Files.readString(pair.rootB.resolve("note.txt")));
            assertEquals("PEER_BASELINE_PENDING", pair.captureB().state());
            pair.settle();
            assertEquals(2, heads(pair.b).size());
            assertEquals(heads(pair.a), heads(pair.b));
            java.util.Set<String> content = new java.util.HashSet<>();
            for (var head : heads(pair.b)) {
                Path restored = dir.resolve("rescue-" + head.version().id().value());
                new History(pair.b).extract(NOTE, head.version().id(), restored);
                content.add(Files.readString(restored.resolve("note.txt")));
            }
            assertEquals(java.util.Set.of("remote repository version", "preexisting Mini version"), content);
            assertTrue(new PeerProgress(pair.b).baselineReady());
        }
    }

    @Test
    void reconnectWithoutFreshEditsTransfersOverwrittenAndDeletedHistoryAcrossAuthorGaps() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "first offline version");
            pair.captureA();
            Files.writeString(pair.rootA.resolve("note.txt"), "second offline version");
            assertThrows(
                    PublisherRecoveryTest.Killed.class,
                    () -> new Publisher(pair.a, point -> {
                                if (point.equals("after-reserve")) throw new PublisherRecoveryTest.Killed(point);
                            })
                            .publish(Scanner.HashPolicy.ALL));
            pair.reopenA();
            assertEquals(3L, pair.captureA().seq().orElseThrow());
            Files.writeString(pair.rootA.resolve("note.txt"), "third offline version");
            pair.captureA();
            Files.delete(pair.rootA.resolve("note.txt"));
            pair.captureA();
            Map<String, String> frozen = exactObjects(pair.a);
            pair.reopenA();
            pair.connect();
            pair.settle();
            assertFalse(Files.exists(pair.rootB.resolve("note.txt")));
            var history = new History(pair.b).list(NOTE);
            assertEquals(
                    List.of(1L, 3L, 4L, 5L),
                    history.stream().map(History.Entry::sequence).toList());
            assertEquals(Kind.TOMBSTONE, history.getLast().kind());
            List<String> versions = List.of("first offline version", "second offline version", "third offline version");
            for (int i = 0; i < versions.size(); i++) {
                Path restored = dir.resolve("old-version-" + i);
                new History(pair.b).extract(NOTE, history.get(i).version().id(), restored);
                assertEquals(versions.get(i), Files.readString(restored.resolve("note.txt")));
            }
            assertEquals(frozen, exactObjects(pair.b));
            pair.disconnect();
            pair.reopenA();
            pair.reopenB();
            pair.connect();
            pair.settle();
            assertEquals(4, roots(pair.b).size());
            assertEquals(frozen, exactObjects(pair.b));
            assertEquals(historyIds(pair.a), historyIds(pair.b));
        }
    }

    @Test
    void concurrentEditsAndEditDeleteKeepBothHeadsAfterActualBidirectionalReplication() throws Exception {
        for (boolean delete : List.of(false, true)) {
            try (var pair = new Pair(dir.resolve(delete ? "edit-delete" : "edit-edit"))) {
                Files.writeString(pair.rootA.resolve("note.txt"), "shared baseline");
                pair.captureA();
                pair.connect();
                pair.settle();
                pair.disconnect();
                Files.writeString(pair.rootA.resolve("note.txt"), "Air side");
                pair.captureA();
                if (delete) Files.delete(pair.rootB.resolve("note.txt"));
                else Files.writeString(pair.rootB.resolve("note.txt"), "Mini side");
                pair.captureB();
                pair.connect();
                pair.settle();
                assertEquals(historyIds(pair.a), historyIds(pair.b));
                assertEquals(2, heads(pair.a).size());
                assertEquals(heads(pair.a), heads(pair.b));
                assertEquals(
                        delete ? 1 : 0,
                        heads(pair.b).stream()
                                .filter(h -> h.kind() == Kind.TOMBSTONE)
                                .count());
                for (var head : heads(pair.b)) {
                    if (head.kind() != Kind.FILE) continue;
                    Path restored =
                            pair.base.resolve("restore-" + head.version().id().value());
                    new History(pair.b).extract(NOTE, head.version().id(), restored);
                    assertTrue(
                            List.of("Air side", "Mini side").contains(Files.readString(restored.resolve("note.txt"))));
                }
            }
        }
    }

    @Test
    void interruptedObjectAndReceiverRestartRetryOriginalCiphertextWithoutApplyingPartialHistory() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "safe baseline");
            pair.captureA();
            pair.connect();
            pair.settle();
            pair.disconnect();
            byte[] large = Corpus.bytes(47, 5 * Corpus.SIZE.payloadCapacity() + 123);
            Files.write(pair.rootA.resolve("note.txt"), large);
            pair.captureA();
            Map<String, String> frozen = exactObjects(pair.a);
            AtomicBoolean cut = new AtomicBoolean(true);
            pair.handlerA = delegate -> (session, request) -> {
                PeerSession.Reply reply = delegate.handle(session, request);
                if ("GET_OBJECT".equals(request.get("op")) && cut.compareAndSet(true, false)) {
                    PeerSession.ObjectReply object = (PeerSession.ObjectReply) reply;
                    return new PeerSession.ObjectReply(
                            object.namespace(),
                            object.name(),
                            new PeerRepository.Control(
                                    object.object().hash(), object.object().B(), output -> {
                                        output.write(new byte[1024]);
                                        throw new IOException("simulated connection loss during an object");
                                    }));
                }
                return reply;
            };
            pair.connect();
            assertThrows(IOException.class, () -> pair.repB.replicate(pair.outgoing, 128));
            assertFalse(cut.get());
            assertEquals("safe baseline", Files.readString(pair.rootB.resolve("note.txt")));
            pair.disconnect();
            pair.reopenB();
            pair.handlerA = UnaryOperator.identity();
            pair.connect();
            pair.settle();
            assertArrayEquals(large, Files.readAllBytes(pair.rootB.resolve("note.txt")));
            assertEquals(frozen, exactObjects(pair.b));
            assertEquals(2, roots(pair.b).size());
        }
    }

    @Test
    void missingDependencyKeepsDeletionPendingUntilTheCompleteCommitCanBeRetained() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "before");
            Files.writeString(pair.rootA.resolve("remove.txt"), "keep until the whole commit is available");
            pair.captureA();
            pair.connect();
            pair.settle();
            pair.disconnect();
            Files.writeString(pair.rootA.resolve("note.txt"), "after");
            Files.delete(pair.rootA.resolve("remove.txt"));
            pair.captureA();
            RetainedStore.Ref latest = roots(pair.a).getLast();
            AtomicBoolean missing = new AtomicBoolean(true);
            AtomicInteger denied = new AtomicInteger();
            pair.handlerA = delegate -> (session, request) -> {
                if (missing.get()
                        && "GET_OBJECT".equals(request.get("op"))
                        && request.get("namespace") instanceof String namespace
                        && namespace.startsWith("objects/")) {
                    denied.incrementAndGet();
                    throw new PeerException(PeerException.Code.NOT_FOUND);
                }
                return delegate.handle(session, request);
            };
            pair.connect();
            for (int i = 0; i < 8; i++) pair.repB.replicate(pair.outgoing, 8);
            pair.repB.apply();
            assertTrue(denied.get() > 0);
            Map<String, Object> pending = status(pair.accepted, latest);
            assertEquals(false, pending.get("retained"));
            assertEquals(false, pending.get("indexed"));
            assertNotEquals("INVALID", pending.get("state"));
            assertEquals("before", Files.readString(pair.rootB.resolve("note.txt")));
            assertTrue(Files.exists(pair.rootB.resolve("remove.txt")));
            missing.set(false);
            pair.settle();
            assertEquals("after", Files.readString(pair.rootB.resolve("note.txt")));
            assertFalse(Files.exists(pair.rootB.resolve("remove.txt")));
            assertEquals(true, status(pair.accepted, latest).get("retained"));
        }
    }

    @Test
    void aCommitAnotherDeviceListedButHasNotSentStopsAWholeRestore() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "before");
            pair.captureA();
            pair.connect();
            pair.settle();
            pair.disconnect();
            Files.writeString(pair.rootA.resolve("note.txt"), "after");
            pair.captureA();
            Path offline = dir.resolve("offline");
            // Nothing announced the edit, so a device on its own restores what it has.
            assertTrue(new Restorer(pair.b).restore(offline).gaps().none());

            AtomicBoolean missing = new AtomicBoolean(true);
            pair.handlerA = delegate -> (session, request) -> {
                if (missing.get()
                        && "GET_OBJECT".equals(request.get("op"))
                        && request.get("namespace") instanceof String namespace
                        && namespace.startsWith("objects/")) {
                    throw new PeerException(PeerException.Code.NOT_FOUND);
                }
                return delegate.handle(session, request);
            };
            pair.connect();
            for (int i = 0; i < 8; i++) pair.repB.replicate(pair.outgoing, 8);
            Path into = dir.resolve("restored");
            String why = assertThrows(Restorer.IncompleteException.class, () -> new Restorer(pair.b).restore(into))
                    .getMessage();
            assertTrue(why.contains("commit 2 of device " + Gaps.label(pair.a.actorId())), why);
            assertTrue(why.contains("another device listed it"), why);
            assertFalse(Files.exists(into));

            missing.set(false);
            pair.settle();
            assertTrue(new Restorer(pair.b).restore(into).gaps().none());
            assertEquals("after", Files.readString(into.resolve("note.txt")));
        }
    }

    @Test
    void lostStatusAndBothRestartsRecoverTheExactDurableReceipt() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "recorded offline");
            pair.captureA();
            RetainedStore.Ref root = roots(pair.a).getFirst();
            AtomicBoolean drop = new AtomicBoolean(true);
            pair.handlerB = delegate -> (session, request) -> {
                if ("STATUS".equals(request.get("op")) && drop.compareAndSet(true, false)) {
                    session.close();
                    throw new IOException("simulated lost receipt");
                }
                return delegate.handle(session, request);
            };
            pair.connect();
            for (int i = 0; i < 8; i++) pair.repB.replicate(pair.outgoing, 128);
            pair.repB.apply();
            assertEquals("recorded offline", Files.readString(pair.rootB.resolve("note.txt")));
            assertThrows(IOException.class, () -> pair.repA.replicate(pair.accepted, 128));
            assertFalse(drop.get());
            String device = pair.identityB.deviceId();
            String generation =
                    pair.b.retainedStore().orElseThrow().generation().hex();
            assertTrue(new PeerProgress(pair.a)
                    .receipt(device, generation, pair.a.epoch(), root)
                    .isEmpty());
            pair.disconnect();
            pair.reopenA();
            pair.reopenB();
            pair.handlerB = UnaryOperator.identity();
            pair.connect();
            pair.settle();
            var receipt = new PeerProgress(pair.a)
                    .receipt(device, generation, pair.a.epoch(), root)
                    .orElseThrow();
            assertTrue(receipt.retained());
            assertTrue(receipt.indexed());
            assertNotNull(receipt.application());
            pair.disconnect();
            pair.reopenA();
            assertEquals(
                    receipt,
                    new PeerProgress(pair.a)
                            .receipt(device, generation, pair.a.epoch(), root)
                            .orElseThrow());
            assertEquals(1, roots(pair.b).size());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void exactHashDoesNotMakeAnUnauthenticatedCommitValid() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "must not reach the joining filesystem");
            pair.captureA();
            RetainedStore.Ref original = roots(pair.a).getFirst();
            byte[] damaged = pair.a.provider().getBytes(original.key(), original.B());
            damaged[damaged.length - 1] ^= 1;
            RetainedStore.Ref invalid =
                    new RetainedStore.Ref(original.key(), original.B(), Sha256.hex(Sha256.of(damaged)));
            pair.handlerA = delegate -> (session, request) -> {
                if ("GET_OBJECT".equals(request.get("op"))
                        && original.key().namespace().equals(request.get("namespace"))
                        && original.key().name().equals(request.get("name"))) {
                    return new PeerSession.ObjectReply(
                            original.key().namespace(),
                            original.key().name(),
                            new PeerRepository.Control(invalid.hash(), invalid.B(), output -> output.write(damaged)));
                }
                PeerSession.Reply reply = delegate.handle(session, request);
                if ("INVENTORY".equals(request.get("op"))) {
                    Map<String, Object> response = ((PeerSession.ControlReply) reply).message();
                    List<Map<String, Object>> entries = ((List<Map<String, Object>>) response.get("entries"))
                            .stream()
                                    .map(entry ->
                                            Map.<String, Object>of("offset", entry.get("offset"), "root", ref(invalid)))
                                    .toList();
                    return new PeerSession.ControlReply(PeerWire.message(
                            "INVENTORY_PAGE",
                            "storeGeneration",
                            response.get("storeGeneration"),
                            "through",
                            response.get("through"),
                            "entries",
                            entries,
                            "next",
                            response.get("next"),
                            "done",
                            response.get("done")));
                }
                return reply;
            };
            pair.connect();
            for (int i = 0; i < 8; i++) pair.repB.replicate(pair.outgoing, 8);
            var state = status(pair.accepted, invalid);
            assertEquals("INVALID", state.get("state"));
            assertEquals(false, state.get("retained"));
            assertEquals(false, state.get("indexed"));
            assertEquals("INVALID_OBJECT", state.get("error"));
            assertEquals(0, roots(pair.b).size());
            assertFalse(Files.exists(pair.rootB.resolve("note.txt")));
            pair.disconnect();
            pair.reopenB();
            pair.connect();
            assertEquals("INVALID", status(pair.accepted, invalid).get("state"));
        }
    }

    @Test
    void oneObjectBudgetYieldsBetweenTransfersAndEventuallyRetainsEveryRoot() throws Exception {
        try (var pair = new Pair(dir)) {
            for (int i = 0; i < 4; i++) {
                Files.write(pair.rootA.resolve("note.txt"), Corpus.bytes(i, 3 * Corpus.SIZE.payloadCapacity() + 47));
                pair.captureA();
            }
            AtomicInteger objectRequests = new AtomicInteger();
            pair.handlerA = delegate -> (session, request) -> {
                if ("GET_OBJECT".equals(request.get("op"))) objectRequests.incrementAndGet();
                if ("STATUS".equals(request.get("op")))
                    assertTrue(((List<?>) request.get("commits")).size()
                            <= session.limits().maxEntries());
                PeerSession.Reply reply = delegate.handle(session, request);
                if (reply instanceof PeerSession.ControlReply control) {
                    assertTrue(PeerWire.encode(control.message()).length
                            <= session.limits().maxFrameBytes());
                    if ("INVENTORY_PAGE".equals(control.message().get("op")))
                        assertTrue(((List<?>) control.message().get("entries")).size()
                                <= session.limits().maxEntries());
                }
                return reply;
            };
            pair.connect();
            boolean complete = false;
            for (int i = 0; i < 256; i++) {
                int before = objectRequests.get();
                PeerReplicator.Report report = pair.repB.replicate(pair.outgoing, 1);
                assertTrue(objectRequests.get() - before <= 1, "one bounded step fetched more than one object");
                if (report.inventoryComplete()
                        && report.pending() == 0
                        && roots(pair.b).size() == 4) {
                    complete = true;
                    break;
                }
            }
            assertTrue(complete, "small work units must still make fair progress through all roots");
            assertTrue(objectRequests.get() > 4);
            pair.repB.apply();
            assertArrayEquals(
                    Files.readAllBytes(pair.rootA.resolve("note.txt")),
                    Files.readAllBytes(pair.rootB.resolve("note.txt")));
            assertEquals(exactObjects(pair.a), exactObjects(pair.b));
        }
    }

    @Test
    void bothEndpointsCanPullConcurrentlyOnTheSameAuthenticatedSession() throws Exception {
        try (var pair = new Pair(dir)) {
            pair.connect();
            pair.settle();
            Files.writeString(pair.rootA.resolve("air.txt"), "Air's offline edit");
            Files.writeString(pair.rootB.resolve("mini.txt"), "Mini's offline edit");
            pair.captureA();
            pair.captureB();
            CompletableFuture<Void> air = CompletableFuture.runAsync(() -> {
                try {
                    pair.repA.replicate(pair.accepted, 128);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            CompletableFuture<Void> mini = CompletableFuture.runAsync(() -> {
                try {
                    pair.repB.replicate(pair.outgoing, 128);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            try {
                CompletableFuture.allOf(air, mini).get(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                pair.disconnect();
                throw e;
            }
            pair.settle();
            assertEquals("Air's offline edit", Files.readString(pair.rootB.resolve("air.txt")));
            assertEquals("Mini's offline edit", Files.readString(pair.rootA.resolve("mini.txt")));
        }
    }

    @Test
    void inventoryBeyond128RootsKeepsItsSnapshotAndDurableCursorAcrossReceiverRestart() throws Exception {
        try (var pair = new Pair(dir)) {
            // Empty, authenticated checkpoint roots isolate catalog paging from commit/application work.
            // Checkpoint hints must not be mistaken for retained historical bytes on the receiver.
            for (int seq = 1; seq <= 130; seq++) checkpointHint(pair.a, seq);
            pair.connect();
            var first = pair.repB.replicate(pair.outgoing, 1);
            assertEquals(128, first.discovered());
            assertFalse(first.inventoryComplete());
            String device = pair.identityA.deviceId();
            String generation =
                    pair.a.retainedStore().orElseThrow().generation().hex();
            var cursor = new PeerProgress(pair.b).cursor(device, generation);
            assertEquals(128, cursor.after());
            assertEquals(130L, cursor.through());
            assertTrue(
                    Gaps.of(pair.b, java.util.Optional.empty()).unchecked().isPresent(),
                    "two entries are still unread");
            pair.disconnect();
            checkpointHint(pair.a, 131);
            pair.reopenB();
            assertEquals(cursor, new PeerProgress(pair.b).cursor(device, generation));
            pair.connect();
            var second = pair.repB.replicate(pair.outgoing, 1);
            assertEquals(2, second.discovered(), "the existing snapshot must exclude the newly appended root");
            assertTrue(second.inventoryComplete());
            assertEquals(
                    130, new PeerProgress(pair.b).cursor(device, generation).after());
            assertNull(new PeerProgress(pair.b).cursor(device, generation).through());
            var third = pair.repB.replicate(pair.outgoing, 1);
            assertEquals(1, third.discovered());
            assertEquals(
                    131, new PeerProgress(pair.b).cursor(device, generation).after());
            long discovered = pair.b.state().transaction(tx -> {
                try (var statement = tx.connection().prepareStatement("SELECT COUNT(*) FROM peer_history_root");
                        var rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            });
            assertEquals(131, discovered);
            assertEquals(0, roots(pair.b).size(), "checkpoint discovery is not a possession receipt");
        }
    }

    @Test
    void inventoryGenerationChangingInsideAnAuthenticatedSessionRequiresANewOpen() throws Exception {
        try (var pair = new Pair(dir)) {
            pair.handlerA = delegate -> (session, request) -> {
                PeerSession.Reply reply = delegate.handle(session, request);
                if (!"INVENTORY".equals(request.get("op"))) return reply;
                Map<String, Object> page = ((PeerSession.ControlReply) reply).message();
                return new PeerSession.ControlReply(PeerWire.message(
                        "INVENTORY_PAGE",
                        "storeGeneration",
                        "ab".repeat(16),
                        "through",
                        page.get("through"),
                        "entries",
                        page.get("entries"),
                        "next",
                        page.get("next"),
                        "done",
                        page.get("done")));
            };
            pair.connect();
            assertThrows(IOException.class, () -> pair.repB.replicate(pair.outgoing, 1));
            assertTrue(pair.outgoing.closed());
            assertEquals(
                    0,
                    new PeerProgress(pair.b)
                            .cursor(
                                    pair.identityA.deviceId(),
                                    pair.a
                                            .retainedStore()
                                            .orElseThrow()
                                            .generation()
                                            .hex())
                            .after());
        }
    }

    @Test
    void currentEpochJoinRecoversOldHistoryWithoutAnObsoleteBootstrapOrPassphrase() throws Exception {
        try (var pair = new Pair(dir, true)) {
            assertEquals(2, pair.a.epoch());
            assertEquals(2, pair.b.epoch());
            assertTrue(pair.b
                    .retainedStore()
                    .orElseThrow()
                    .presence(Workspace.BOOTSTRAP)
                    .isEmpty());
            Files.writeString(pair.rootA.resolve("note.txt"), "history in the current epoch");
            pair.captureA();
            pair.connect();
            pair.settle();
            var history = new History(pair.b).list(NOTE);
            assertEquals(2, history.size());
            assertEquals("history in the current epoch", Files.readString(pair.rootB.resolve("note.txt")));
            Path restored = dir.resolve("pre-rotation");
            new History(pair.b).extract(NOTE, history.getFirst().version().id(), restored);
            assertEquals("history before the key rotation", Files.readString(restored.resolve("note.txt")));
            assertTrue(pair.b
                    .retainedStore()
                    .orElseThrow()
                    .presence(Workspace.BOOTSTRAP)
                    .isEmpty());
            pair.disconnect();
            pair.reopenB();
            assertEquals(2, new History(pair.b).list(NOTE).size());
        }
    }

    @Test
    void aDuplicatedInventoryEntryIsRefusedAndRedeliveryAfterwardsChangesNothing() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "offered more than once");
            Files.writeString(pair.rootA.resolve("other.txt"), "second object");
            pair.captureA();
            Map<String, String> receiverBefore = exactObjects(pair.b);
            AtomicBoolean duplicate = new AtomicBoolean(true);
            // Repeat every entry of the first inventory page. A root offered twice inside one
            // page is a protocol violation, and refusing it is what keeps a duplicate from
            // becoming a second version of the same history.
            pair.handlerA = delegate -> (session, request) -> {
                var reply = delegate.handle(session, request);
                if (!"INVENTORY".equals(request.get("op")) || !(reply instanceof PeerSession.ControlReply control)) {
                    return reply;
                }
                if (!(control.message().get("entries") instanceof List<?> entries) || entries.isEmpty()) {
                    return reply;
                }
                if (!duplicate.compareAndSet(true, false)) return reply;
                List<Object> repeated = new ArrayList<>();
                for (Object entry : entries) {
                    repeated.add(entry);
                    repeated.add(entry);
                }
                Map<String, Object> copy = new java.util.LinkedHashMap<>(control.message());
                copy.put("entries", repeated);
                return new PeerSession.ControlReply(copy);
            };
            pair.connect();
            PeerException refused = assertThrows(PeerException.class, () -> pair.repB.replicate(pair.outgoing, 128));
            assertEquals(PeerException.Code.INVALID_OBJECT, refused.code());
            assertFalse(duplicate.get());

            // The refusal left nothing behind: no captured root, no half-written file.
            assertEquals(receiverBefore, exactObjects(pair.b));
            assertFalse(Files.exists(pair.rootB.resolve("note.txt")));

            // An honest session then converges, and replicating again is a no-op, so the
            // same history arriving a second time never captures a second version.
            pair.disconnect();
            pair.reopenA();
            pair.reopenB();
            pair.handlerA = UnaryOperator.identity();
            pair.connect();
            pair.settle();
            assertEquals("offered more than once", Files.readString(pair.rootB.resolve("note.txt")));
            assertEquals("second object", Files.readString(pair.rootB.resolve("other.txt")));
            assertEquals(exactObjects(pair.a), exactObjects(pair.b));
            assertEquals(1, new History(pair.b).list(NOTE).size());

            var extra = pair.repB.replicate(pair.outgoing, 128);
            assertEquals(0, extra.downloaded());
            assertEquals(0, extra.discovered());
            assertEquals(1, new History(pair.b).list(NOTE).size());
        }
    }

    @Test
    void anAuthenticatedPeerCannotReachAnyDaemonControlVerb() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "not reachable from the peer port");
            pair.captureA();
            pair.connect();
            pair.settle();
            assertEquals("not reachable from the peer port", Files.readString(pair.rootB.resolve("note.txt")));

            // The control socket's vocabulary must mean nothing on the peer port, even to a
            // fully authenticated peer. Administration stays on the owner-only Unix socket.
            for (String verb : List.of(
                    "status",
                    "status-json",
                    "stop",
                    "ping",
                    "pause",
                    "resume",
                    "sync",
                    "verify",
                    "verify-full",
                    "repair",
                    "add",
                    "remove",
                    "peer-status",
                    "peer-status-json",
                    "peer-sync")) {
                PeerException refused = assertThrows(
                        PeerException.class,
                        () -> pair.outgoing.request(PeerWire.message(verb)),
                        verb + " was accepted on the peer session");
                assertNotEquals(PeerException.Code.NOT_FOUND, refused.code(), verb);
            }

            // The session is still usable afterwards, so refusal is not a denial-of-service path.
            var after = pair.repB.replicate(pair.outgoing, 128);
            assertEquals(0, after.downloaded());
            assertEquals("not reachable from the peer port", Files.readString(pair.rootB.resolve("note.txt")));
        }
    }

    @Test
    void afullReceiverDiskRefusesVisiblyKeepsItsHistoryAndResumesTheSameCiphertext() throws Exception {
        try (var pair = new Pair(dir)) {
            // History the receiver already holds, and must still hold after the failure.
            Files.writeString(pair.rootB.resolve("mine.txt"), "the receiver's own committed history");
            pair.captureB();
            Map<String, String> receiverBefore = exactObjects(pair.b);
            assertFalse(receiverBefore.isEmpty());

            Files.writeString(pair.rootA.resolve("note.txt"), "arrives only when there is room");
            pair.captureA();
            Map<String, String> senderObjects = exactObjects(pair.a);

            var receiverStore = pair.b.retainedStore().orElseThrow();
            receiverStore.setByteLimit(receiverStore.usage().retainedBytes());
            pair.connect();

            StorageException full = assertThrows(StorageException.class, () -> {
                for (int i = 0; i < 16; i++) pair.repB.replicate(pair.outgoing, 128);
            });
            assertEquals(FailureKind.QUOTA_EXCEEDED, full.kind());

            // Nothing the receiver already had was evicted to make room, and the
            // undelivered file was not created as a partial or empty placeholder.
            assertEquals(receiverBefore, exactObjects(pair.b));
            assertEquals("the receiver's own committed history", Files.readString(pair.rootB.resolve("mine.txt")));
            assertFalse(Files.exists(pair.rootB.resolve("note.txt")));

            // The sender never records a durable receipt for what was refused.
            assertTrue(new PeerProgress(pair.a)
                    .receipt(
                            pair.identityB.deviceId(),
                            pair.b.retainedStore().orElseThrow().generation().hex(),
                            pair.a.epoch(),
                            roots(pair.a).getFirst())
                    .isEmpty());

            // Room again: the same object IDs and ciphertext arrive, with no fresh capture.
            pair.disconnect();
            pair.reopenA();
            pair.reopenB();
            pair.b.retainedStore().orElseThrow().setByteLimit(Long.MAX_VALUE);
            pair.connect();
            pair.settle();
            assertEquals("arrives only when there is room", Files.readString(pair.rootB.resolve("note.txt")));
            senderObjects.forEach((key, value) ->
                    assertEquals(value, exactObjectsUnchecked(pair.b).get(key)));
        }
    }

    private static Map<String, String> exactObjectsUnchecked(Workspace ws) {
        try {
            return exactObjects(ws);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void checkpointHint(Workspace ws, long sequence) {
        var checkpoint = ws.writer()
                .writeCheckpoint(ws.config().repoId(), ws.epoch(), ws.actor(), sequence, List.of(), List.of(), 0);
        var store = ws.retainedStore().orElseThrow();
        List<RetainedStore.Ref> closure = new ArrayList<>();
        closure.add(store.presence(Workspace.BOOTSTRAP).orElseThrow());
        for (var object : checkpoint.uploadOrder())
            closure.add(store.installExact(
                    new ObjectKey(object.namespace(), object.name()),
                    ws.config().size().b(),
                    Sha256.hex(object.hash()),
                    ReplayableSource.of(object.bytes())));
        ws.state().transaction(tx -> {
            store.advertise(tx, closure.getLast(), closure);
            return null;
        });
        store.acknowledge();
    }

    private static List<History.Entry> heads(Workspace ws) {
        return new History(ws).list(NOTE).stream().filter(History.Entry::head).toList();
    }

    private static List<String> historyIds(Workspace ws) {
        return new History(ws)
                .list(NOTE).stream().map(e -> e.version().id().value()).toList();
    }

    private static List<RetainedStore.Ref> roots(Workspace ws) {
        RetainedStore retained = ws.retainedStore().orElseThrow();
        List<RetainedStore.Ref> result = new ArrayList<>();
        long after = 0;
        Long through = null;
        while (true) {
            var page = retained.inventory(retained.generation(), after, through, 128, 65_536);
            page.entries().forEach(entry -> result.add(entry.root()));
            if (page.done()) return result;
            after = page.next();
            through = page.through();
        }
    }

    private static Map<String, String> exactObjects(Workspace ws) throws IOException {
        Path objects = Config.stateDirectory(ws.root()).resolve("retained/objects");
        Map<String, String> hashes = new TreeMap<>();
        try (var files = Files.walk(objects)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                hashes.put(objects.relativize(file).toString(), Sha256.hex(Sha256.of(Files.readAllBytes(file))));
            }
        }
        return hashes;
    }

    private static Map<String, Object> ref(RetainedStore.Ref ref) {
        return Map.of("namespace", ref.key().namespace(), "name", ref.key().name(), "B", ref.B(), "hash", ref.hash());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(PeerSession session, RetainedStore.Ref root) throws IOException {
        var response = session.request(PeerWire.message("STATUS", "commits", List.of(ref(root))));
        return (Map<String, Object>) ((List<?>) response.get("entries")).getFirst();
    }

    @Test
    void anExcludedPathStaysOnTheOtherPeerAndCatchesUpOnceTheRuleIsRemoved() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "shared");
            Files.createDirectories(pair.rootA.resolve("folder"));
            Files.writeString(pair.rootA.resolve("folder/gone.txt"), "shared too");
            pair.captureA();
            pair.connect();
            pair.settle();

            Files.writeString(pair.rootA.resolve(".syncrignore"), "note.txt\nfolder/\n");
            Files.delete(pair.rootA.resolve("folder/gone.txt"));
            assertEquals("NOTHING_TO_PUBLISH", pair.captureA().state());
            pair.settle();
            assertEquals("shared", Files.readString(pair.rootB.resolve("note.txt")));
            assertEquals("shared too", Files.readString(pair.rootB.resolve("folder/gone.txt")));
            assertFalse(Files.exists(pair.rootB.resolve(".syncrignore")), "each device keeps its own rules");

            Files.writeString(pair.rootB.resolve("note.txt"), "edited on Mini");
            Files.writeString(pair.rootB.resolve("folder/new.txt"), "new on Mini");
            pair.captureB();
            pair.settle();
            assertEquals("shared", Files.readString(pair.rootA.resolve("note.txt")));
            assertFalse(Files.exists(pair.rootA.resolve("folder/new.txt")));
            var progress = new PeerProgress(pair.a);
            assertEquals("APPLIED", progress.application().state(), "an excluded path awaits nothing");
            String token = progress.application().projectionToken();

            Files.delete(pair.rootA.resolve(".syncrignore"));
            progress.reconcile();
            assertEquals("APPLICATION_PENDING", progress.application().state());
            assertNotEquals(token, progress.application().projectionToken());
            pair.settle();
            assertEquals("edited on Mini", Files.readString(pair.rootA.resolve("note.txt")));
            assertEquals("new on Mini", Files.readString(pair.rootA.resolve("folder/new.txt")));
            assertEquals(1, pair.captureA().tombstones(), "the file deleted under the rule, now a visible deletion");
            pair.settle();
            assertFalse(Files.exists(pair.rootB.resolve("folder/gone.txt")));
            assertEquals(historyIds(pair.a), historyIds(pair.b));
            assertEquals(1, heads(pair.a).size());
            assertEquals("APPLIED", new PeerProgress(pair.a).application().state());
            assertEquals("APPLIED", new PeerProgress(pair.b).application().state());
        }
    }

    @Test
    void aRuleRemovedOverAnAbsentFileNeverReusesAnAppliedToken() throws Exception {
        try (var pair = new Pair(dir)) {
            Files.writeString(pair.rootA.resolve("note.txt"), "shared");
            pair.captureA();
            Files.writeString(pair.rootA.resolve(".syncrignore"), "note.txt\n");
            Files.delete(pair.rootA.resolve("note.txt"));
            var progress = new PeerProgress(pair.a);
            progress.reconcile();
            assertEquals("APPLIED", progress.application().state());
            String token = progress.application().projectionToken();
            Files.delete(pair.rootA.resolve(".syncrignore"));
            progress.reconcile();
            assertEquals("APPLICATION_PENDING", progress.application().state());
            assertNotEquals(token, progress.application().projectionToken());
        }
    }

    private static final class Pair implements AutoCloseable {
        final Path base, rootA, rootB;
        final String passphrase;
        final PeerIdentity identityA, identityB;
        final PeerTrustStore trustA, trustB;
        Workspace a, b;
        PeerReplicator repA, repB;
        PeerEndpoint endpointA, endpointB;
        PeerSession accepted, outgoing;
        UnaryOperator<PeerSession.ActiveHandler> handlerA = UnaryOperator.identity();
        UnaryOperator<PeerSession.ActiveHandler> handlerB = UnaryOperator.identity();

        Pair(Path base) throws Exception {
            this(base, false);
        }

        Pair(Path base, boolean rotated) throws Exception {
            this.base = Files.createDirectories(base);
            rootA = base.resolve("air");
            rootB = base.resolve("mini");
            passphrase = rotated ? "current epoch protected local input" : Corpus.PASSPHRASE;
            a = Workspace.initPeer(rootA, Corpus.PASSPHRASE.toCharArray(), Corpus.SIZE);
            if (rotated) {
                Files.writeString(rootA.resolve("note.txt"), "history before the key rotation");
                new Publisher(a).publish(Scanner.HashPolicy.ALL);
                new Members(a)
                        .retire(
                                List.of(io.fginc.syncr.crypto.Identifier.random(
                                        io.fginc.syncr.crypto.RandomSource.secure())),
                                passphrase.toCharArray());
                a.close();
                a = Workspace.openPeer(rootA, passphrase.toCharArray());
            }
            b = Workspace.joinPeer(
                    rootB,
                    passphrase.toCharArray(),
                    a.provider().getBytes(Workspace.bootstrapKey(a.epoch()), Corpus.SIZE.b()),
                    a.fetcher());
            repA = new PeerReplicator(a);
            repB = new PeerReplicator(b);
            identityA = PeerIdentity.create(base.resolve("device-air/identity"));
            identityB = PeerIdentity.create(base.resolve("device-mini/identity"));
            trustA = new PeerTrustStore(base.resolve("device-air"));
            trustB = new PeerTrustStore(base.resolve("device-mini"));
        }

        Publisher.Outcome captureA() throws IOException {
            return new Publisher(a).publish(Scanner.HashPolicy.ALL);
        }

        Publisher.Outcome captureB() throws IOException {
            return new Publisher(b).publish(Scanner.HashPolicy.ALL);
        }

        void connect() throws Exception {
            assertNull(endpointA);
            var repoA = new WorkspacePeerRepository(
                    a, a.retainedStore().orElseThrow().generation());
            var repoB = new WorkspacePeerRepository(
                    b, b.retainedStore().orElseThrow().generation());
            trustA.approve(
                    identityB.deviceId(),
                    repoA.open().repoId(),
                    rootA,
                    repoA.open().actorId(),
                    repoB.open().actorId());
            trustB.approve(
                    identityA.deviceId(),
                    repoB.open().repoId(),
                    rootB,
                    repoB.open().actorId(),
                    repoA.open().actorId());
            endpointA = new PeerEndpoint(identityA, trustA, List.of(repoA));
            endpointB = new PeerEndpoint(identityB, trustB, List.of(repoB));
            endpointA.activeHandler(handlerA.apply(repA.handler()));
            endpointB.activeHandler(handlerB.apply(repB.handler()));
            CompletableFuture<PeerSession> incoming = new CompletableFuture<>();
            endpointA.onAccepted(incoming::complete);
            outgoing = endpointB.connect(
                    endpointA.listen(new InetSocketAddress("127.0.0.1", 0)),
                    identityA.deviceId(),
                    repoA.open().repoId());
            accepted = incoming.get(10, TimeUnit.SECONDS);
            assertTrue(outgoing.authenticated());
        }

        void settle() throws IOException {
            int quiet = 0;
            for (int i = 0; i < 64; i++) {
                PeerReplicator.Report fromA = repB.replicate(outgoing, 128);
                PeerReplicator.Report fromB = repA.replicate(accepted, 128);
                repA.apply();
                repB.apply();
                if (fromA.pending() == 0
                        && fromB.pending() == 0
                        && fromA.inventoryComplete()
                        && fromB.inventoryComplete()
                        && fromA.discovered() == 0
                        && fromB.discovered() == 0
                        && fromA.downloaded() == 0
                        && fromB.downloaded() == 0) {
                    if (++quiet == 2) return;
                } else quiet = 0;
            }
            fail("bounded replication steps did not become quiescent");
        }

        void disconnect() {
            if (outgoing != null) outgoing.close();
            if (accepted != null) accepted.close();
            if (endpointB != null) endpointB.close();
            if (endpointA != null) endpointA.close();
            outgoing = accepted = null;
            endpointA = endpointB = null;
        }

        void reopenA() {
            assertNull(endpointA);
            a.close();
            a = Workspace.openPeer(rootA, passphrase.toCharArray());
            repA = new PeerReplicator(a);
        }

        void reopenB() {
            assertNull(endpointB);
            b.close();
            b = Workspace.openPeer(rootB, passphrase.toCharArray());
            repB = new PeerReplicator(b);
        }

        @Override
        public void close() throws IOException {
            disconnect();
            trustA.close();
            trustB.close();
            a.close();
            b.close();
        }
    }
}
