package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.format.ObjectRef;
import io.fginc.syncr.storage.spi.ObjectKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Verify must notice when a presented local file is truncated or missing, not only store objects. */
class VerifierTest {

    @TempDir
    Path dir;

    @Test
    void aMissingRemoteObjectFailsTheFileChecksum() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            assertTrue(new Publisher(ws).publish().published());
            assertTrue(new Verifier(ws).verify().ok());
            io.fginc.syncr.format.FileManifest manifest = new Indexer(ws)
                    .snapshot().manifests().values().stream()
                            .filter(m -> !m.entries().isEmpty())
                            .findFirst()
                            .orElseThrow();
            ObjectRef victim = manifest.entries().getFirst().object();
            ws.provider().delete(new ObjectKey(victim.namespace(), victim.name().encoded()));
            Verifier.Report light = new Verifier(ws).verify();
            assertFalse(light.ok(), light.problems().toString());
            assertTrue(
                    light.problems().stream().anyMatch(p -> p.contains("not present")),
                    light.problems().toString());
            Verifier.Report report = new Verifier(ws).verify(true);
            assertFalse(report.ok(), report.problems().toString());
            assertTrue(
                    report.problems().stream()
                            .anyMatch(
                                    p -> p.contains("missing") || p.contains("does not match") || p.contains("digest")),
                    report.problems().toString());
        }
    }

    @Test
    void aTruncatedLocalFileIsAProblem() throws IOException {
        Path root = dir.resolve("root");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, dir.resolve("provider"))) {
            assertTrue(new Publisher(ws).publish().published());
            assertTrue(new Verifier(ws).verify().ok());
            Files.writeString(root.resolve("hello.txt"), "hel", StandardCharsets.UTF_8);
            Verifier.Report report = new Verifier(ws).verify();
            assertFalse(report.ok(), report.problems().toString());
            assertTrue(
                    report.problems().stream().anyMatch(p -> p.contains("hello.txt") && p.contains("does not match")),
                    report.problems().toString());
        }
    }

    @Test
    void lightVerifyReadsRemoteChecksumWithoutFilePayloads() throws IOException {
        Path root = dir.resolve("root");
        Path location = dir.resolve("provider");
        Corpus.write(root);
        try (Workspace ws = Corpus.init(root, location)) {
            assertTrue(new Publisher(ws).publish().published());
            io.fginc.syncr.model.Version hello =
                    new Indexer(ws).snapshot().presented().get(new io.fginc.syncr.model.RepositoryPath("hello.txt"));
            ObjectRef data = new Indexer(ws)
                    .snapshot()
                    .manifests()
                    .get(hello.id())
                    .entries()
                    .getFirst()
                    .object();
            ws.provider().delete(new ObjectKey(data.namespace(), data.name().encoded()));
            Verifier.Report light = new Verifier(ws).verify();
            assertFalse(light.ok(), light.problems().toString());
            assertTrue(
                    light.problems().stream().anyMatch(p -> p.contains("not present")),
                    light.problems().toString());
            assertFalse(new Verifier(ws).verify(true).ok(), "full verify downloads the missing payload");
        }
    }
}
