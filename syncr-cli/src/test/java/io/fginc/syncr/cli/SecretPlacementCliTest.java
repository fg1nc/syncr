package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.fginc.syncr.engine.Roots;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A secret never lies in a synchronized folder, whichever of the two is named first. */
class SecretPlacementCliTest {

    private static final String SECRET = "disposable synthetic passphrase";

    @TempDir
    Path dir;

    private String previousConfig;
    private Path root;
    private Path outside;

    private record Result(int exit, String out, String err) {}

    @BeforeEach
    void isolate() throws IOException {
        previousConfig = System.getProperty("syncr.config");
        System.setProperty("syncr.config", dir.resolve("config").toString());
        root = Files.createDirectory(dir.resolve("root"));
        Files.writeString(root.resolve("document.txt"), "a document");
        outside = Files.writeString(Files.createDirectory(dir.resolve("keys")).resolve("pass"), SECRET);
    }

    @AfterEach
    void restore() {
        if (previousConfig == null) System.clearProperty("syncr.config");
        else System.setProperty("syncr.config", previousConfig);
    }

    private static Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exit = SyncrCli.commandLine()
                .setOut(new PrintWriter(out))
                .setErr(new PrintWriter(err))
                .execute(args);
        return new Result(exit, out.toString(), err.toString());
    }

    private static Result ok(String... args) {
        Result result = run(args);
        assertEquals(Exit.OK, result.exit(), result.err());
        return result;
    }

    private Set<String> tree() throws IOException {
        try (var files = Files.walk(dir)) {
            return files.map(f -> dir.relativize(f).toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    /** Refused with the location named, the secret not, and nothing created or removed. */
    private String refused(Path location, String... args) throws IOException {
        Set<String> before = tree();
        Result result = run(args);
        assertNotEquals(Exit.OK, result.exit(), String.join(" ", args) + "\n" + result.out());
        assertTrue(result.err().contains(location.toString()), result.err());
        assertTrue(result.err().contains("synchronized folder") || result.err().contains("contains the"), result.err());
        assertFalse((result.err() + result.out()).contains(SECRET));
        assertEquals(before, tree(), String.join(" ", args));
        return result.err();
    }

    private String[] init(Path folder, String... more) {
        List<String> args = new ArrayList<>(List.of("init", folder.toString(), "--backend", "filesystem"));
        args.addAll(List.of("--location", dir.resolve("store").toString()));
        args.addAll(List.of(more));
        return args.toArray(String[]::new);
    }

    private Path secretIn(Path folder) throws IOException {
        return Files.writeString(folder.resolve("secret.txt"), SECRET);
    }

    @Test
    void aRefusedPassphraseFileNeverEntersTheHistory() throws IOException {
        Path inside = secretIn(root);
        String message = refused(inside, init(root, "--passphrase-file", inside.toString()));
        assertTrue(message.contains("Move it outside every synchronized folder"), message);

        Path moved = Files.move(inside, dir.resolve("keys/moved"));
        ok(init(root, "--passphrase-file", moved.toString()));
        ok("sync", "--folder", root.toString(), "--passphrase-file", moved.toString());

        // Named after the setup rather than before it: refused before the pass that would publish it.
        Path later = secretIn(root);
        refused(later, "sync", "--folder", root.toString(), "--passphrase-file", later.toString());
        Files.delete(later);
        ok("sync", "--folder", root.toString(), "--passphrase-file", moved.toString());
        Path restored = dir.resolve("restored");
        ok(
                "restore",
                "--folder",
                root.toString(),
                "--passphrase-file",
                moved.toString(),
                "--into",
                restored.toString());
        try (var files = Files.walk(restored)) {
            assertEquals(
                    List.of("document.txt"),
                    files.filter(Files::isRegularFile)
                            .map(f -> f.getFileName().toString())
                            .filter(name -> !name.equals(".syncrignore"))
                            .toList());
        }
    }

    @Test
    void initAndConnectCheckEverySecretTheyAreGiven() throws IOException {
        Path inside = secretIn(root);
        String in = inside.toString();
        String pass = outside.toString();
        refused(inside, init(root, "--passphrase-file", pass, "--credentials-file", in));
        String[] sftp = {"--backend", "sftp", "--location", "sftp://u@127.0.0.1:1/r", "--trust-host-key"};
        for (String[] command : List.of(
                new String[] {"init", root.toString()},
                new String[] {"connect", root.toString(), "--repository", "aaaaaaaaaaaaaaaaaaaaaaaaaa"})) {
            for (String[] secrets : List.of(
                    new String[] {"--passphrase-file", in},
                    new String[] {"--passphrase-file", pass, "--credentials-file", in},
                    new String[] {"--passphrase-file", pass, "--identity", in})) {
                List<String> args = new ArrayList<>(List.of(command));
                args.addAll(List.of(sftp));
                args.addAll(List.of(secrets));
                refused(inside, args.toArray(String[]::new));
            }
        }
    }

    @Test
    void theConfigurationDirectoryIsCheckedToo() throws IOException {
        Path config = root.resolve("not-created/config");
        System.setProperty("syncr.config", config.toString());
        refused(config, init(root, "--passphrase-file", outside.toString()));
        refused(config, "peer", "init", root.toString(), "--passphrase-file", outside.toString());
        refused(
                config,
                "peer",
                "enroll",
                root.toString(),
                "--repository",
                "ab".repeat(16),
                "--object-size",
                "262144",
                "--epoch",
                "1",
                "--bootstrap-hash",
                "cd".repeat(32));
    }

    @Test
    void aLinkHidesNeitherTheSecretNorTheFolder() throws IOException {
        Path alias = dir.resolve("alias");
        try {
            Files.createSymbolicLink(alias, root);
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "symbolic links unavailable");
        }
        Path inside = secretIn(root);
        Path throughAlias = alias.resolve("secret.txt");
        refused(throughAlias, init(root, "--passphrase-file", throughAlias.toString()));
        refused(inside, init(alias, "--passphrase-file", inside.toString()));
    }

    @Test
    void aSecondFolderIsCheckedAgainstTheFirstInBothOrders() throws IOException {
        ok(init(root, "--passphrase-file", outside.toString()));
        Path second = Files.createDirectory(dir.resolve("second"));
        Path inFirst = secretIn(root);
        refused(inFirst, init(second, "--passphrase-file", inFirst.toString()));
        // The new folder is the one that holds the passphrase of the first.
        Path other = Files.writeString(dir.resolve("other"), SECRET);
        String message = refused(outside, init(outside.getParent(), "--passphrase-file", other.toString()));
        assertTrue(message.contains("syncr daemon add " + root), message);
        ok(init(second, "--passphrase-file", outside.toString()));
    }

    @Test
    void registrationPairingAndRotationRefuseASecretInsideTheFolder() throws IOException {
        ok(init(root, "--passphrase-file", outside.toString()));
        Path inside = secretIn(root);
        String in = inside.toString();
        String folder = root.toString();
        String pass = outside.toString();
        refused(inside, "daemon", "add", folder, "--passphrase-file", in);
        refused(inside, "daemon", "add", folder, "--passphrase-file", pass, "--credentials-file", in);
        refused(inside, "repo", "passphrase", "--folder", folder, "--passphrase-file", in);
        refused(
                inside,
                "repo",
                "retire",
                "abc",
                "--folder",
                folder,
                "--passphrase-file",
                pass,
                "--new-passphrase-file",
                in);
        refused(inside, "repo", "recreate", "--folder", folder, "--passphrase-file", pass, "--new-passphrase-file", in);
        refused(inside, "repo", "switch", "--folder", folder, "--passphrase-file", pass, "--new-passphrase-file", in);
        refused(inside, "repo", "rebuild", folder, "--force", "--passphrase-file", in);
        refused(inside, "dropbox", "login", "--app-key", "k", "--credentials-file", in);
        refused(inside, "share", "--folder", folder, "--with-passphrase", "--passphrase-file", in);

        Path peer = Files.createDirectory(dir.resolve("peer"));
        refused(inside, "peer", "init", peer.toString(), "--passphrase-file", in);
        refused(
                inside,
                "peer",
                "join",
                peer.toString(),
                "--address",
                "127.0.0.1:1",
                "--peer-device",
                "ab".repeat(32),
                "--peer-actor",
                "cd".repeat(16),
                "--passphrase-file",
                in);
        refused(
                inside,
                "peer",
                "backend",
                "--folder",
                peer.toString(),
                "--backend",
                "filesystem",
                "--location",
                dir.resolve("store").toString(),
                "--passphrase-file",
                in);
    }

    @Test
    void aFolderRegisteredBeforeTheRuleKeepsWorkingWithAWarning() throws IOException {
        ok(init(root, "--passphrase-file", outside.toString()));
        Path inside = secretIn(root);
        Roots roots = Roots.load(dir.resolve("config"));
        roots.put(new Roots.Entry(root, Optional.of(inside), Optional.empty()));
        roots.save();
        Result sync = ok("sync", "--folder", root.toString(), "--passphrase-file", inside.toString());
        assertTrue(sync.err().contains("WARNING: the passphrase file " + inside), sync.err());
        assertTrue(sync.err().contains("does not remove it"), sync.err());
        assertFalse(sync.err().contains(SECRET), sync.err());
        assertTrue(Files.exists(inside));

        Files.move(inside, dir.resolve("keys/moved"));
        ok(
                "daemon",
                "add",
                root.toString(),
                "--passphrase-file",
                dir.resolve("keys/moved").toString());
        Result quiet = ok(
                "sync",
                "--folder",
                root.toString(),
                "--passphrase-file",
                dir.resolve("keys/moved").toString());
        assertEquals("", quiet.err());
    }
}
