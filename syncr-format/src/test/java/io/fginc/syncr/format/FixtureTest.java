package io.fginc.syncr.format;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.fginc.syncr.model.Version;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * FORMAT.md section 10. Each fixture is regenerated from a fixed seed and
 * compared, object name and SHA-256 by SHA-256, with the committed file under
 * {@code src/test/resources/fixtures/v2}. Any change to the format, the key
 * derivation or the packer changes a hash and fails here.
 *
 * <p>Regenerate with {@code -Dfixtures.write=<dir>} on the test JVM after a
 * deliberate format change, and commit the result with the change.
 */
class FixtureTest {

    private static final int P = Fx.SIZE.payloadCapacity();

    record Case(String name, long seed, int[] sizes, int tombstones) {}

    static List<Case> cases() {
        int[] hundred = new int[100];
        java.util.Arrays.fill(hundred, 2048);
        return List.of(
                new Case("empty-file", 101, new int[] {0}, 0),
                new Case("one-byte", 102, new int[] {1}, 0),
                new Case("p-minus-one", 103, new int[] {P - 1}, 0),
                new Case("p-exact", 104, new int[] {P}, 0),
                new Case("p-plus-one", 105, new int[] {P + 1}, 0),
                new Case("three-p-plus-17", 106, new int[] {3 * P + 17}, 0),
                new Case("packed-hundred-small", 107, hundred, 0),
                new Case("manifest-continuation", 108, new int[] {(Limits.INLINE_MANIFEST_ENTRIES + 3) * P}, 0),
                new Case("changeset-two-levels", 109, new int[0], 6000),
                new Case("mixed-commit", 110, new int[] {500, P + 3, 0}, 2));
    }

    static List<String> generate(Case c) throws IOException {
        Fx fx = new Fx(c.seed());
        List<RepositoryWriter.Entry> entries = new ArrayList<>();
        for (int i = 0; i < c.sizes().length; i++) {
            byte[] bytes = Fx.bytes(c.seed() * 100 + i, c.sizes()[i]);
            Version v = fx.fileVersion("file-" + i, bytes);
            entries.add(RepositoryWriter.Entry.file(v, ByteSource.of(bytes)));
        }
        for (int i = 0; i < c.tombstones(); i++) {
            entries.add(RepositoryWriter.Entry.of(fx.tombstone("gone/" + i)));
        }
        RepositoryWriter.PublishSet set = new RepositoryWriter(fx.sealer, fx.key)
                .write(fx.repoId, 1, fx.actor, 1, Optional.empty(), entries, 1_700_000_000_000L);
        List<String> lines = new ArrayList<>();
        lines.add("case " + c.name() + " seed " + c.seed() + " B " + Fx.SIZE.b());
        lines.add("repo " + fx.repoId + " actor " + fx.actor);
        for (SealedObject o : set.uploadOrder()) {
            lines.add(o.kind() + "\t" + o.namespace() + "/" + o.name() + "\t" + Sha256.hex(o.hash()));
        }
        return lines;
    }

    @TestFactory
    Stream<DynamicTest> fixturesMatchTheCommittedHashes() {
        String writeTo = System.getProperty("fixtures.write");
        return cases().stream()
                .map(c -> DynamicTest.dynamicTest(c.name(), () -> {
                    List<String> generated = generate(c);
                    if (writeTo != null) {
                        Path dir = Path.of(writeTo);
                        Files.createDirectories(dir);
                        Files.write(dir.resolve(c.name() + ".txt"), generated, StandardCharsets.UTF_8);
                        return;
                    }
                    try (InputStream in = FixtureTest.class.getResourceAsStream("/fixtures/v2/" + c.name() + ".txt")) {
                        if (in == null) {
                            throw new AssertionError(
                                    "missing fixture " + c.name() + "; run with -Dfixtures.write=<dir>");
                        }
                        List<String> committed = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                                .lines()
                                .toList();
                        assertEquals(committed, generated, "fixture " + c.name() + " changed");
                    }
                }));
    }
}
