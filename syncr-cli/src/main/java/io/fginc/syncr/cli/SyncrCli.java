package io.fginc.syncr.cli;

import io.fginc.syncr.about.About;
import io.fginc.syncr.engine.FolderAction;
import io.fginc.syncr.engine.SecretPlacement;
import io.fginc.syncr.engine.StorePlacement;
import java.nio.file.Path;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** Entry point and command tree. See the README's "Planned experience". */
@Command(
        name = "syncr",
        mixinStandardHelpOptions = true,
        versionProvider = SyncrCli.Version.class,
        description = "Continuous, bidirectional folder synchronization through untrusted storage.",
        subcommands = {
            Inspect.class,
            SyncrCli.Init.class,
            SyncrCli.Connect.class,
            SyncrCli.Share.class,
            SyncrCli.Sync.class,
            SyncrCli.Conflicts.class,
            SyncrCli.Daemon.class,
            SyncrCli.Status.class,
            SyncrCli.Ui.class,
            TrayLauncher.class,
            SyncrCli.Dropbox.class,
            SyncrCli.Verify.class,
            SyncrCli.Repair.class,
            SyncrCli.History.class,
            SyncrCli.Restore.class,
            Repo.class,
            SyncrCli.Peer.class,
            CommandLine.HelpCommand.class
        })
public final class SyncrCli implements Runnable {

    @Spec
    CommandSpec spec;

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }

    /** The configured parser, shared by {@link #main} and the tests. */
    public static CommandLine commandLine() {
        io.fginc.syncr.storage.spi.Providers.install(StorageRegistry.INSTANCE);
        return new CommandLine(new SyncrCli())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .setExecutionExceptionHandler((ex, cmd, parseResult) -> {
                    if (ex instanceof io.fginc.syncr.state.h2.StateException.RootAlreadyOwned) {
                        cmd.getErr()
                                .println(cmd.getCommandName() + ": " + ex.getMessage()
                                        + " (a 'sync --watch' or a daemon on this folder? stop it, or wait for it)");
                        cmd.getErr().flush();
                        return Exit.FAILURE;
                    }
                    if (ex instanceof io.fginc.syncr.engine.EngineException
                            || ex instanceof io.fginc.syncr.crypto.FormatException
                            || ex instanceof io.fginc.syncr.storage.spi.StorageException
                            || ex instanceof io.fginc.syncr.state.h2.StateException
                            || ex instanceof IllegalStateException
                            || ex instanceof java.io.IOException) {
                        cmd.getErr().println(cmd.getCommandName() + ": " + ex.getMessage());
                        cmd.getErr().flush();
                        return Exit.FAILURE;
                    }
                    throw ex;
                });
    }

    @Override
    public void run() {
        throw new CommandLine.ParameterException(spec.commandLine(), "Missing required subcommand");
    }

    static final class Version implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            // The desktop apps and the packaging scripts read this first line.
            return About.lines("syncr " + About.version() + (About.nativeImage() ? " [native]" : " [jvm]"));
        }
    }

    /** Shared by every command that opens a repository. */
    static final class RepositoryOptions {
        @Option(names = "--folder", description = "Managed root; defaults to the enclosing syncr folder.")
        Path folder;

        @Option(
                names = "--passphrase-file",
                paramLabel = "<file>",
                description = "Read the passphrase from a file instead of prompting.")
        Path passphraseFile;

        @Option(
                names = "--credentials-file",
                paramLabel = "<file>",
                description = "Provider credentials as properties (sftp: password, keyPassphrase); never persisted.")
        Path credentialsFile;

        @Mixin
        NoSecretArguments secrets;

        Path root() {
            return FolderContext.root(folder);
        }

        String file(String path) {
            return folder == null && path != null ? FolderContext.relative(root(), Path.of("."), path) : path;
        }

        int execute(CommandSpec spec, FolderAction action, String... args) throws java.io.IOException {
            var hosted = hosted(spec, action, args);
            if (hosted.isPresent()) return hosted.getAsInt();
            try (var ws = open()) {
                return action.run(ws, spec.commandLine().getOut(), args) ? Exit.OK : Exit.FAILURE;
            }
        }

        java.util.OptionalInt hosted(CommandSpec spec, FolderAction action, String... args) throws java.io.IOException {
            if (secrets.rejected()) {
                spec.commandLine().getErr().println(NoSecretArguments.MESSAGE);
                return java.util.OptionalInt.of(Exit.USAGE);
            }
            Path selected = root();
            var client = io.fginc.syncr.engine.Daemon.connect(Daemon.configDir());
            if (client.isEmpty()) {
                if (Daemon.Stop.running().isPresent())
                    throw new java.io.IOException("daemon is busy or closing, try again later");
                return unhosted(spec, selected);
            }
            var reply = client.get().call(action.request(selected, args));
            if (reply.equals(java.util.List.of("OK unhosted"))) return unhosted(spec, selected);
            if (reply.size() != 2
                    || !java.util.Set.of("OK success", "OK failure").contains(reply.getFirst()))
                throw new java.io.IOException("incomplete daemon response, check status before retrying");
            spec.commandLine().getOut().print(FolderAction.decode(reply.getLast()));
            spec.commandLine().getOut().flush();
            return java.util.OptionalInt.of(reply.getFirst().equals("OK success") ? Exit.OK : Exit.FAILURE);
        }

        /** This process does the work, so it also gives the warnings a daemon would. */
        private static java.util.OptionalInt unhosted(CommandSpec spec, Path root) throws java.io.IOException {
            SecretPlacement.warnings(Daemon.configDir(), root)
                    .forEach(spec.commandLine().getErr()::println);
            StorePlacement.warnings(Daemon.configDir(), root)
                    .forEach(spec.commandLine().getErr()::println);
            return java.util.OptionalInt.empty();
        }

        io.fginc.syncr.engine.Workspace open() throws java.io.IOException {
            return io.fginc.syncr.engine.Workspace.open(
                    root(),
                    Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase"),
                    io.fginc.syncr.storage.spi.Providers.discover(),
                    Backends.credentials(credentialsFile));
        }
    }

    @Command(name = "init", description = "Create a new encrypted repository for a folder.")
    static final class Init implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<folder>", description = "Local folder to synchronize.")
        Path folder;

        @Option(
                names = "--backend",
                converter = Backends.Names.class,
                completionCandidates = Backends.Names.class,
                required = true,
                description = "Storage backend: ${COMPLETION-CANDIDATES}.")
        String backend;

        @Option(
                names = "--prompt",
                description =
                        "Ask for provider settings interactively instead of --location. Entered credentials are saved privately for the daemon.")
        boolean prompt;

        @Option(
                names = "--location",
                paramLabel = "<location>",
                description =
                        "Where the backend stores the repository (a directory, or sftp://user@host[:port]/path); a random subfolder is created beneath it.")
        String location;

        @Option(
                names = "--passphrase-file",
                paramLabel = "<file>",
                description = "Read the passphrase from a file instead of prompting.")
        Path passphraseFile;

        @Option(
                names = "--identity",
                paramLabel = "<key file>",
                description =
                        "sftp: private key to authenticate with; without it the usual ~/.ssh/id_* keys are tried.")
        Path identity;

        @Option(
                names = "--known-hosts",
                paramLabel = "<file>",
                description =
                        "sftp: known-hosts file holding the server's host key (default ~/.ssh/known_hosts); webdav/ftps: a PKCS12/JKS trust store for a private CA.")
        Path knownHosts;

        @Option(
                names = "--credentials-file",
                paramLabel = "<file>",
                description = "Provider credentials as properties (sftp: password, keyPassphrase); never persisted.")
        Path credentialsFile;

        @Option(
                names = "--object-size",
                paramLabel = "<bytes>",
                description = "B, fixed for the repository; default 1 MiB.")
        int objectSize = io.fginc.syncr.crypto.WireSize.DEFAULT;

        @Option(
                names = "--trust-host-key",
                description =
                        "sftp: accept the server's host key without asking, for an unattended run; a server already recorded with a different key is still refused.")
        boolean trustHostKey;

        @Option(
                names = "--allow-insecure-ftp",
                description = "Allow legacy plain FTP for this setup. The password travels in clear text.")
        boolean allowInsecureFtp;

        @Mixin
        NoSecretArguments secrets;

        @Override
        public Integer call() throws java.io.IOException {
            java.io.PrintWriter err = spec.commandLine().getErr();
            if (secrets.rejected()) {
                err.println("syncr init: " + NoSecretArguments.MESSAGE);
                return Exit.USAGE;
            }
            if (location == null && !prompt) {
                err.println("syncr init: --location is required: " + Backends.locationHelp(backend));
                return Exit.USAGE;
            }
            io.fginc.syncr.engine.Roots.load(Daemon.configDir());
            ProviderPrompt setup = new ProviderPrompt();
            Backends.Target target;
            try {
                target = prompt
                        ? setup.ask(backend, location, identity, knownHosts, credentialsFile, allowInsecureFtp)
                        : Backends.target(backend, location, identity, knownHosts, credentialsFile);
                target = Backends.requireTransportConsent(target, allowInsecureFtp);
            } catch (IllegalArgumentException e) {
                err.println("syncr init: " + e.getMessage());
                return Exit.USAGE;
            }
            Backends.requirePlacement(folder, target, java.util.Optional.empty(), passphraseFile, credentialsFile);
            java.util.Optional<Integer> untrusted = Trust.settle(spec, "syncr init", target, trustHostKey);
            if (untrusted.isPresent()) {
                return untrusted.get();
            }
            char[] passphrase =
                    Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "New repository passphrase");
            try (io.fginc.syncr.engine.Workspace ws = io.fginc.syncr.engine.Workspace.init(
                    folder.toAbsolutePath().normalize(),
                    target.providerId(),
                    target.config(),
                    passphrase,
                    new io.fginc.syncr.crypto.WireSize(objectSize),
                    io.fginc.syncr.storage.spi.Providers.discover(),
                    target.credentials())) {
                spec.commandLine()
                        .getOut()
                        .printf(
                                "initialized repository %s for %s (B = %d, actor %s)%n",
                                ws.config().repoId(),
                                ws.root(),
                                ws.config().size().b(),
                                ws.actor());
                spec.commandLine()
                        .getOut()
                        .printf("keep the passphrase safe: without it the repository cannot be read%n");
                Daemon.register(ws.root(), passphraseFile, setup.save(credentialsFile));
                spec.commandLine().getOut().printf("registered for the daemon (syncr daemon start)%n");
                Ignores.report(
                        spec.commandLine().getOut(),
                        ws.root(),
                        io.fginc.syncr.filesystem.IgnoreDefaults.writeIfAbsent(ws.root()));
            }
            Daemon.attachRegistered(spec, folder, passphraseFile);
            return Exit.OK;
        }
    }

    @Command(
            name = "share",
            description = "Print an invite for this folder's repository, so a second device can join it.")
    static final class Share implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(
                names = "--folder",
                paramLabel = "<folder>",
                description = "Managed root; defaults to the enclosing syncr folder.")
        Path folder;

        @Option(
                names = "--with-passphrase",
                description = "Include the passphrase, making the invite sufficient on its own "
                        + "and equivalent to handing over the repository.")
        boolean withPassphrase;

        @Option(names = "--passphrase-file", paramLabel = "<file>", description = "Read the passphrase from a file.")
        Path passphraseFile;

        @Option(names = "--qr", description = "Also draw the invite as a QR code for a camera.")
        boolean qr;

        @Override
        public Integer call() throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            java.io.PrintWriter err = spec.commandLine().getErr();
            // Argument problems are answered before the folder is touched, so a mistyped
            // command says what is wrong with the command rather than with the folder.
            if (withPassphrase && io.fginc.syncr.engine.PassphraseFiles.keychain(passphraseFile)) {
                err.println("syncr share: a Keychain item cannot be embedded in an invite");
                return Exit.USAGE;
            }
            if (withPassphrase && passphraseFile == null) {
                err.println("syncr share: --with-passphrase needs --passphrase-file");
                return Exit.USAGE;
            }
            io.fginc.syncr.engine.Config config;
            try {
                config = io.fginc.syncr.engine.Config.loadConfigurationOnly(FolderContext.root(folder));
            } catch (RuntimeException notARoot) {
                err.println("syncr share: " + folder + " is not a syncr folder");
                return Exit.USAGE;
            }
            java.util.Optional<String> passphrase = withPassphrase
                    ? java.util.Optional.of(
                            new String(Passphrase.read(java.util.Optional.of(passphraseFile), "Repository passphrase")))
                    : java.util.Optional.empty();
            io.fginc.syncr.engine.Invite invite;
            try {
                invite = io.fginc.syncr.engine.Invite.of(config, passphrase);
            } catch (IllegalArgumentException refused) {
                err.println("syncr share: " + refused.getMessage());
                return Exit.USAGE;
            }
            String encoded = invite.encode();
            out.println(encoded);
            if (qr) {
                out.println();
                try {
                    out.print(io.fginc.syncr.engine.QrCode.render(
                            encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    out.println("Scan on a light background; a dark terminal shows it inverted.");
                } catch (IllegalArgumentException tooLong) {
                    err.println("syncr share: " + tooLong.getMessage() + "; use the value above instead");
                }
            }
            out.println();
            out.println("On the other device:  syncr connect <folder> --invite <the value above>");
            if (invite.carriesPassphrase()) {
                out.println("This invite contains the passphrase. Anyone who reads it has the repository,");
                out.println("it cannot be revoked, and it does not expire. Send it as you would the passphrase.");
            } else {
                out.println("This invite does not contain the passphrase; the other device will ask for it.");
                out.println("Backend credentials are not included either: that device signs in to "
                        + config.providerId() + " itself.");
            }
            return Exit.OK;
        }
    }

    @Command(
            name = "connect",
            description = "Join an existing repository from another folder, using its id and passphrase.")
    static final class Connect implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<folder>")
        Path folder;

        @Option(
                names = "--invite",
                paramLabel = "<code>",
                description = "Invite printed by `syncr share`; supplies backend, location and repository.")
        String invite;

        @Option(
                names = "--backend",
                converter = Backends.Names.class,
                completionCandidates = Backends.Names.class,
                description = "Storage backend: ${COMPLETION-CANDIDATES}.")
        String backend;

        @Option(
                names = "--prompt",
                description =
                        "Ask for provider settings interactively instead of --location. Entered credentials are saved privately for the daemon.")
        boolean prompt;

        @Option(
                names = "--location",
                paramLabel = "<location>",
                description = "The location given at init; the repository id selects the subfolder.")
        String location;

        @Option(names = "--repository", paramLabel = "<id>", description = "Repository id printed by init.")
        String repository;

        @Option(names = "--passphrase-file", paramLabel = "<file>")
        Path passphraseFile;

        @Option(
                names = "--identity",
                paramLabel = "<key file>",
                description =
                        "sftp: private key to authenticate with; without it the usual ~/.ssh/id_* keys are tried.")
        Path identity;

        @Option(
                names = "--known-hosts",
                paramLabel = "<file>",
                description =
                        "sftp: known-hosts file holding the server's host key (default ~/.ssh/known_hosts); webdav/ftps: a PKCS12/JKS trust store for a private CA.")
        Path knownHosts;

        @Option(
                names = "--credentials-file",
                paramLabel = "<file>",
                description = "Provider credentials as properties (sftp: password, keyPassphrase); never persisted.")
        Path credentialsFile;

        @Option(
                names = "--trust-host-key",
                description =
                        "sftp: accept the server's host key without asking, for an unattended run; a server already recorded with a different key is still refused.")
        boolean trustHostKey;

        @Option(
                names = "--allow-insecure-ftp",
                description = "Allow legacy plain FTP for this setup. The password travels in clear text.")
        boolean allowInsecureFtp;

        @Mixin
        NoSecretArguments secrets;

        @Override
        public Integer call() throws java.io.IOException {
            java.io.PrintWriter err = spec.commandLine().getErr();
            if (secrets.rejected()) {
                err.println("syncr connect: " + NoSecretArguments.MESSAGE);
                return Exit.USAGE;
            }
            io.fginc.syncr.engine.Invite shared = null;
            if (invite != null) {
                if (prompt || backend != null || location != null || repository != null) {
                    err.println(
                            "syncr connect: --invite already carries the backend, location and repository and cannot be combined with --prompt");
                    return Exit.USAGE;
                }
                try {
                    shared = io.fginc.syncr.engine.Invite.decode(invite);
                } catch (IllegalArgumentException refused) {
                    err.println("syncr connect: " + refused.getMessage());
                    return Exit.USAGE;
                }
                repository = shared.repoId();
            } else {
                if (backend == null || repository == null) {
                    err.println("syncr connect: give --invite, or both --backend and --repository");
                    return Exit.USAGE;
                }
                if (location == null && !prompt) {
                    err.println("syncr connect: --location is required: " + Backends.locationHelp(backend));
                    return Exit.USAGE;
                }
            }
            io.fginc.syncr.engine.Roots.load(Daemon.configDir());
            ProviderPrompt setup = new ProviderPrompt();
            Backends.Target target;
            try {
                target = shared != null
                        ? Backends.fromInvite(shared, identity, knownHosts, credentialsFile)
                        : prompt
                                ? setup.ask(backend, location, identity, knownHosts, credentialsFile, allowInsecureFtp)
                                : Backends.target(backend, location, identity, knownHosts, credentialsFile);
                target = Backends.requireTransportConsent(target, allowInsecureFtp);
            } catch (IllegalArgumentException e) {
                err.println("syncr connect: " + e.getMessage());
                return Exit.USAGE;
            }
            Backends.requirePlacement(
                    folder,
                    target,
                    java.util.Optional.of(io.fginc.syncr.crypto.Identifier.parse(repository)),
                    passphraseFile,
                    credentialsFile);
            java.util.Optional<Integer> untrusted = Trust.settle(spec, "syncr connect", target, trustHostKey);
            if (untrusted.isPresent()) {
                return untrusted.get();
            }
            // An explicit --passphrase-file wins, so an invite that carries one can still be
            // overridden rather than forcing the operator to edit the code.
            char[] passphrase = passphraseFile == null && shared != null && shared.carriesPassphrase()
                    ? shared.passphrase().orElseThrow().toCharArray()
                    : Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase");
            try (io.fginc.syncr.engine.Workspace ws = io.fginc.syncr.engine.Workspace.connect(
                    folder.toAbsolutePath().normalize(),
                    target.providerId(),
                    target.config(),
                    io.fginc.syncr.crypto.Identifier.parse(repository),
                    passphrase,
                    io.fginc.syncr.storage.spi.Providers.discover(),
                    target.credentials())) {
                spec.commandLine()
                        .getOut()
                        .printf(
                                "connected %s to repository %s as actor %s%n",
                                ws.root(), ws.config().repoId(), ws.actor());
                Daemon.register(ws.root(), passphraseFile, setup.save(credentialsFile));
                spec.commandLine().getOut().printf("registered for the daemon (syncr daemon start)%n");
                Ignores.report(
                        spec.commandLine().getOut(),
                        ws.root(),
                        io.fginc.syncr.filesystem.IgnoreDefaults.writeIfAbsent(ws.root()));
            }
            Daemon.attachRegistered(spec, folder, passphraseFile);
            return Exit.OK;
        }
    }

    @Command(
            name = "sync",
            description = "Discover other clients' commits, apply them to the folder, then publish local changes.")
    static final class Sync implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--watch",
                description =
                        "After syncing, keep running: publish local changes as the folder changes (watcher plus periodic scans) until interrupted. Remote changes still need another sync until SYN-018.")
        boolean watch;

        @Override
        public Integer call() throws java.io.IOException {
            if (repository.secrets.rejected()) {
                spec.commandLine().getErr().println("syncr sync: " + NoSecretArguments.MESSAGE);
                return Exit.USAGE;
            }
            var hosted = repository.hosted(spec, watch ? FolderAction.WATCH : FolderAction.SYNC);
            if (hosted.isPresent()) return hosted.getAsInt();
            try (io.fginc.syncr.engine.Workspace ws = repository.open()) {
                if (watch && io.fginc.syncr.engine.Pause.recorded(ws.root())) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr sync: " + ws.root() + " is paused, so --watch would publish nothing;"
                                    + " start the daemon and run 'syncr daemon resume --folder " + ws.root()
                                    + "', or sync once without --watch");
                    return Exit.FAILURE;
                }
                var pass = io.fginc.syncr.engine.ManualSync.run(ws, Daemon.configDir());
                var result = pass.result();
                var poll = result.discovery();
                if (poll.indexed() + poll.pending() + poll.invalid() > 0) {
                    spec.commandLine()
                            .getOut()
                            .printf(
                                    "discovered: %d commits indexed, %d pending, %d refused%n",
                                    poll.indexed(), poll.pending(), poll.invalid());
                    poll.notes().forEach(n -> spec.commandLine().getOut().println("  ! " + n));
                }
                var applied = pass.firstApply();
                if (applied.applied() + applied.deleted() + applied.directories() + applied.localChanges() > 0) {
                    spec.commandLine()
                            .getOut()
                            .printf(
                                    "applied: %d files, %d deletions, %d directories, %d kept local changes%n",
                                    applied.applied(),
                                    applied.deleted(),
                                    applied.directories(),
                                    applied.localChanges());
                    applied.notes().forEach(n -> spec.commandLine().getOut().println("  ! " + n));
                }
                var o = result.publication();
                spec.commandLine()
                        .getOut()
                        .printf(
                                "%s: commit %s, %d files, %d directories, %d deletions%n",
                                o.state(),
                                o.seq().map(String::valueOf).orElse("-"),
                                o.files(),
                                o.directories(),
                                o.tombstones());
                o.notes().forEach(n -> spec.commandLine().getOut().println("  ! " + n));
                // A folder with two destinations is not synchronized until the backend has it too.
                var deliveryResult = result.backend();
                deliveryResult.ifPresent(backend -> {
                    spec.commandLine()
                            .getOut()
                            .printf(
                                    "backend: %s%n",
                                    backend.complete()
                                            ? "up to date (" + backend.delivered() + " commits published)"
                                            : backend.pending() + " commits still owed (" + backend.detail() + ")");
                });
                pass.notes().forEach(n -> spec.commandLine().getOut().println("  ! " + n));
                if (!result.complete()) {
                    spec.commandLine().getOut().println("sync incomplete: " + result.detail());
                    if (!watch || result.state() != io.fginc.syncr.engine.SyncResult.State.PARTIAL) return Exit.FAILURE;
                }
                return watch ? watch(ws) : Exit.OK;
            }
        }

        /** Publishes as the folder changes until the process is interrupted; status lines go to stdout. */
        private Integer watch(io.fginc.syncr.engine.Workspace ws) throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            java.util.concurrent.CountDownLatch stop = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
            // Ctrl-C: let the main thread close the watcher and the state store before the JVM halts,
            // so the next command on this folder does not find the state still owned.
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop.countDown();
                try {
                    closed.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            io.fginc.syncr.engine.LocalSync.Listener listener = new io.fginc.syncr.engine.LocalSync.Listener() {
                @Override
                public void published(io.fginc.syncr.engine.Publisher.Outcome o) {
                    out.printf(
                            "%s: commit %s, %d files, %d directories, %d deletions%n",
                            o.state(),
                            o.seq().map(String::valueOf).orElse("-"),
                            o.files(),
                            o.directories(),
                            o.tombstones());
                    out.flush();
                }

                @Override
                public void note(String note) {
                    out.println("  ! " + note);
                    out.flush();
                }
            };
            try (io.fginc.syncr.engine.LocalSync local = io.fginc.syncr.engine.LocalSync.start(
                    ws, io.fginc.syncr.engine.LocalSync.Settings.defaults(), listener)) {
                io.fginc.syncr.engine.LocalSync.Status status = local.status();
                out.printf(
                        "watching %s (%s, %d directories); press Ctrl-C to stop%n",
                        ws.root(), status.watcher().mode(), status.watcher().directories());
                out.flush();
                stop.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                ws.close();
                closed.countDown();
            }
            return Exit.OK;
        }
    }

    @Command(
            name = "conflicts",
            description = "Inspect and resolve conflicting versions.",
            subcommands = {Conflicts.List.class, Conflicts.Resolve.class, Conflicts.Discard.class})
    static final class Conflicts implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            throw new CommandLine.ParameterException(
                    spec.commandLine(), "Missing required subcommand: list, resolve or discard");
        }

        @Command(name = "list", description = "List paths with more than one current version and where each lives.")
        static final class List implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Mixin
            RepositoryOptions repository;

            @Override
            public Integer call() throws java.io.IOException {
                return repository.execute(spec, FolderAction.CONFLICTS);
            }
        }

        @Command(
                name = "resolve",
                description =
                        "Publish a resolution that keeps one version and supersedes every other current version of the path.")
        static final class Resolve implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Mixin
            RepositoryOptions repository;

            @Parameters(
                    index = "0",
                    paramLabel = "<path>",
                    description = "Repository path as shown by 'conflicts list'.")
            String path;

            @Option(
                    names = "--keep",
                    required = true,
                    paramLabel = "<version-id>",
                    description = "The version whose content (or deletion) wins.")
            String keep;

            @Override
            public Integer call() throws java.io.IOException {
                return repository.execute(spec, FolderAction.RESOLVE, repository.file(path), keep);
            }
        }

        @Command(
                name = "discard",
                description =
                        "Keep the version at the path and supersede the other current versions; their bytes stay in history.")
        static final class Discard implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Mixin
            RepositoryOptions repository;

            @Parameters(index = "0", paramLabel = "<path>")
            String path;

            @Override
            public Integer call() throws java.io.IOException {
                return repository.execute(spec, FolderAction.DISCARD, repository.file(path));
            }
        }
    }

    @Command(
            name = "peer",
            aliases = {"p2p"},
            description = "Configure direct, authenticated LAN/VPN synchronization.",
            subcommands = {
                Peer.Identity.class,
                Peer.Init.class,
                Peer.Share.class,
                Peer.Accept.class,
                Peer.Pending.class,
                Peer.Confirm.class,
                Peer.Introduce.class,
                Peer.Enroll.class,
                Peer.Join.class,
                Peer.Listen.class,
                Peer.Discover.class,
                Peer.Browse.class,
                Peer.Offer.class,
                Peer.Offers.class,
                Peer.Revoke.class,
                Peer.Add.class,
                Peer.Remove.class,
                Peer.Status.class,
                Peer.Relay.class,
                Peer.Attach.class
            })
    static final class Peer implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            throw new CommandLine.ParameterException(
                    spec.commandLine(),
                    "Missing required subcommand: identity, init, enroll, join, listen, add, remove, status, relay or backend");
        }

        private static java.nio.file.Path configDir() {
            return io.fginc.syncr.engine.Roots.configDirectory();
        }

        private static io.fginc.syncr.engine.peer.PeerIdentity identity() throws java.io.IOException {
            java.nio.file.Path file = io.fginc.syncr.engine.PeerConfiguration.identityFile(configDir());
            try {
                if (java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    return io.fginc.syncr.engine.peer.PeerIdentity.load(file);
                }
                return io.fginc.syncr.engine.peer.PeerIdentity.create(file);
            } catch (java.security.GeneralSecurityException e) {
                throw new java.io.IOException("cannot create or load the P2P device identity", e);
            }
        }

        private static Address address(String value) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("--address is required");
            String host;
            String port;
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0 || close + 2 > value.length() || value.charAt(close + 1) != ':') {
                    throw new IllegalArgumentException("address must be host:port or [ipv6]:port");
                }
                host = value.substring(1, close);
                port = value.substring(close + 2);
            } else {
                int colon = value.lastIndexOf(':');
                if (colon <= 0 || colon == value.length() - 1 || value.indexOf(':') != colon) {
                    throw new IllegalArgumentException("address must be host:port or [ipv6]:port");
                }
                host = value.substring(0, colon);
                port = value.substring(colon + 1);
            }
            try {
                int number = Integer.parseInt(port);
                if (host.isBlank() || number < 1 || number > 65_535) throw new NumberFormatException();
                return new Address(host, number);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("address must contain a port from 1 to 65535");
            }
        }

        /** True when this user has a daemon up, which is the one that holds the P2P runtime. */
        private static boolean daemonIsRunning() throws java.io.IOException {
            return io.fginc.syncr.engine.Daemon.connect(configDir()).isPresent();
        }

        /** A file for the control channel: an absolute path, or nothing when the caller named none. */
        private static String absolute(java.nio.file.Path file) {
            return file == null ? "" : file.toAbsolutePath().normalize().toString();
        }

        private static LocalInfo localInfo(java.nio.file.Path root, java.nio.file.Path passphraseFile)
                throws java.io.IOException {
            java.nio.file.Path normalized = root.toAbsolutePath().normalize();
            if (io.fginc.syncr.engine.Config.exists(normalized)) {
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "P2P repository passphrase");
                try (io.fginc.syncr.engine.Workspace ws = io.fginc.syncr.engine.Workspace.open(
                        normalized, passphrase, io.fginc.syncr.storage.spi.Providers.discover())) {
                    if (ws.retainedStore().isEmpty()) {
                        throw new io.fginc.syncr.engine.EngineException(
                                normalized + " is a backend root; P2P conversion is not supported");
                    }
                    return new LocalInfo(
                            ws.config().repoId().hex(),
                            ws.actor().hex(),
                            ws.config().size().b());
                }
            }
            java.nio.file.Path enrollment =
                    io.fginc.syncr.engine.Config.stateDirectory(normalized).resolve("peer-enrollment.json");
            if (java.nio.file.Files.isRegularFile(enrollment, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                var descriptor = io.fginc.syncr.engine.peer.PeerEnrollment.load(normalized)
                        .open();
                return new LocalInfo(descriptor.repoId(), descriptor.actorId(), descriptor.B());
            }
            throw new io.fginc.syncr.engine.EngineException(
                    normalized + " is neither a P2P root nor a prepared P2P enrollment");
        }

        private static String jsonQuote(String value) {
            StringBuilder json = new StringBuilder("\"");
            for (char c : value.toCharArray()) {
                switch (c) {
                    case '"' -> json.append("\\\"");
                    case '\\' -> json.append("\\\\");
                    case '\n' -> json.append("\\n");
                    case '\r' -> json.append("\\r");
                    case '\t' -> json.append("\\t");
                    default -> {
                        if (c < 0x20) json.append(String.format("\\u%04x", (int) c));
                        else json.append(c);
                    }
                }
            }
            return json.append('"').toString();
        }

        private static void approve(
                io.fginc.syncr.engine.peer.PeerTrustStore trust,
                String device,
                String repo,
                java.nio.file.Path root,
                String localActor,
                String peerActor)
                throws java.io.IOException {
            trust.grant(device, repo).ifPresent(previous -> {
                if (!previous.localActor().equals(localActor)) {
                    try {
                        trust.rebindLocalActor(repo, root, localActor);
                    } catch (java.io.IOException e) {
                        throw new io.fginc.syncr.engine.EngineException(e.getMessage(), e);
                    }
                }
            });
            trust.approve(device, repo, root, localActor, peerActor);
        }

        private record Address(String host, int port) {}

        private record LocalInfo(String repoId, String actorId, int objectSize) {}

        @Command(name = "identity", description = "Create or display this installation's device fingerprint.")
        static final class Identity implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                var identity = Peer.identity();
                spec.commandLine()
                        .getOut()
                        .printf(
                                "device %s%nidentity %s%n",
                                identity.deviceId(), io.fginc.syncr.engine.PeerConfiguration.identityFile(configDir()));
                return Exit.OK;
            }
        }

        @Command(name = "init", description = "Create a standalone retained P2P repository for a folder.")
        static final class Init implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Option(names = "--object-size", paramLabel = "<bytes>", description = "Fixed wire size; default 1 MiB.")
            int objectSize = io.fginc.syncr.crypto.WireSize.DEFAULT;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                if (secrets.rejected()) {
                    spec.commandLine().getErr().println("syncr peer init: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                SecretPlacement.requireOutside(configDir(), folder, SecretPlacement.named(passphraseFile, null));
                StorePlacement.requireApart(configDir(), folder);
                var identity = Peer.identity();
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "New P2P repository passphrase");
                java.nio.file.Path created;
                try (var ws = io.fginc.syncr.engine.Workspace.initPeer(
                        folder.toAbsolutePath().normalize(),
                        passphrase,
                        new io.fginc.syncr.crypto.WireSize(objectSize))) {
                    var open = new io.fginc.syncr.engine.WorkspacePeerRepository(
                                    ws, ws.retainedStore().orElseThrow().generation())
                            .open();
                    spec.commandLine()
                            .getOut()
                            .printf(
                                    "initialized P2P repository %s for %s%nrepo=%s B=%d epoch=%d actor=%s bootstrap=%s%n",
                                    ws.root(),
                                    ws.root(),
                                    open.repoId(),
                                    open.B(),
                                    open.epoch(),
                                    open.actorId(),
                                    open.bootstrapHash());
                    spec.commandLine().getOut().printf("device=%s%n", identity.deviceId());
                    spec.commandLine()
                            .getOut()
                            .println(
                                    "share repo, B, epoch, bootstrap, actor and device fingerprints through a trusted channel");
                    Daemon.register(ws.root(), passphraseFile, null);
                    created = ws.root();
                }
                // Registering a folder a running daemon has not been told about would leave the
                // new repository sitting there until somebody restarted it, so it is asked to host
                // it now. It can only do that if it can read the passphrase again at every start.
                if (daemonIsRunning()) {
                    if (passphraseFile == null) {
                        spec.commandLine()
                                .getOut()
                                .println("registered; the running daemon hosts it once this folder has a"
                                        + " --passphrase-file it can reopen (syncr daemon add)");
                        return Exit.OK;
                    }
                    return relay(spec, "peer init", "add " + created);
                }
                return Exit.OK;
            }
        }

        @Command(
                name = "share",
                description = "Print an invite for this P2P folder, so a second device can enroll from one value.")
        static final class Share implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Option(
                    names = "--address",
                    paramLabel = "<host:port>",
                    description = "Override the saved listener address.")
            String address;

            @Option(names = "--qr", description = "Also draw the invite as a QR code for a camera.")
            boolean qr;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (secrets.rejected()) {
                    err.println("syncr peer share: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                // A running daemon already has the repository open, so it builds the invite
                // without a passphrase. This is the same verb the web interface calls.
                var runningDaemon = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (runningDaemon.isPresent() && address == null) {
                    // The daemon keys its roots by the resolved path, and /tmp is a symlink on
                    // macOS, so an unresolved one looks like a folder it does not host.
                    java.nio.file.Path resolved = folder.toAbsolutePath().normalize();
                    try {
                        resolved = resolved.toRealPath();
                    } catch (java.io.IOException notThere) {
                        // leave it as typed; the daemon will say it hosts no such folder
                    }
                    var reply = runningDaemon.orElseThrow().call("peer-invite " + resolved);
                    if (reply.isEmpty() || !reply.getFirst().equals("OK")) {
                        err.println(
                                "syncr peer share: " + String.join(" ", reply).replaceFirst("^ERROR ", ""));
                        return Exit.USAGE;
                    }
                    String shared = reply.get(1);
                    out.println(shared);
                    if (qr) {
                        out.println();
                        out.print(io.fginc.syncr.engine.QrCode.render(
                                shared.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        out.println("Scan on a light background; a dark terminal shows it inverted.");
                    }
                    out.println();
                    out.println("On the other device:  syncr peer enroll <folder> --invite <the value above>");
                    out.println("This invite carries no passphrase; the other device will ask for it.");
                    return Exit.OK;
                }
                io.fginc.syncr.engine.PeerConfiguration config =
                        io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                String listen = address;
                if (listen == null) {
                    var listener = config.listener();
                    if (listener == null || listener.port() == 0) {
                        err.println("syncr peer share: no listener saved; run 'syncr peer listen --address <host:port>'"
                                + " first, or pass --address");
                        return Exit.USAGE;
                    }
                    // 0.0.0.0 says where to accept, never where to dial, so it cannot go in an invite.
                    String host = listener.host();
                    if (host.isBlank() || host.equals("0.0.0.0") || host.equals("::")) {
                        err.println("syncr peer share: the listener accepts on " + host
                                + ", which is not an address the other device can dial; pass --address"
                                + " with this machine's hostname or address");
                        return Exit.USAGE;
                    }
                    listen = host + ":" + listener.port();
                }
                var identity = Peer.identity();
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase");
                io.fginc.syncr.engine.PeerInvite invite;
                try (var ws = io.fginc.syncr.engine.Workspace.openPeer(
                        folder.toAbsolutePath().normalize(), passphrase)) {
                    if (ws.retainedStore().isEmpty()) {
                        err.println("syncr peer share: " + folder + " is not a P2P folder");
                        return Exit.USAGE;
                    }
                    var open = new io.fginc.syncr.engine.WorkspacePeerRepository(
                                    ws, ws.retainedStore().orElseThrow().generation())
                            .open();
                    invite = new io.fginc.syncr.engine.PeerInvite(
                            open.repoId().toString(),
                            open.B(),
                            open.epoch(),
                            open.bootstrapHash(),
                            identity.deviceId(),
                            open.actorId().toString(),
                            listen);
                }
                String encoded = invite.encode();
                out.println(encoded);
                if (qr) {
                    out.println();
                    try {
                        out.print(io.fginc.syncr.engine.QrCode.render(
                                encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        out.println("Scan on a light background; a dark terminal shows it inverted.");
                    } catch (IllegalArgumentException tooLong) {
                        err.println("syncr peer share: " + tooLong.getMessage() + "; use the value above instead");
                    }
                }
                out.println();
                out.println("On the other device:  syncr peer enroll <folder> --invite <the value above>");
                out.println("then approve the device and actor it prints, and it runs");
                out.println("                      syncr peer join <folder> --invite <the same value>");
                out.println("This invite carries no passphrase; the other device will ask for it.");
                return Exit.OK;
            }
        }

        @Command(
                name = "accept",
                description = "Hold a short pairing window open so a joining device can introduce itself.")
        static final class Accept implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--folder", required = true, paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(names = "--for", paramLabel = "<seconds>", description = "How long to wait (default 120).")
            int seconds = 120;

            @Option(
                    names = "--approve",
                    description = "Approve the device that introduces itself, after printing its fingerprint.")
            boolean approve;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws Exception {
                java.io.PrintWriter out = spec.commandLine().getOut();
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (secrets.rejected()) {
                    err.println("syncr peer accept: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                if (seconds < 1 || seconds > 3600) {
                    err.println("syncr peer accept: --for must be between 1 and 3600 seconds");
                    return Exit.USAGE;
                }
                // A running daemon owns the peer runtime, so it holds the window itself rather
                // than this command refusing. That is also what lets the web interface pair at
                // all: the interface only exists while the daemon runs.
                var running = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (running.isPresent()) {
                    for (String line : running.orElseThrow().call("peer-accept " + seconds)) out.println(line);
                    out.println("then: syncr peer pending, and syncr peer confirm <device>");
                    return Exit.OK;
                }
                var config = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                var listener = config.listener();
                if (listener == null || listener.port() == 0) {
                    err.println("syncr peer accept: no listener saved; run 'syncr peer listen --address <host:port>'");
                    return Exit.USAGE;
                }
                var identity = Peer.identity();
                java.util.Optional<io.fginc.syncr.engine.peer.PeerPairing.Introduction> introduced;
                out.printf(
                        "waiting up to %ds for a device to introduce itself on %s:%d%n",
                        seconds, listener.host(), listener.port());
                out.flush();
                try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
                    socket.bind(new java.net.InetSocketAddress(listener.host(), listener.port()), 4);
                    introduced = io.fginc.syncr.engine.peer.PeerPairing.accept(
                            socket, identity, java.time.Duration.ofSeconds(seconds));
                }
                if (introduced.isEmpty()) {
                    out.println("nobody introduced themselves; the window is closed");
                    return Exit.OK;
                }
                var introduction = introduced.orElseThrow();
                out.printf(
                        "device=%s actor=%s repo=%s%n",
                        introduction.deviceId(), introduction.actor(), introduction.repoId());
                out.println("compare that fingerprint with the one shown on the joining device");
                if (!approve) {
                    out.println("to approve it: syncr peer add --folder " + folder + " --device "
                            + introduction.deviceId() + " --peer-actor " + introduction.actor());
                    return Exit.OK;
                }
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase");
                String approvedRepo;
                java.nio.file.Path approvedRoot;
                try (var ws = io.fginc.syncr.engine.Workspace.openPeer(
                                folder.toAbsolutePath().normalize(), passphrase);
                        var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(
                                io.fginc.syncr.engine.PeerConfiguration.trustDirectory(configDir()))) {
                    var open = new io.fginc.syncr.engine.WorkspacePeerRepository(
                                    ws, ws.retainedStore().orElseThrow().generation())
                            .open();
                    if (!open.repoId().toString().equals(introduction.repoId())) {
                        err.println("syncr peer accept: that device asked for repository " + introduction.repoId()
                                + ", and " + folder + " is " + open.repoId());
                        return Exit.USAGE;
                    }
                    approve(
                            trust,
                            introduction.deviceId(),
                            open.repoId().toString(),
                            ws.root(),
                            open.actorId().toString(),
                            introduction.actor());
                    approvedRepo = open.repoId().toString();
                    approvedRoot = ws.root();
                }
                // A grant alone is not an approval the daemon can act on: `peer add` also records
                // the peer against the root, and without that entry the daemon hosts nothing for
                // it and the joining device sees its session closed.
                io.fginc.syncr.engine.PeerConfiguration.load(configDir())
                        .withEntry(new io.fginc.syncr.engine.PeerConfiguration.Entry(
                                approvedRoot, introduction.deviceId(), approvedRepo, introduction.actor(), "", 0, true))
                        .save(configDir());
                out.println("approved; start the daemon and the other device can join");
                return Exit.OK;
            }
        }

        @Command(name = "introduce", description = "Show this prepared device to a peer holding a pairing window open.")
        static final class Introduce implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(names = "--invite", paramLabel = "<code>", description = "Invite from `syncr peer share`.")
            String invite;

            @Option(names = "--address", paramLabel = "<host:port>")
            String address;

            @Option(names = "--peer-device", paramLabel = "<fingerprint>")
            String peerDevice;

            @Override
            public Integer call() throws Exception {
                java.io.PrintWriter out = spec.commandLine().getOut();
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (invite != null) {
                    if (address != null || peerDevice != null) {
                        err.println("syncr peer introduce: --invite already carries the address and peer identity");
                        return Exit.USAGE;
                    }
                    io.fginc.syncr.engine.PeerInvite shared;
                    try {
                        shared = io.fginc.syncr.engine.PeerInvite.decode(invite);
                    } catch (IllegalArgumentException refused) {
                        err.println("syncr peer introduce: " + refused.getMessage());
                        return Exit.USAGE;
                    }
                    address = shared.address();
                    peerDevice = shared.deviceId();
                } else if (address == null || peerDevice == null) {
                    err.println("syncr peer introduce: give --invite, or both --address and --peer-device");
                    return Exit.USAGE;
                }
                // Introducing reads this folder's own enrollment and talks to the other device.
                // It opens no repository and writes nothing the daemon owns, so whether one is
                // running is none of its business.
                var identity = Peer.identity();
                var enrollment = io.fginc.syncr.engine.peer.PeerEnrollment.load(
                        folder.toAbsolutePath().normalize());
                var open = enrollment.open();
                Address dial = Peer.address(address);
                io.fginc.syncr.engine.peer.PeerPairing.introduce(
                        new java.net.InetSocketAddress(dial.host(), dial.port()),
                        identity,
                        peerDevice,
                        open.repoId(),
                        open.actorId());
                out.printf("introduced device=%s actor=%s%n", identity.deviceId(), open.actorId());
                out.println("compare that fingerprint with the one the other device shows, then run 'syncr peer join'");
                return Exit.OK;
            }
        }

        @Command(name = "pending", description = "Show devices that have introduced themselves to a running daemon.")
        static final class Pending implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                var running = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (running.isEmpty()) {
                    spec.commandLine().getErr().println("syncr peer pending: no daemon is running");
                    return Exit.USAGE;
                }
                for (String line : running.orElseThrow().call("peer-pending")) {
                    spec.commandLine().getOut().println(line);
                }
                return Exit.OK;
            }
        }

        @Command(name = "confirm", description = "Confirm a device that introduced itself, by fingerprint.")
        static final class Confirm implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<fingerprint>")
            String device;

            @Override
            public Integer call() throws java.io.IOException {
                var running = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (running.isEmpty()) {
                    // Approving without a daemon is `syncr peer add`, which needs the passphrase;
                    // the daemon already has the repository open and does not.
                    spec.commandLine()
                            .getErr()
                            .println("syncr peer confirm: no daemon is running; use 'syncr peer add' instead");
                    return Exit.USAGE;
                }
                for (String line : running.orElseThrow().call("peer-approve " + device)) {
                    spec.commandLine().getOut().println(line);
                }
                return Exit.OK;
            }
        }

        @Command(
                name = "enroll",
                aliases = {"prepare"},
                description = "Allocate a fresh local actor before joining a peer.")
        static final class Enroll implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(
                    names = "--invite",
                    paramLabel = "<code>",
                    description = "Invite printed by `syncr peer share` on the first device.")
            String invite;

            @Option(names = "--repository", paramLabel = "<id>")
            String repository;

            @Option(names = "--object-size", paramLabel = "<bytes>")
            int objectSize;

            @Option(names = "--epoch")
            int epoch;

            @Option(names = "--bootstrap-hash", paramLabel = "<sha256>")
            String bootstrapHash;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (invite != null) {
                    if (repository != null || objectSize != 0 || epoch != 0 || bootstrapHash != null) {
                        err.println("syncr peer enroll: --invite already carries the repository descriptor");
                        return Exit.USAGE;
                    }
                    io.fginc.syncr.engine.PeerInvite shared;
                    try {
                        shared = io.fginc.syncr.engine.PeerInvite.decode(invite);
                    } catch (IllegalArgumentException refused) {
                        err.println("syncr peer enroll: " + refused.getMessage());
                        return Exit.USAGE;
                    }
                    repository = shared.repoId();
                    objectSize = shared.objectSize();
                    epoch = shared.epoch();
                    bootstrapHash = shared.bootstrapHash();
                } else if (repository == null || objectSize == 0 || epoch == 0 || bootstrapHash == null) {
                    err.println("syncr peer enroll: give --invite, or all of --repository, --object-size,"
                            + " --epoch and --bootstrap-hash");
                    return Exit.USAGE;
                }
                // Enrolling writes one descriptor into a folder that is not a root yet and that
                // no daemon can be hosting: `create` refuses a folder that already has state.
                SecretPlacement.requireOutside(configDir(), folder, java.util.List.of());
                StorePlacement.requireApart(configDir(), folder);
                var identity = Peer.identity();
                var enrollment = io.fginc.syncr.engine.peer.PeerEnrollment.create(
                        folder.toAbsolutePath().normalize(), repository, objectSize, epoch, bootstrapHash);
                var open = enrollment.open();
                spec.commandLine()
                        .getOut()
                        .printf(
                                "prepared %s: device=%s actor=%s generation=%s%n",
                                enrollment.root(), identity.deviceId(), open.actorId(), open.storeGeneration());
                spec.commandLine()
                        .getOut()
                        .println("approve this device and actor on the existing peer, then run 'syncr peer join'");
                return Exit.OK;
            }
        }

        @Command(name = "join", description = "Fetch the approved bootstrap and finish a prepared P2P enrollment.")
        static final class Join implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(
                    names = "--invite",
                    paramLabel = "<code>",
                    description = "Invite printed by `syncr peer share`; supplies address and peer identity.")
            String invite;

            @Option(names = "--address", paramLabel = "<host:port>")
            String address;

            @Option(names = "--peer-device", paramLabel = "<fingerprint>")
            String peerDevice;

            @Option(names = "--peer-actor", paramLabel = "<actor>")
            String peerActor;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (secrets.rejected()) {
                    err.println("syncr peer join: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                if (invite != null) {
                    if (address != null || peerDevice != null || peerActor != null) {
                        err.println("syncr peer join: --invite already carries the address and peer identity");
                        return Exit.USAGE;
                    }
                    io.fginc.syncr.engine.PeerInvite shared;
                    try {
                        shared = io.fginc.syncr.engine.PeerInvite.decode(invite);
                    } catch (IllegalArgumentException refused) {
                        err.println("syncr peer join: " + refused.getMessage());
                        return Exit.USAGE;
                    }
                    address = shared.address();
                    peerDevice = shared.deviceId();
                    peerActor = shared.actor();
                } else if (address == null || peerDevice == null || peerActor == null) {
                    err.println(
                            "syncr peer join: give --invite, or all of --address, --peer-device" + " and --peer-actor");
                    return Exit.USAGE;
                }
                SecretPlacement.requireOutside(configDir(), folder, SecretPlacement.named(passphraseFile, null));
                StorePlacement.requireApart(configDir(), folder);
                // Joining opens the repository, and one writer per root is the rule. When the
                // daemon is that writer, the answer is to ask it rather than to ask the person to
                // stop it: it already holds the identity and the trust store this needs, and it
                // hosts the new root itself instead of leaving two more commands to run.
                if (io.fginc.syncr.engine.Daemon.connect(configDir()).isPresent()) {
                    if (passphraseFile == null) {
                        err.println("syncr peer join: joining through a running daemon needs --passphrase-file, "
                                + "because the daemon reopens this folder every time it starts");
                        return Exit.USAGE;
                    }
                    return relay(
                            spec,
                            "peer join",
                            "peer-join " + address + "\t" + peerDevice + "\t" + peerActor + "\t"
                                    + passphraseFile.toAbsolutePath().normalize() + "\t"
                                    + folder.toAbsolutePath().normalize());
                }
                Address endpointAddress = Peer.address(address);
                var identity = Peer.identity();
                var enrollment = io.fginc.syncr.engine.peer.PeerEnrollment.load(
                        folder.toAbsolutePath().normalize());
                var open = enrollment.open();
                try (var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(
                        io.fginc.syncr.engine.PeerConfiguration.trustDirectory(configDir()))) {
                    approve(trust, peerDevice, open.repoId(), enrollment.root(), open.actorId(), peerActor);
                    try (var endpoint = new io.fginc.syncr.engine.peer.PeerEndpoint(
                                    identity, trust, java.util.List.of(enrollment));
                            var session = endpoint.connect(
                                    new java.net.InetSocketAddress(endpointAddress.host(), endpointAddress.port()),
                                    peerDevice,
                                    open.repoId())) {
                        java.nio.file.Path staged = enrollment.stageBootstrap(session);
                        byte[] bootstrap;
                        try {
                            bootstrap = java.nio.file.Files.readAllBytes(staged);
                        } finally {
                            java.nio.file.Files.deleteIfExists(staged);
                        }
                        char[] passphrase = Passphrase.read(
                                java.util.Optional.ofNullable(passphraseFile), "P2P repository passphrase");
                        try (var ws = io.fginc.syncr.engine.Workspace.joinPeer(
                                enrollment.root(), passphrase, bootstrap, (namespace, name) -> {
                                    var bytes = new java.io.ByteArrayOutputStream();
                                    try {
                                        session.controlGet(namespace, name, bytes);
                                    } catch (java.io.IOException e) {
                                        throw new io.fginc.syncr.engine.EngineException(
                                                "could not fetch membership control " + namespace + "/" + name, e);
                                    }
                                    return bytes.toByteArray();
                                })) {
                            var config = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                            config.withEntry(new io.fginc.syncr.engine.PeerConfiguration.Entry(
                                            ws.root(),
                                            peerDevice,
                                            ws.config().repoId().hex(),
                                            peerActor,
                                            endpointAddress.host(),
                                            endpointAddress.port(),
                                            true))
                                    .save(configDir());
                            Daemon.register(ws.root(), passphraseFile, null);
                            spec.commandLine()
                                    .getOut()
                                    .printf(
                                            "joined repository %s at %s as actor %s; start 'syncr daemon' to synchronize%n",
                                            ws.config().repoId(), ws.root(), ws.actor());
                        }
                    }
                }
                return Exit.OK;
            }
        }

        @Command(name = "listen", description = "Persist the explicit address where the daemon accepts peer sessions.")
        static final class Listen implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--address", required = true, paramLabel = "<host:port>")
            String address;

            @Override
            public Integer call() throws java.io.IOException {
                Address parsed = Peer.address(address);
                // The device key belongs to the installation and both processes read the same
                // file, so creating it here is what makes a first `peer listen` work on a device
                // whose daemon has never had any P2P to run.
                Peer.identity();
                // A running daemon owns the listener. Writing the file from here would be a change
                // it never notices, which is exactly why this command used to end by telling
                // people to restart it.
                if (daemonIsRunning()) {
                    return relay(spec, "peer listen", "peer-listen " + address);
                }
                io.fginc.syncr.engine.PeerConfiguration config =
                        io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                config.withListener(new io.fginc.syncr.engine.PeerConfiguration.Listener(parsed.host(), parsed.port()))
                        .save(configDir());
                spec.commandLine()
                        .getOut()
                        .println("P2P listener saved at " + address + "; the daemon accepts on it from its next start");
                return Exit.OK;
            }
        }

        @Command(
                name = "add",
                aliases = {"approve", "pair", "reapprove"},
                description = "Approve one peer device/repository/root and optionally save its dial address.")
        static final class Add implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--folder", required = true, paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(names = "--device", required = true, paramLabel = "<fingerprint>")
            String device;

            @Option(names = "--peer-actor", required = true, paramLabel = "<actor>")
            String peerActor;

            @Option(names = "--address", paramLabel = "<host:port>")
            String address;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                if (secrets.rejected()) {
                    spec.commandLine().getErr().println("syncr peer add: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                // Approving reads the repository to learn its identity and actor, and writes the
                // trust store; a running daemon holds both. So this is refused by whichever lock
                // answers rather than by a rule in front of it, and with a daemon up the way to
                // approve is through the daemon: `peer accept`, `peer pending`, `peer confirm`
                // make the same approval out of what it already has open.
                LocalInfo local = Peer.localInfo(folder, passphraseFile);
                Address parsed = address == null ? new Address("", 0) : Peer.address(address);
                try (var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(
                        io.fginc.syncr.engine.PeerConfiguration.trustDirectory(configDir()))) {
                    approve(
                            trust,
                            device,
                            local.repoId(),
                            folder.toAbsolutePath().normalize(),
                            local.actorId(),
                            peerActor);
                }
                var config = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                config.withEntry(new io.fginc.syncr.engine.PeerConfiguration.Entry(
                                folder, device, local.repoId(), peerActor, parsed.host(), parsed.port(), true))
                        .save(configDir());
                spec.commandLine()
                        .getOut()
                        .printf(
                                "approved peer %s for %s (repo %s)%s%n",
                                device,
                                folder.toAbsolutePath().normalize(),
                                local.repoId(),
                                parsed.port() == 0 ? "; inbound only" : "; dialing " + address);
                return Exit.OK;
            }
        }

        @Command(
                name = "remove",
                aliases = {"unpair"},
                description = "Disable a local peer approval and stop dialing it.")
        static final class Remove implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--folder", required = true, paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Override
            public Integer call() throws java.io.IOException {
                // The trust store is open in the daemon and takes an exclusive lock, so a second
                // view of it is not available to this process: the daemon withdraws the approval,
                // and the session that peer holds ends with it rather than at the next start.
                if (daemonIsRunning()) {
                    return relay(
                            spec,
                            "peer remove",
                            "peer-forget " + folder.toAbsolutePath().normalize());
                }
                var config = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                var entry = config.find(folder);
                if (entry == null) {
                    spec.commandLine().getErr().println("syncr peer remove: no peer is configured for " + folder);
                    return Exit.FAILURE;
                }
                try (var trust = new io.fginc.syncr.engine.peer.PeerTrustStore(
                        io.fginc.syncr.engine.PeerConfiguration.trustDirectory(configDir()))) {
                    trust.disable(entry.deviceId(), entry.repoId());
                }
                config.withoutRoot(folder).save(configDir());
                spec.commandLine().getOut().println("disabled peer " + entry.deviceId() + " for " + entry.root());
                return Exit.OK;
            }
        }

        @Command(
                name = "discover",
                description = "Answer, or stop answering, \"who is here\" on this network and any tailnet.")
        static final class Discover implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<on|off>")
            String choice;

            @Override
            public Integer call() throws java.io.IOException {
                if (!choice.equals("on") && !choice.equals("off")) {
                    throw new CommandLine.ParameterException(spec.commandLine(), "say on or off");
                }
                return relay(spec, "peer discover", "peer-discover " + choice);
            }
        }

        @Command(name = "browse", description = "List the syncr devices answering on this network and any tailnet.")
        static final class Browse implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(
                    names = "--for",
                    paramLabel = "<seconds>",
                    description = "How long to collect answers (default: ${DEFAULT-VALUE}).")
            int seconds = 3;

            @Option(
                    names = "--passphrase-file",
                    paramLabel = "<file>",
                    description = "Open the offers this passphrase unseals; without it they are listed as sealed.")
            Path passphraseFile;

            /**
             * Looking does not require a daemon. A device that has not been set up yet is exactly
             * the one that needs to see what is on offer, and it has nothing running to ask.
             */
            @Override
            public Integer call() throws Exception {
                if (seconds < 1 || seconds > 60) {
                    throw new CommandLine.ParameterException(spec.commandLine(), "--for is 1 to 60 seconds");
                }
                var running = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (running.isPresent()) {
                    return relay(
                            spec,
                            "peer browse",
                            "peer-browse " + seconds + "\t"
                                    + (passphraseFile == null
                                            ? ""
                                            : passphraseFile.toAbsolutePath().normalize()));
                }
                var configuration = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                var discovering = configuration.discovery();
                String label = discovering.label().isBlank() ? "" : discovering.label();
                var settings = new io.fginc.syncr.engine.peer.Discovery.Settings(
                        discovering.port(),
                        discovering.group(),
                        discovering.group6(),
                        label,
                        discovering.tailscale(),
                        discovering.hosts());
                SecretPlacement.requireReadable(configDir(), SecretPlacement.named(passphraseFile, null));
                char[] passphrase = passphraseFile == null
                        ? null
                        : new String(
                                        java.nio.file.Files.readAllBytes(passphraseFile),
                                        java.nio.charset.StandardCharsets.UTF_8)
                                .strip()
                                .toCharArray();
                try (var browser = new io.fginc.syncr.engine.peer.Discovery(
                        settings, probeIdentity(), configuration.listener().port())) {
                    for (String line : io.fginc.syncr.engine.peer.Discovery.lines(
                            browser.browse(java.time.Duration.ofSeconds(seconds)), passphrase)) {
                        spec.commandLine().getOut().println(line);
                    }
                } finally {
                    if (passphrase != null) java.util.Arrays.fill(passphrase, '\0');
                }
                return Exit.OK;
            }

            /**
             * The identity in a probe exists so that a device does not answer itself. Looking is
             * not enrolling, so a device that has no key yet asks under a random one rather than
             * creating one as a side effect of curiosity.
             */
            private String probeIdentity() {
                try {
                    return io.fginc.syncr.engine.peer.PeerIdentity.load(
                                    io.fginc.syncr.engine.PeerConfiguration.identityFile(configDir()))
                            .deviceId();
                } catch (Exception noIdentityYet) {
                    byte[] random = new byte[32];
                    new java.security.SecureRandom().nextBytes(random);
                    return java.util.HexFormat.of().formatHex(random);
                }
            }
        }

        @Command(
                name = "offer",
                description = "Offer a folder on this network for a while, and accept introductions for it.")
        static final class Offer implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(
                    names = "--label",
                    paramLabel = "<name>",
                    description = "What the other device shows; "
                            + "the folder's name by default. The path is never published.")
            String label = "";

            @Option(
                    names = "--for",
                    paramLabel = "<seconds>",
                    description = "How long the offer lasts (default: ${DEFAULT-VALUE}).")
            int seconds = 300;

            @Option(
                    names = "--passphrase-file",
                    paramLabel = "<file>",
                    description = "Seal the invite with this passphrase; the folder's registered one by default.")
            Path passphraseFile;

            @Override
            public Integer call() throws java.io.IOException {
                java.nio.file.Path root = folder.toAbsolutePath().normalize();
                String passphrase = passphraseFile == null
                        ? ""
                        : passphraseFile.toAbsolutePath().normalize().toString();
                return relay(
                        spec, "peer offer", "peer-offer " + seconds + "\t" + label + "\t" + passphrase + "\t" + root);
            }
        }

        @Command(name = "offers", description = "Show what this device is offering, and for how much longer.")
        static final class Offers implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                return relay(spec, "peer offers", "peer-offers");
            }
        }

        @Command(name = "revoke", description = "Stop offering a folder before its offer expires.")
        static final class Revoke implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Override
            public Integer call() throws java.io.IOException {
                return relay(
                        spec,
                        "peer revoke",
                        "peer-revoke " + folder.toAbsolutePath().normalize());
            }
        }

        /** Every discovery verb is the daemon's answer: it holds the repositories and the socket. */
        private static int relay(CommandSpec spec, String command, String request) throws java.io.IOException {
            var running = io.fginc.syncr.engine.Daemon.connect(configDir());
            if (running.isEmpty()) {
                spec.commandLine().getErr().println("syncr " + command + ": no daemon is running");
                return Exit.USAGE;
            }
            boolean failed = false;
            for (String line : running.orElseThrow().call(request)) {
                if (line.startsWith("ERROR")) failed = true;
                (failed ? spec.commandLine().getErr() : spec.commandLine().getOut()).println(line);
            }
            return failed ? Exit.FAILURE : Exit.OK;
        }

        @Command(name = "status", description = "Show reachability and durable local/peer/application progress.")
        static final class Status implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--json", description = "Machine-readable daemon status.")
            boolean json;

            @Override
            public Integer call() throws java.io.IOException {
                var client = io.fginc.syncr.engine.Daemon.connect(configDir());
                if (client.isPresent()) {
                    var reply = client.get().call(json ? "peer-status-json" : "peer-status");
                    if (json) {
                        spec.commandLine().getOut().println(reply.get(1));
                    } else {
                        reply.stream().skip(1).forEach(spec.commandLine().getOut()::println);
                    }
                    return Exit.OK;
                }
                var config = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                var out = spec.commandLine().getOut();
                boolean configured =
                        config.listener().enabled() || !config.entries().isEmpty();
                if (json) {
                    StringBuilder response = new StringBuilder("{\"configured\":")
                            .append(configured)
                            .append(",\"daemon\":false,\"listener\":")
                            .append(jsonQuote(config.listener().host() + ":"
                                    + config.listener().port()))
                            .append(",\"peers\":[");
                    for (int i = 0; i < config.entries().size(); i++) {
                        if (i > 0) response.append(',');
                        var entry = config.entries().get(i);
                        response.append("{\"root\":")
                                .append(jsonQuote(entry.root().toString()))
                                .append(",\"repository\":")
                                .append(jsonQuote(entry.repoId()))
                                .append(",\"device\":")
                                .append(jsonQuote(entry.deviceId()))
                                .append(",\"address\":")
                                .append(jsonQuote(entry.address()))
                                .append(",\"connection\":\"offline\"}");
                    }
                    out.println(response.append("]}").toString());
                } else if (!configured) {
                    out.println("P2P is not configured");
                } else {
                    out.println(
                            "P2P daemon offline; listener " + config.listener().address() + "; configured peers:");
                    if (config.entries().isEmpty()) {
                        out.println("  no peer repositories configured");
                    } else {
                        config.entries()
                                .forEach(entry -> out.println(entry.root() + "  [offline] peer " + entry.deviceId()
                                        + " at " + entry.address()));
                    }
                }
                return Exit.OK;
            }
        }

        /**
         * A relay is how two devices reach each other when neither can open a connection to the
         * other: both dial out to a server that copies bytes between them. It is a fallback, so
         * nothing here disables the direct path, and the daemon keeps returning to it.
         *
         * <p>The relay carries a peer session it cannot read: the devices still authenticate each
         * other end to end and everything inside stays encrypted, which is why trusting an operator
         * with reachability does not mean trusting them with the folder.
         */
        @Command(
                name = "relay",
                description = "Configure a relay to reach a peer that direct connections cannot.",
                subcommands = {
                    Relay.Add.class,
                    Relay.List.class,
                    Relay.Remove.class,
                    Relay.Enable.class,
                    Relay.Disable.class
                })
        static final class Relay implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() {
                throw new CommandLine.ParameterException(
                        spec.commandLine(), "Missing required subcommand: add, list, remove, enable or disable");
            }

            /** The peer approval for a folder, which is also what says the relay is for a repository this device hosts. */
            private static io.fginc.syncr.engine.PeerConfiguration.Entry peerEntry(
                    CommandSpec spec, java.nio.file.Path folder) throws java.io.IOException {
                var entry = io.fginc.syncr.engine.PeerConfiguration.load(configDir())
                        .find(folder.toAbsolutePath().normalize());
                if (entry == null) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(),
                            folder.toAbsolutePath().normalize() + " has no approved peer; run syncr peer add first");
                }
                return entry;
            }

            private static java.security.PublicKey issuerKey(CommandSpec spec, String base64) {
                try {
                    return java.security.KeyFactory.getInstance("Ed25519")
                            .generatePublic(new java.security.spec.X509EncodedKeySpec(
                                    java.util.Base64.getDecoder().decode(base64.trim())));
                } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(), "--issuer-key is not an Ed25519 public key in base64");
                }
            }

            private static io.fginc.syncr.engine.peer.RelayConfiguration configuration() throws java.io.IOException {
                return io.fginc.syncr.engine.peer.RelayConfiguration.load(configDir());
            }

            /**
             * Imports an admission credential and records where to present it. Every check that can
             * be made without contacting anyone is made here rather than at the first dial, where
             * the failure would surface as an unexplained connection error hours later.
             */
            @Command(name = "add", description = "Import a relay admission credential and record its relay address.")
            static final class Add implements java.util.concurrent.Callable<Integer> {
                @Spec
                CommandSpec spec;

                @Option(names = "--folder", required = true, paramLabel = "<folder>")
                java.nio.file.Path folder;

                @Option(
                        names = "--address",
                        required = true,
                        paramLabel = "<host:port>",
                        description = "Where the relay accepts connections.")
                String address;

                @Option(
                        names = "--credential",
                        required = true,
                        paramLabel = "<file>",
                        description = "The admission credential the relay operator issued to this device.")
                java.nio.file.Path credentialFile;

                @Option(
                        names = "--issuer-key",
                        required = true,
                        paramLabel = "<base64>",
                        description = "The operator's Ed25519 public key, which must sign the credential.")
                String issuerKey;

                @Override
                public Integer call() throws java.io.IOException {
                    Address parsed = Peer.address(address);
                    java.security.PublicKey issuer = issuerKey(spec, issuerKey);
                    var out = spec.commandLine().getOut();
                    // A running daemon holds the routing this changes and the credential it would
                    // present, so it does the import itself. The checks are the same either way:
                    // both paths go through RelayRoutes.
                    if (daemonIsRunning()) {
                        return relay(
                                spec,
                                "peer relay add",
                                "peer-relay-add " + folder.toAbsolutePath().normalize() + "\t" + address + "\t"
                                        + credentialFile.toAbsolutePath().normalize() + "\t" + issuerKey.trim());
                    }
                    var peer = peerEntry(spec, folder);
                    try {
                        var entry = io.fginc.syncr.engine.peer.RelayRoutes.admit(
                                configDir(),
                                peer.repoId(),
                                peer.deviceId(),
                                Peer.identity().deviceId(),
                                parsed.host(),
                                parsed.port(),
                                credentialFile,
                                issuer);
                        out.println("relay " + entry.address() + " configured for "
                                + folder.toAbsolutePath().normalize() + " (repo " + entry.repoId() + ")");
                        out.println("direct connections are still tried first; the relay is used only when they fail");
                        out.println("the daemon uses it from its next start");
                        return Exit.OK;
                    } catch (IllegalArgumentException refused) {
                        spec.commandLine().getErr().println(refused.getMessage());
                        return Exit.USAGE;
                    }
                }
            }

            @Command(name = "list", description = "List the configured relays and when their credentials expire.")
            static final class List implements java.util.concurrent.Callable<Integer> {
                @Spec
                CommandSpec spec;

                @Override
                public Integer call() throws java.io.IOException {
                    var out = spec.commandLine().getOut();
                    var config = configuration();
                    if (config.entries().isEmpty()) {
                        out.println("no relays configured; peers are reached directly only");
                        return Exit.OK;
                    }
                    var peers = io.fginc.syncr.engine.PeerConfiguration.load(configDir());
                    for (var entry : config.entries()) {
                        String folder = peers.entries().stream()
                                .filter(peer -> peer.repoId().equals(entry.repoId()))
                                .map(peer -> peer.root().toString())
                                .findFirst()
                                .orElse("(no folder registered)");
                        String expiry;
                        try {
                            var claims = io.fginc.syncr.engine.peer.RelayConfiguration.credential(configDir(), entry)
                                    .claims();
                            java.time.Instant expires = java.time.Instant.ofEpochSecond(claims.expiresAt());
                            expiry = expires.isBefore(java.time.Instant.now())
                                    ? "credential EXPIRED " + expires
                                    : "credential valid until " + expires;
                        } catch (java.io.IOException unreadable) {
                            expiry = "credential unreadable: " + unreadable.getMessage();
                        }
                        out.println(folder + "  " + (entry.enabled() ? "[enabled]" : "[disabled]") + " via "
                                + entry.address() + "  repo " + entry.repoId() + "  " + expiry);
                    }
                    return Exit.OK;
                }
            }

            @Command(name = "remove", description = "Forget a relay and delete its stored credential.")
            static final class Remove implements java.util.concurrent.Callable<Integer> {
                @Spec
                CommandSpec spec;

                @Option(names = "--folder", required = true, paramLabel = "<folder>")
                java.nio.file.Path folder;

                @Override
                public Integer call() throws java.io.IOException {
                    if (daemonIsRunning()) {
                        return relay(
                                spec,
                                "peer relay remove",
                                "peer-relay-remove " + folder.toAbsolutePath().normalize());
                    }
                    var peer = peerEntry(spec, folder);
                    if (!io.fginc.syncr.engine.peer.RelayRoutes.forget(configDir(), peer.repoId())) {
                        spec.commandLine().getOut().println("no relay is configured for " + folder);
                        return Exit.OK;
                    }
                    spec.commandLine()
                            .getOut()
                            .println("relay removed for "
                                    + folder.toAbsolutePath().normalize() + "; the daemon stops using it at its"
                                    + " next start");
                    return Exit.OK;
                }
            }

            @Command(name = "enable", description = "Allow the relay to be used again as a fallback.")
            static final class Enable implements java.util.concurrent.Callable<Integer> {
                @Spec
                CommandSpec spec;

                @Option(names = "--folder", required = true, paramLabel = "<folder>")
                java.nio.file.Path folder;

                @Override
                public Integer call() throws java.io.IOException {
                    return switched(spec, folder, true);
                }
            }

            @Command(
                    name = "disable",
                    description = "Stop using the relay without forgetting it; direct connections continue.")
            static final class Disable implements java.util.concurrent.Callable<Integer> {
                @Spec
                CommandSpec spec;

                @Option(names = "--folder", required = true, paramLabel = "<folder>")
                java.nio.file.Path folder;

                @Override
                public Integer call() throws java.io.IOException {
                    return switched(spec, folder, false);
                }
            }

            private static Integer switched(CommandSpec spec, java.nio.file.Path folder, boolean enabled)
                    throws java.io.IOException {
                if (daemonIsRunning()) {
                    return relay(
                            spec,
                            "peer relay " + (enabled ? "enable" : "disable"),
                            "peer-relay-" + (enabled ? "enable " : "disable ")
                                    + folder.toAbsolutePath().normalize());
                }
                var peer = peerEntry(spec, folder);
                if (!io.fginc.syncr.engine.peer.RelayRoutes.switched(configDir(), peer.repoId(), enabled)) {
                    spec.commandLine().getErr().println("no relay is configured for " + folder);
                    return Exit.USAGE;
                }
                spec.commandLine()
                        .getOut()
                        .println("relay " + (enabled ? "enabled" : "disabled") + " for "
                                + folder.toAbsolutePath().normalize() + "; the daemon reads that at its next start");
                return Exit.OK;
            }
        }
        /**
         * A direct connection needs both devices awake at the same time. A backend does not: it
         * holds the same commits until the other device comes back. Adding one to a P2P folder is
         * therefore not a migration but a second destination, and the folder keeps one repository,
         * one actor and one history across both.
         */
        @Command(
                name = "backend",
                aliases = {"attach-backend"},
                description = "Also publish this P2P folder to a storage backend, for when the peer is away.")
        static final class Attach implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--folder", required = true, paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(
                    names = "--backend",
                    converter = Backends.Names.class,
                    completionCandidates = Backends.Names.class,
                    required = true,
                    description = "Storage backend: ${COMPLETION-CANDIDATES}.")
            String backend;

            @Option(
                    names = "--prompt",
                    description =
                            "Ask for provider settings interactively instead of --location. Entered credentials are saved privately for the daemon.")
            boolean prompt;

            @Option(
                    names = "--location",
                    paramLabel = "<location>",
                    description = "Where the repository goes; it gets its own subfolder there.")
            String location;

            @Option(names = "--passphrase-file", paramLabel = "<file>")
            java.nio.file.Path passphraseFile;

            @Option(
                    names = "--identity",
                    paramLabel = "<key file>",
                    description = "sftp: private key to authenticate with.")
            java.nio.file.Path identity;

            @Option(
                    names = "--known-hosts",
                    paramLabel = "<file>",
                    description = "sftp: known-hosts file holding the server's host key.")
            java.nio.file.Path knownHosts;

            @Option(
                    names = "--credentials-file",
                    paramLabel = "<file>",
                    description = "Provider credentials as properties; never persisted.")
            java.nio.file.Path credentialsFile;

            @Option(
                    names = "--trust-host-key",
                    description =
                            "sftp: accept the server's host key without asking, for an unattended run; a server already recorded with a different key is still refused.")
            boolean trustHostKey;

            @Option(
                    names = "--allow-insecure-ftp",
                    description = "Allow legacy plain FTP for this setup. The password travels in clear text.")
            boolean allowInsecureFtp;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (secrets.rejected()) {
                    err.println("syncr peer backend: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                if (location == null && !prompt) {
                    err.println("syncr peer backend: --location or --prompt is required");
                    return Exit.USAGE;
                }
                ProviderPrompt setup = new ProviderPrompt();
                Backends.Target target;
                try {
                    target = prompt
                            ? setup.ask(backend, location, identity, knownHosts, credentialsFile, allowInsecureFtp)
                            : Backends.target(backend, location, identity, knownHosts, credentialsFile);
                    target = Backends.requireTransportConsent(target, allowInsecureFtp);
                } catch (IllegalArgumentException e) {
                    err.println("syncr peer backend: " + e.getMessage());
                    return Exit.USAGE;
                }
                Backends.requirePlacement(folder, target, java.util.Optional.empty(), passphraseFile, credentialsFile);
                java.util.Optional<Integer> untrusted = Trust.settle(spec, "syncr peer backend", target, trustHostKey);
                if (untrusted.isPresent()) {
                    return untrusted.get();
                }
                credentialsFile = setup.save(credentialsFile);
                java.nio.file.Path root = folder.toAbsolutePath().normalize();
                // Attaching opens the repository, and one writer per root is the rule. When the
                // daemon is that writer it is the one that should do it: it hands the root over
                // for the length of the attach, registers the folder with the files it will need
                // to reopen it, and takes it back hosting the new destination. The passphrase and
                // the provider credentials travel as paths, never as values.
                if (daemonIsRunning()) {
                    return relay(
                            spec,
                            "peer backend",
                            "peer-backend " + root + "\t" + target.providerId() + "\t" + absolute(passphraseFile) + "\t"
                                    + absolute(credentialsFile) + "\t" + Backends.encoded(target.config()));
                }
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase");
                try (var ws = io.fginc.syncr.engine.Workspace.attachBackend(
                        root,
                        target.providerId(),
                        target.config(),
                        passphrase,
                        io.fginc.syncr.storage.spi.Providers.discover(),
                        target.credentials())) {
                    out.printf(
                            "%s now publishes to %s as well, still as repository %s and actor %s%n",
                            ws.root(), target.providerId(), ws.config().repoId(), ws.actor());
                    var pending = new io.fginc.syncr.engine.BackendDelivery(ws).status();
                    out.println(pending.pending() + " commits already captured will be published there first");
                    Daemon.register(ws.root(), passphraseFile, credentialsFile);
                    out.println("registered for the daemon (syncr daemon start)");
                }
                return Exit.OK;
            }
        }
    }

    @Command(
            name = "daemon",
            description =
                    "The per-user daemon that hosts every registered root (ADR-020): watches folders, publishes changes as they happen, polls the repository for other clients' changes.",
            subcommands = {
                Daemon.Run.class,
                Daemon.Start.class,
                Daemon.Stop.class,
                Daemon.Update.class,
                Daemon.Pause.class,
                Daemon.Resume.class,
                Daemon.SyncNow.class,
                Daemon.VerifyNow.class,
                Daemon.VerifyFullNow.class,
                Daemon.RepairNow.class,
                Daemon.Add.class,
                Daemon.Remove.class,
                Daemon.Reset.class,
                Daemon.ListRoots.class,
                Startup.class,
                Daemon.Install.class,
                Daemon.Uninstall.class
            })
    static final class Daemon implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            throw new CommandLine.ParameterException(
                    spec.commandLine(),
                    "Missing required subcommand: run, start, stop, update, pause, resume, sync, verify, verify-full, repair, add, remove, list, login, install or uninstall");
        }

        static java.nio.file.Path configDir() {
            return io.fginc.syncr.engine.Roots.configDirectory();
        }

        /** A client, or a usage failure explaining that no daemon answers. */
        static java.util.Optional<io.fginc.syncr.engine.Daemon.Client> client(CommandSpec spec, String command) {
            java.util.Optional<io.fginc.syncr.engine.Daemon.Client> client =
                    io.fginc.syncr.engine.Daemon.connect(configDir());
            if (client.isEmpty()) {
                spec.commandLine()
                        .getErr()
                        .println("syncr " + command
                                + ": no daemon is running for this user (start one with 'syncr daemon start')");
                DaemonUpdate.note(configDir())
                        .ifPresent(note -> spec.commandLine().getErr().println("  " + note));
            }
            return client;
        }

        /**
         * What the daemon starts with: {@link io.fginc.syncr.engine.DaemonConfig}, and over
         * it whatever the command line actually named. A setting given in neither keeps its
         * default. Nothing is written back here — the file is edited by hand or from the page.
         */
        record Settings(
                boolean ui,
                int port,
                java.util.List<String> origins,
                java.util.Optional<java.nio.file.Path> passwordFile) {

            static Settings of(
                    CommandSpec spec,
                    Boolean ui,
                    Integer port,
                    java.util.List<String> origins,
                    java.nio.file.Path passwordFile)
                    throws java.io.IOException {
                io.fginc.syncr.engine.DaemonConfig file = io.fginc.syncr.engine.DaemonConfig.load(configDir());
                boolean typedOrigins = !origins.isEmpty();
                // Two flags that contradict each other are a mistake; a flag that contradicts the
                // file is the point of having flags, so only the typed pair is refused.
                if (Boolean.FALSE.equals(ui) && (typedOrigins || passwordFile != null)) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(),
                            "--no-ui leaves nothing for --ui-origin or --ui-password-file to serve");
                }
                if (passwordFile != null && !typedOrigins && file.uiOrigins().isEmpty()) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(),
                            "--ui-password-file guards a published address; it does nothing without --ui-origin");
                }
                java.util.List<String> chosen = typedOrigins ? origins : file.uiOrigins();
                String where = typedOrigins ? "--ui-origin: " : file.file() + ", ui.origin: ";
                java.util.List<String> normalized = new java.util.ArrayList<>();
                for (String origin : chosen) {
                    try {
                        normalized.add(io.fginc.syncr.ui.WebUi.origin(origin));
                    } catch (IllegalArgumentException e) {
                        throw new CommandLine.ParameterException(spec.commandLine(), where + e.getMessage());
                    }
                }
                java.util.Optional<java.nio.file.Path> password =
                        passwordFile != null ? java.util.Optional.of(passwordFile) : file.uiPasswordFile();
                boolean enabled = ui != null ? ui : file.ui();
                if (enabled && !normalized.isEmpty() && password.isEmpty() && System.console() == null) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(),
                            "publishing the web interface needs a password: pass --ui-password-file"
                                    + " or set ui.passwordFile in " + file.file());
                }
                return new Settings(enabled, port != null ? port : file.uiPort(), normalized, password);
            }

            /** The published address's password, from its file or, with a console, a prompt. */
            char[] password(CommandSpec spec) throws java.io.IOException {
                if (!ui || origins.isEmpty()) {
                    return null;
                }
                if (passwordFile
                        .filter(io.fginc.syncr.engine.PassphraseFiles::keychain)
                        .isPresent()) {
                    throw new CommandLine.ParameterException(
                            spec.commandLine(), "UI passwords require a dedicated password file");
                }
                // A misplaced file only warns: refusing it would stop the daemon, and every folder
                // with it, over a service definition that worked before.
                char[] value;
                if (passwordFile.isPresent()) {
                    var secret = new SecretPlacement.Secret(SecretPlacement.Kind.UI_PASSWORD, passwordFile.get());
                    SecretPlacement.warning(configDir(), secret)
                            .ifPresent(spec.commandLine().getErr()::println);
                    value = io.fginc.syncr.engine.PassphraseFiles.read(passwordFile.get());
                } else {
                    value = Passphrase.read(passwordFile, "Password for " + String.join(", ", origins));
                }
                if (value.length < io.fginc.syncr.ui.WebUi.PASSWORD_MINIMUM_LENGTH) {
                    java.util.Arrays.fill(value, '\0');
                    throw new CommandLine.ParameterException(
                            spec.commandLine(),
                            "the web interface password must be at least "
                                    + io.fginc.syncr.ui.WebUi.PASSWORD_MINIMUM_LENGTH + " characters");
                }
                return value;
            }
        }

        static void print(CommandSpec spec, java.util.List<String> reply) {
            java.io.PrintWriter out = spec.commandLine().getOut();
            reply.stream().skip(1).forEach(out::println);
            String first = reply.getFirst();
            if (first.length() > "OK ".length()) {
                out.println(first.substring("OK ".length()));
            }
        }

        /** Shared by run and start: which roots have everything the daemon needs. */
        static final class Hosting {
            static io.fginc.syncr.engine.Daemon start(
                    io.fginc.syncr.engine.Roots roots,
                    io.fginc.syncr.engine.Daemon.PassphraseSource source,
                    java.io.PrintWriter log)
                    throws java.io.IOException {
                io.fginc.syncr.engine.RootSession.Listener listener = new io.fginc.syncr.engine.RootSession.Listener() {
                    private String at(io.fginc.syncr.engine.Workspace ws) {
                        return java.time.LocalTime.now().withNano(0) + " "
                                + (ws == null ? "daemon" : ws.root().getFileName());
                    }

                    @Override
                    public void published(
                            io.fginc.syncr.engine.Workspace ws, io.fginc.syncr.engine.Publisher.Outcome o) {
                        if (o.published()) {
                            log.printf(
                                    "%s: published commit %s (%d files, %d directories, %d deletions)%n",
                                    at(ws),
                                    o.seq().map(String::valueOf).orElse("-"),
                                    o.files(),
                                    o.directories(),
                                    o.tombstones());
                        } else if (!"NOTHING_TO_PUBLISH".equals(o.state())) {
                            log.printf("%s: publication %s%n", at(ws), o.state());
                        }
                        log.flush();
                    }

                    @Override
                    public void pulled(
                            io.fginc.syncr.engine.Workspace ws,
                            io.fginc.syncr.engine.Indexer.PollReport poll,
                            io.fginc.syncr.engine.Applier.Report applied) {
                        if (poll.indexed()
                                        + applied.applied()
                                        + applied.deleted()
                                        + applied.directories()
                                        + applied.localChanges()
                                > 0) {
                            log.printf(
                                    "%s: indexed %d commits, applied %d files, %d deletions, %d directories, %d kept local changes%n",
                                    at(ws),
                                    poll.indexed(),
                                    applied.applied(),
                                    applied.deleted(),
                                    applied.directories(),
                                    applied.localChanges());
                            applied.notes().forEach(n -> log.println("  ! " + n));
                            log.flush();
                        }
                    }

                    @Override
                    public void note(io.fginc.syncr.engine.Workspace ws, String note) {
                        log.println(at(ws) + ": " + note);
                        log.flush();
                    }
                };
                return io.fginc.syncr.engine.Daemon.start(configDir(), roots, source, listener);
            }
        }

        @Command(
                name = "run",
                description =
                        "Run the daemon in the foreground until interrupted; prompts for passphrases the registry does not name a file for.")
        static final class Run implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--no-prompt", description = "Never prompt; roots without a passphrase file are skipped.")
            boolean noPrompt;

            @Option(
                    names = "--ui",
                    negatable = true,
                    description = "Serve the web UI (default). --no-ui does not, whatever the configuration file says.")
            Boolean ui;

            @Option(
                    names = "--ui-port",
                    paramLabel = "<port>",
                    description =
                            "Port for the web UI on 127.0.0.1; 0 picks a free one. 'syncr ui' prints the address.")
            Integer uiPort;

            @Option(
                    names = "--ui-origin",
                    paramLabel = "<origin>",
                    description = "Also serve the web UI to a page at this origin, e.g. https://host.example.ts.net: "
                            + "the local reverse proxy that publishes the UI to a private network. Repeatable. "
                            + "The server still binds 127.0.0.1 only, and this address needs --ui-password-file.")
            java.util.List<String> uiOrigins = new java.util.ArrayList<>();

            @Option(
                    names = "--ui-password-file",
                    paramLabel = "<file>",
                    description = "File holding the password for the published address; required with --ui-origin. "
                            + "Read once at startup. Without it, and with a console, the daemon prompts.")
            java.nio.file.Path uiPasswordFile;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                Settings settings = Settings.of(spec, ui, uiPort, uiOrigins, uiPasswordFile);
                char[] uiPassword = settings.password(spec);
                io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir());
                io.fginc.syncr.engine.Daemon.PassphraseSource source = entry -> {
                    if (noPrompt || System.console() == null) {
                        return java.util.Optional.empty();
                    }
                    try {
                        return java.util.Optional.of(
                                Passphrase.read(java.util.Optional.empty(), "Passphrase for " + entry.root()));
                    } catch (java.io.IOException | IllegalStateException e) {
                        return java.util.Optional.empty();
                    }
                };
                java.util.concurrent.CountDownLatch closed = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.atomic.AtomicReference<io.fginc.syncr.engine.Daemon> ref =
                        new java.util.concurrent.atomic.AtomicReference<>();
                java.util.concurrent.atomic.AtomicInteger exit = new java.util.concurrent.atomic.AtomicInteger(Exit.OK);
                java.util.Optional<ProgramWatch> watch = LoginService.supported() && About.nativeImage()
                        ? LoginService.executable()
                                .map(program -> new ProgramWatch(program, About.version(), ProgramWatch::versionOf))
                        : java.util.Optional.empty();
                io.fginc.syncr.engine.Daemon.programVersion(About.version());
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    io.fginc.syncr.engine.Daemon d = ref.get();
                    if (d != null) {
                        d.close();
                    }
                    try {
                        closed.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                try (io.fginc.syncr.engine.Daemon daemon = Hosting.start(roots, source, out);
                        io.fginc.syncr.ui.WebUi web = !settings.ui()
                                ? null
                                : io.fginc.syncr.ui.WebUi.start(
                                        daemon,
                                        configDir(),
                                        new io.fginc.syncr.ui.WebUi.Options(
                                                settings.port(),
                                                settings.origins(),
                                                uiPassword,
                                                settings.passwordFile().orElse(null)),
                                        Startup::configure,
                                        Dropbox::authorize)) {
                    ref.set(daemon);
                    if (web != null) {
                        web.urls().forEach(u -> out.println("web ui: " + u));
                    }
                    out.printf(
                            "syncr daemon pid %d: hosting %d roots (%s); control socket %s%n",
                            ProcessHandle.current().pid(),
                            daemon.sessions().size(),
                            configDir().resolve(io.fginc.syncr.engine.Roots.FILE_NAME),
                            configDir().resolve(io.fginc.syncr.engine.Daemon.SOCKET));
                    daemon.unopened().forEach(u -> out.println("  ! " + u.root() + ": " + u.reason()));
                    if (daemon.sessions().isEmpty() && daemon.unopened().isEmpty()) {
                        out.println(
                                "  no roots registered yet: 'syncr init' and 'syncr connect' register folders, or use 'syncr daemon add'");
                    }
                    out.flush();
                    DaemonUpdate.clear(configDir());
                    watch.ifPresent(w -> Thread.ofVirtual().start(() -> follow(w, daemon, out, exit)));
                    daemon.awaitStop();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    closed.countDown();
                }
                return exit.get();
            }

            /**
             * Hands over to the version that replaced this program, for as long as the daemon runs.
             * The next version does it with {@code daemon update}; a daemon that is launchd's own
             * process ends with a failure status instead, which is what has launchd start it again.
             */
            private void follow(
                    ProgramWatch watch,
                    io.fginc.syncr.engine.Daemon daemon,
                    java.io.PrintWriter out,
                    java.util.concurrent.atomic.AtomicInteger exit) {
                Path program = watch.program();
                while (daemon.running()) {
                    try {
                        Thread.sleep(ProgramWatch.INTERVAL);
                        switch (watch.look()) {
                            case SAME -> {}
                            case GONE -> {
                                out.println(program + " was removed; closing the daemon that ran from it");
                                out.flush();
                                daemon.stop();
                            }
                            case BROKEN ->
                                tell(
                                        daemon,
                                        out,
                                        program + " was replaced, but the new one does not run; the daemon stays on"
                                                + " syncr " + About.version());
                            case REPLACED -> replaced(program, daemon, out, exit);
                        }
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (java.io.IOException | RuntimeException failure) {
                        tell(daemon, out, "cannot restart as the installed version: " + failure.getMessage());
                    }
                }
            }

            private static void replaced(
                    Path program,
                    io.fginc.syncr.engine.Daemon daemon,
                    java.io.PrintWriter out,
                    java.util.concurrent.atomic.AtomicInteger exit)
                    throws java.io.IOException, InterruptedException {
                String version = ProgramWatch.versionOf(program).orElse("");
                var self = DaemonUpdate.running(configDir());
                if (version.isEmpty() || self.isEmpty()) {
                    tell(daemon, out, program + " was replaced; restart the daemon to run the new version");
                    return;
                }
                var decision = DaemonUpdate.decide(program, version, self.get());
                if (decision.verdict() != DaemonUpdate.Verdict.REPLACE) {
                    tell(daemon, out, decision.why());
                    return;
                }
                out.println(decision.why());
                out.flush();
                if (self.get().job().isPresent()) {
                    DaemonUpdate.restarting(configDir(), version, self.get().job());
                    exit.set(Exit.RESTART);
                    daemon.stop();
                    return;
                }
                java.nio.file.Path log = configDir().resolve("daemon.log");
                long before = java.nio.file.Files.exists(log) ? java.nio.file.Files.size(log) : 0;
                Process update = new ProcessBuilder(program.toString(), "daemon", "update")
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                        .start();
                update.getOutputStream().close();
                if (update.waitFor() != Exit.OK) {
                    tell(
                            daemon,
                            out,
                            "syncr " + version + " is installed, but the daemon still runs syncr " + About.version()
                                    + ": "
                                    + DaemonUpdate.lastLine(log, before).orElse("the restart failed"));
                }
            }

            private static void tell(io.fginc.syncr.engine.Daemon daemon, java.io.PrintWriter out, String note) {
                daemon.updateNote(note);
                out.println(note);
                out.flush();
            }
        }

        @Command(
                name = "start",
                description = "Start the daemon in the background (a detached 'syncr daemon run --no-prompt').")
        static final class Start implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(
                    names = "--ui",
                    negatable = true,
                    description = "Serve the web UI (default). --no-ui does not, whatever the configuration file says.")
            Boolean ui;

            @Option(
                    names = "--ui-port",
                    paramLabel = "<port>",
                    description = "Port for the web UI on 127.0.0.1; 0 picks a free one.")
            Integer uiPort;

            @Option(
                    names = "--ui-origin",
                    paramLabel = "<origin>",
                    description =
                            "Also serve the web UI to a page at this origin (the local reverse proxy that publishes "
                                    + "the UI to a private network). Repeatable; needs --ui-password-file.")
            java.util.List<String> uiOrigins = new java.util.ArrayList<>();

            @Option(
                    names = "--ui-password-file",
                    paramLabel = "<file>",
                    description = "File holding the password for the published address; required with --ui-origin.")
            java.nio.file.Path uiPasswordFile;

            @Override
            public Integer call() throws java.io.IOException, InterruptedException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                Settings settings = Settings.of(spec, ui, uiPort, uiOrigins, uiPasswordFile);
                settings.passwordFile().ifPresent(file -> {
                    if (!java.nio.file.Files.isReadable(file)) {
                        throw new CommandLine.ParameterException(
                                spec.commandLine(), "--ui-password-file: cannot read " + file);
                    }
                });
                if (io.fginc.syncr.engine.Daemon.connect(configDir()).isPresent()) {
                    out.println("a daemon is already running; 'syncr status' shows what it hosts");
                    return Exit.OK;
                }
                java.nio.file.Path dir = io.fginc.syncr.engine.Roots.ensureConfigDirectory(configDir());
                java.nio.file.Path log = dir.resolve("daemon.log");
                long before = java.nio.file.Files.exists(log) ? java.nio.file.Files.size(log) : 0;
                String executable = ProcessHandle.current().info().command().orElse("java");
                java.util.List<String> command = relaunch(
                        About.nativeImage(),
                        executable,
                        System.getProperty("java.class.path"),
                        System.getProperty("syncr.config"),
                        ui,
                        uiPort,
                        uiOrigins,
                        uiPasswordFile);
                Process process = new ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                        .redirectInput(ProcessBuilder.Redirect.PIPE)
                        .start();
                process.getOutputStream().close();
                long deadline = System.currentTimeMillis() + 15_000;
                while (System.currentTimeMillis() < deadline) {
                    java.util.Optional<io.fginc.syncr.engine.Daemon.Client> client =
                            io.fginc.syncr.engine.Daemon.connect(configDir());
                    if (client.isPresent()) {
                        print(spec, client.get().call("status"));
                        java.util.List<String> addresses = uiAddresses(settings);
                        for (int i = 0; i < addresses.size(); i++) {
                            out.println("web ui: " + addresses.get(i) + (i == 0 ? "  (syncr ui --open)" : ""));
                        }
                        out.println("log: " + log);
                        return Exit.OK;
                    }
                    if (!process.isAlive()) {
                        // Another start can win; its daemon serves the same folders.
                        if (io.fginc.syncr.engine.Daemon.connect(configDir()).isPresent()) continue;
                        spec.commandLine()
                                .getErr()
                                .println("syncr daemon start: the daemon exited"
                                        + DaemonUpdate.lastLine(log, before)
                                                .map(line -> " (" + line + ")")
                                                .orElse("")
                                        + "; see " + log);
                        return Exit.FAILURE;
                    }
                    Thread.sleep(200);
                }
                spec.commandLine()
                        .getErr()
                        .println("syncr daemon start: no answer on the control socket after 15 s; see " + log);
                return Exit.FAILURE;
            }

            /**
             * The control socket answers before the web server has written its address, and
             * deriving the published entrance's password verifier widens that gap enough to
             * see. Waiting for the file beats printing nothing where the address belongs.
             */
            private java.util.List<String> uiAddresses(Settings settings) throws InterruptedException {
                if (!settings.ui()) {
                    return java.util.List.of();
                }
                long deadline = System.currentTimeMillis() + 5_000;
                while (true) {
                    java.util.List<String> addresses = Ui.urls(configDir());
                    if (!addresses.isEmpty() || System.currentTimeMillis() > deadline) {
                        return addresses;
                    }
                    Thread.sleep(100);
                }
            }

            /**
             * Command that detaches {@code daemon run --no-prompt}. A native image re-execs
             * itself; the JVM re-launches {@code java -cp …}. It carries what the command line
             * named and nothing else: the child reads the same configuration file, so forwarding
             * the merged values would freeze them into a process that outlives the shell that
             * typed them.
             */
            static java.util.List<String> relaunch(
                    boolean nativeImage,
                    String executable,
                    String classPath,
                    String configProperty,
                    Boolean ui,
                    Integer uiPort,
                    java.util.List<String> uiOrigins,
                    java.nio.file.Path uiPasswordFile) {
                java.util.List<String> command = new java.util.ArrayList<>();
                command.add(executable);
                if (configProperty != null && !configProperty.isBlank()) {
                    command.add("-Dsyncr.config=" + configProperty);
                }
                if (nativeImage) {
                    command.add("daemon");
                    command.add("run");
                    command.add("--no-prompt");
                } else {
                    command.add("-cp");
                    command.add(classPath == null ? "" : classPath);
                    command.add(SyncrCli.class.getName());
                    command.add("daemon");
                    command.add("run");
                    command.add("--no-prompt");
                }
                if (ui != null) {
                    command.add(ui ? "--ui" : "--no-ui");
                }
                if (uiPort != null) {
                    command.add("--ui-port");
                    command.add(Integer.toString(uiPort));
                }
                for (String origin : uiOrigins) {
                    command.add("--ui-origin");
                    command.add(origin);
                }
                if (uiPasswordFile != null) {
                    command.add("--ui-password-file");
                    command.add(uiPasswordFile.toString());
                }
                return command;
            }
        }

        @Command(name = "install", description = "Start the daemon at every login, by installing a per-user service.")
        static final class Install implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--now", description = "Also start it immediately, without waiting for a login.")
            boolean now;

            @Option(names = "--force", description = "Replace a service definition that is already installed.")
            boolean force;

            @Option(names = "--print", description = "Write the service definition to stdout and install nothing.")
            boolean print;

            @Override
            public Integer call() throws java.io.IOException {
                if (!LoginService.supported()) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon install: only macOS for now; on Linux use the distribution's "
                                    + "service.sh install (docs/DISTRIBUTION.md)");
                    return Exit.FAILURE;
                }
                java.util.Optional<java.nio.file.Path> executable = LoginService.executable();
                if (executable.isEmpty()) {
                    // A jlink install is a shell script in front of java; a plist built from
                    // that records a runtime the next upgrade moves.
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon install: this syncr runs on a JVM, so there is no single "
                                    + "executable to start at login; use the distribution's service.sh install "
                                    + "(docs/DISTRIBUTION.md)");
                    return Exit.FAILURE;
                }
                java.nio.file.Path config = configDir();
                if (print) {
                    // The writer autoflushes on println only, and the definition ends with its
                    // own newline; printing it without the flush writes nothing at all.
                    spec.commandLine().getOut().print(LoginService.render(executable.get(), config));
                    spec.commandLine().getOut().flush();
                    return Exit.OK;
                }
                java.util.Optional<String> existing = LoginService.installedProgram();
                if (existing.isPresent() && !force) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon install: a service is already installed at "
                                    + LoginService.plist() + ", running " + existing.get()
                                    + "; --force replaces it");
                    return Exit.FAILURE;
                }
                LoginService.install(executable.get(), config);
                spec.commandLine()
                        .getOut()
                        .println("installed " + LoginService.plist() + "; syncr starts at every login");
                spec.commandLine()
                        .getOut()
                        .println("roots without a registered passphrase file stay unopened; "
                                + "register one with 'syncr daemon add'");
                if (now) {
                    LoginService.start();
                    spec.commandLine().getOut().println("started");
                }
                return Exit.OK;
            }
        }

        @Command(name = "uninstall", description = "Stop starting the daemon at login, leaving data untouched.")
        static final class Uninstall implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                if (!LoginService.supported()) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon uninstall: only macOS for now; on Linux use the "
                                    + "distribution's service.sh uninstall (docs/DISTRIBUTION.md)");
                    return Exit.FAILURE;
                }
                if (LoginService.installedProgram().isEmpty() && !LoginService.loaded()) {
                    spec.commandLine().getOut().println("no login service is installed");
                    return Exit.OK;
                }
                LoginService.uninstall();
                spec.commandLine()
                        .getOut()
                        .println("removed " + LoginService.plist()
                                + "; folders, repositories and configuration are untouched");
                return Exit.OK;
            }
        }

        @Command(
                name = "update",
                description =
                        "Restart the running daemon as this version, once this syncr replaced the one it runs. Does nothing when no daemon runs, when it already runs this version, or when it belongs to another installation.")
        static final class Update implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException, InterruptedException {
                java.util.Optional<Path> executable = LoginService.executable();
                if (!LoginService.supported() || !About.nativeImage() || executable.isEmpty()) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon update: only the native macOS program; run 'syncr daemon stop',"
                                    + " then 'syncr daemon start'");
                    return Exit.FAILURE;
                }
                return new DaemonUpdate(
                                configDir().toAbsolutePath(),
                                executable.get(),
                                spec.commandLine().getOut(),
                                spec.commandLine().getErr())
                        .run();
            }
        }

        @Command(name = "stop", description = "Stop the daemon after it closes every root.")
        static final class Stop implements java.util.concurrent.Callable<Integer> {
            /** Long enough for a daemon to close ordinary roots; a note, never a failure, after it. */
            static final long EXIT_DEADLINE_MS = 30_000;

            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                java.util.Optional<io.fginc.syncr.engine.Daemon.Client> client = client(spec, "daemon stop");
                if (client.isEmpty()) {
                    return Exit.FAILURE;
                }
                java.util.Optional<ProcessHandle> daemon = running();
                print(spec, client.get().call("stop"));
                if (daemon.isEmpty()) {
                    return Exit.OK;
                }
                // 'stop' is answered when the request is accepted, not when the daemon has gone:
                // closing its roots takes as long as it takes. Returning there would put the
                // shell's next 'daemon start' alongside a daemon that is still shutting
                // down, so this waits for the daemon to finish.
                long pid = daemon.get().pid();
                if (!awaitExit(() -> stillClosing(configDir(), pid, daemon.get()::isAlive), EXIT_DEADLINE_MS)) {
                    // Not a failure: the daemon accepted the stop and is closing on its own. A
                    // caller told otherwise abandons a shutdown that is going perfectly well.
                    spec.commandLine()
                            .getErr()
                            .println("syncr daemon stop: pid " + pid + " is still closing after "
                                    + EXIT_DEADLINE_MS / 1000 + " s; it finishes on its own, and "
                                    + configDir().resolve(io.fginc.syncr.engine.Daemon.PID)
                                    + " goes when it has");
                }
                return Exit.OK;
            }

            /**
             * Whether that daemon is still shutting down. The pid file is what the daemon itself
             * clears once it has closed every root, and it is the signal to trust: a process
             * handle for a pid this command does not own answers "alive" for a foreground
             * service's child that has exited and not been reaped, which would hold the wait
             * open for nothing. The liveness check remains for the other direction — a daemon
             * killed outright never clears its file, and waiting for it would be waiting for
             * ever.
             */
            static boolean stillClosing(
                    java.nio.file.Path configDir, long pid, java.util.function.BooleanSupplier alive) {
                java.nio.file.Path file = configDir.resolve(io.fginc.syncr.engine.Daemon.PID);
                try {
                    return java.nio.file.Files.isRegularFile(file)
                            && java.nio.file.Files.readString(file).trim().equals(Long.toString(pid))
                            && alive.getAsBoolean();
                } catch (java.io.IOException e) {
                    return false;
                }
            }

            /** The daemon this configuration directory names, if that process is still alive. */
            private static java.util.Optional<ProcessHandle> running() {
                java.nio.file.Path file = configDir().resolve(io.fginc.syncr.engine.Daemon.PID);
                try {
                    return ProcessHandle.of(Long.parseLong(
                                    java.nio.file.Files.readString(file).trim()))
                            .filter(ProcessHandle::isAlive);
                } catch (java.io.IOException | NumberFormatException e) {
                    return java.util.Optional.empty();
                }
            }

            /** True once {@code alive} says no, false if it never does before the deadline. */
            static boolean awaitExit(java.util.function.BooleanSupplier alive, long deadlineMs) {
                long deadline = System.currentTimeMillis() + deadlineMs;
                while (alive.getAsBoolean()) {
                    if (System.currentTimeMillis() >= deadline) {
                        return false;
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return !alive.getAsBoolean();
                    }
                }
                return true;
            }
        }

        abstract static class RootCommand implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--folder", paramLabel = "<folder>", description = "One root; all roots when absent.")
            java.nio.file.Path folder;

            abstract String verb();

            @Override
            public Integer call() throws java.io.IOException {
                java.util.Optional<io.fginc.syncr.engine.Daemon.Client> client = client(spec, "daemon " + verb());
                if (client.isEmpty()) {
                    return Exit.FAILURE;
                }
                String request = verb()
                        + (folder == null ? "" : " " + folder.toAbsolutePath().normalize());
                print(spec, client.get().call(request));
                return Exit.OK;
            }
        }

        @Command(
                name = "pause",
                description =
                        "Pause publishing, downloading and applying for one root or all roots until resume or the --for deadline, including across daemon restarts. Changes keep being noticed; an explicit sync still runs once.")
        static final class Pause extends RootCommand {
            @Option(
                    names = "--for",
                    paramLabel = "15m|1h|tomorrow",
                    description = "Resume after 15 minutes, an hour or at the next local midnight.")
            String period;

            @Override
            String verb() {
                if (period == null) return "pause";
                if (!java.util.Set.of("15m", "1h", "tomorrow").contains(period))
                    throw new CommandLine.ParameterException(spec.commandLine(), "--for requires 15m, 1h or tomorrow");
                return "pause-" + period;
            }
        }

        @Command(name = "resume", description = "Resume paused roots and poll them at once.")
        static final class Resume extends RootCommand {
            @Override
            String verb() {
                return "resume";
            }
        }

        @Command(
                name = "sync",
                description = "Pull and publish one root or all roots now, without waiting for the next poll.")
        static final class SyncNow extends RootCommand {
            @Override
            String verb() {
                return "sync";
            }
        }

        @Command(
                name = "verify",
                description = "Compare local file checksums to the checksum stored in the remote commit.")
        static final class VerifyNow extends RootCommand {
            @Override
            String verb() {
                return "verify";
            }
        }

        @Command(
                name = "verify-full",
                description = "Download current files from the store and check reconstructed checksums.")
        static final class VerifyFullNow extends RootCommand {
            @Override
            String verb() {
                return "verify-full";
            }
        }

        @Command(
                name = "repair",
                description =
                        "Republish current files whose store objects are missing or corrupt, from the local copies (same as 'syncr repair').")
        static final class RepairNow extends RootCommand {
            @Override
            String verb() {
                return "repair";
            }
        }

        @Command(name = "add", description = "Register a folder for the daemon (init and connect do this for you).")
        static final class Add implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Option(
                    names = "--passphrase-file",
                    paramLabel = "<file>",
                    description = "Read the passphrase from this file when the daemon starts.")
            java.nio.file.Path passphraseFile;

            @Option(
                    names = "--credentials-file",
                    paramLabel = "<file>",
                    description = "Provider credentials file (sftp).")
            java.nio.file.Path credentialsFile;

            @Override
            public Integer call() throws java.io.IOException {
                java.nio.file.Path root = folder.toAbsolutePath().normalize();
                if (!io.fginc.syncr.engine.Config.exists(root)) {
                    spec.commandLine().getErr().println("syncr daemon add: " + root + " is not a syncr root");
                    return Exit.FAILURE;
                }
                SecretPlacement.requireOutside(
                        configDir(), root, SecretPlacement.named(passphraseFile, credentialsFile));
                StorePlacement.requireApart(configDir(), root);
                register(root, passphraseFile, credentialsFile);
                spec.commandLine()
                        .getOut()
                        .println("registered " + root + " in "
                                + configDir().resolve(io.fginc.syncr.engine.Roots.FILE_NAME)
                                + (passphraseFile == null
                                        ? " (without a passphrase file: 'daemon run' will prompt, 'daemon start' will skip it)"
                                        : ""));
                io.fginc.syncr.engine.Daemon.connect(configDir()).ifPresent(client -> {
                    try {
                        print(spec, client.call("add " + root));
                    } catch (java.io.IOException | io.fginc.syncr.engine.EngineException e) {
                        spec.commandLine().getErr().println("the running daemon could not open it: " + e.getMessage());
                    }
                });
                // An existing root's rules are its own; this says what they come to, nothing more.
                Ignores.report(spec.commandLine().getOut(), root, false);
                return Exit.OK;
            }
        }

        @Command(name = "remove", description = "Unregister a folder; the folder and its repository are untouched.")
        static final class Remove implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Parameters(index = "0", paramLabel = "<folder>")
            java.nio.file.Path folder;

            @Override
            public Integer call() throws java.io.IOException {
                io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir());
                if (!roots.remove(folder)) {
                    spec.commandLine().getErr().println("syncr daemon remove: " + folder + " is not registered");
                    return Exit.FAILURE;
                }
                roots.save();
                java.nio.file.Path root = folder.toAbsolutePath().normalize();
                spec.commandLine().getOut().println("unregistered " + root);
                io.fginc.syncr.engine.Daemon.connect(configDir()).ifPresent(client -> {
                    try {
                        print(spec, client.call("remove " + root));
                    } catch (java.io.IOException | io.fginc.syncr.engine.EngineException e) {
                        spec.commandLine().getErr().println("the running daemon: " + e.getMessage());
                    }
                });
                return Exit.OK;
            }
        }

        @Command(
                name = "reset",
                description = "Unregister every folder from the daemon. Folders and repositories are untouched.")
        static final class Reset implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(names = "--missing-only", description = "Only unregister folders that no longer exist on disk.")
            boolean missingOnly;

            @Option(names = "--yes", description = "Do not ask; required when there is no terminal.")
            boolean yes;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                java.io.PrintWriter err = spec.commandLine().getErr();
                if (io.fginc.syncr.engine.Daemon.connect(configDir()).isPresent()) {
                    err.println("syncr daemon reset: stop the daemon first ('syncr daemon stop')");
                    return Exit.USAGE;
                }
                io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir());
                java.util.List<io.fginc.syncr.engine.Roots.Entry> going = roots.entries().stream()
                        .filter(e -> !missingOnly || !java.nio.file.Files.exists(e.root()))
                        .toList();
                if (going.isEmpty()) {
                    out.println("nothing to unregister (" + roots.file() + ")");
                    return Exit.OK;
                }
                for (io.fginc.syncr.engine.Roots.Entry e : going) {
                    out.println("  " + e.root() + (java.nio.file.Files.exists(e.root()) ? "" : "  (folder is gone)"));
                }
                out.printf(
                        "%d of %d registered folders would be unregistered.%n",
                        going.size(), roots.entries().size());
                // This only edits the registry. Saying so matters: someone reaching for a
                // command called "reset" is usually worried about losing data.
                out.println("Folders, repositories and their history are not touched; only the daemon's list.");
                if (!yes) {
                    java.io.Console console = System.console();
                    if (console == null) {
                        err.println("syncr daemon reset: no terminal to confirm at; pass --yes");
                        return Exit.USAGE;
                    }
                    String answer = console.readLine("Unregister them? [y/N] ");
                    if (answer == null || !answer.trim().equalsIgnoreCase("y")) {
                        out.println("left alone");
                        return Exit.OK;
                    }
                }
                java.nio.file.Path backup = roots.file()
                        .resolveSibling(roots.file().getFileName() + ".bak-"
                                + java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
                                        .withZone(java.time.ZoneId.systemDefault())
                                        .format(java.time.Instant.now()));
                if (java.nio.file.Files.exists(roots.file())) {
                    // Two resets in the same second must not fail on a name collision; the
                    // newer list is the one worth keeping anyway.
                    java.nio.file.Files.copy(roots.file(), backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                for (io.fginc.syncr.engine.Roots.Entry e : going) {
                    roots.remove(e.root());
                }
                roots.save();
                out.printf(
                        "unregistered %d; %d left%n",
                        going.size(), roots.entries().size());
                if (java.nio.file.Files.exists(backup)) out.println("previous list: " + backup);
                out.println("re-register a folder with 'syncr daemon add <folder>'");
                return Exit.OK;
            }
        }

        @Command(name = "list", description = "List the registered folders.")
        static final class ListRoots implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Override
            public Integer call() throws java.io.IOException {
                io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir());
                java.io.PrintWriter out = spec.commandLine().getOut();
                if (roots.entries().isEmpty()) {
                    out.println("no folders registered (" + roots.file() + ")");
                    return Exit.OK;
                }
                for (io.fginc.syncr.engine.Roots.Entry e : roots.entries()) {
                    out.println(e.root()
                            + (e.passphraseFile()
                                    .map(f -> "  passphrase-file " + f)
                                    .orElse("  (prompts for the passphrase)"))
                            + (e.credentialsFile()
                                    .map(f -> "  credentials-file " + f)
                                    .orElse("")));
                }
                return Exit.OK;
            }
        }

        /** Registers a root for the daemon; called by init, connect and add. */
        // A newly initialized root must be closed before its daemon opens the database.
        static void attachRegistered(CommandSpec spec, Path folder, Path passphrase) throws java.io.IOException {
            if (passphrase == null) {
                spec.commandLine()
                        .getOut()
                        .println("continuous sync needs a registered passphrase file (syncr daemon add)");
                return;
            }
            var client = io.fginc.syncr.engine.Daemon.connect(configDir());
            if (client.isPresent())
                print(spec, client.get().call("add " + folder.toAbsolutePath().normalize()));
        }

        static void register(
                java.nio.file.Path root, java.nio.file.Path passphraseFile, java.nio.file.Path credentialsFile)
                throws java.io.IOException {
            io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir());
            io.fginc.syncr.engine.Config.loadReadOnly(root);
            roots.put(new io.fginc.syncr.engine.Roots.Entry(
                    root,
                    java.util.Optional.ofNullable(passphraseFile),
                    java.util.Optional.ofNullable(credentialsFile)));
            roots.save();
        }
    }

    @Command(
            name = "status",
            description =
                    "What the daemon is doing: watched directories, pending signals, polls, conflicts, unopened roots.")
    static final class Status implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(names = "--folder", paramLabel = "<folder>", description = "Only this root.")
        java.nio.file.Path folder;

        @Option(names = "--all", description = "Show every folder, even from inside one.")
        boolean all;

        @Option(names = "--json", description = "Machine-readable output.")
        boolean json;

        @Override
        public Integer call() throws java.io.IOException {
            if (all && folder != null)
                throw new CommandLine.ParameterException(spec.commandLine(), "choose --all or --folder");
            Path target = all
                    ? null
                    : folder != null
                            ? folder.toAbsolutePath().normalize()
                            : FolderContext.enclosing(Path.of(".")).orElse(null);
            var client = Daemon.client(spec, "status");
            var out = spec.commandLine().getOut();
            if (client.isEmpty()) {
                // Installers rely on a nonzero exit while stopped, even inside a managed folder.
                if (target != null && io.fginc.syncr.engine.Config.exists(target)) {
                    String name = target.toString();
                    out.println(
                            json
                                    ? "{\"daemon\":false,\"root\":" + io.fginc.syncr.engine.Daemon.quote(name)
                                            + ",\"remote\":null}"
                                    : name + "  daemon stopped, remote status unknown");
                } else if (json) out.println("{\"daemon\":false}");
                return Exit.FAILURE;
            }
            String request = json ? "status-json" : "status";
            if (target != null)
                request = "folder-" + request + " " + io.fginc.syncr.engine.FolderAction.encode(target.toString());
            var reply = client.get().send(request);
            if (reply.isEmpty() || !reply.getFirst().equals("OK")) {
                spec.commandLine().getErr().println(reply.isEmpty() ? "no status response" : reply.getFirst());
                if (json) out.println("{\"error\":\"status unavailable\"}");
                return Exit.FAILURE;
            }
            reply.stream().skip(1).forEach(out::println);
            if (!json && target == null) {
                Ui.url(Daemon.configDir())
                        .ifPresent(u -> out.println("web ui: " + u + "  (syncr ui prints the login link)"));
            }
            return Exit.OK;
        }
    }

    @Command(
            name = "dropbox",
            description = "Dropbox account setup.",
            subcommands = {Dropbox.Login.class})
    static final class Dropbox implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Override
        public Integer call() {
            throw new CommandLine.ParameterException(spec.commandLine(), "Missing required subcommand: login");
        }

        /**
         * A sign-in for the web UI. The browser brings the answer back with syncr's own app; with
         * another app key, or when the ports are taken, the person pastes a code.
         */
        static io.fginc.syncr.ui.WebUi.Authorization authorize(String appKey) {
            var browser = browserLogin(appKey);
            if (browser.isPresent()) {
                var token = browser.get()
                        .answer()
                        .thenApply(io.fginc.syncr.storage.dropbox.DropboxLogin.Granted::refreshToken);
                token.whenComplete((granted, failure) -> browser.get().close());
                return new io.fginc.syncr.ui.WebUi.Authorization(browser.get().url(), token, null);
            }
            var login = io.fginc.syncr.storage.dropbox.DropboxLogin.begin(appKey);
            return new io.fginc.syncr.ui.WebUi.Authorization(
                    login.url(),
                    new java.util.concurrent.CompletableFuture<>(),
                    code -> login.finish(code).refreshToken());
        }

        private static java.util.Optional<io.fginc.syncr.storage.dropbox.DropboxBrowserLogin> browserLogin(
                String appKey) {
            boolean own = io.fginc.syncr.storage.dropbox.DropboxLogin.keyFor(appKey)
                    .equals(io.fginc.syncr.storage.dropbox.DropboxLogin.APP_KEY);
            return own ? io.fginc.syncr.storage.dropbox.DropboxBrowserLogin.open() : java.util.Optional.empty();
        }

        @Command(
                name = "login",
                description =
                        "Sign in to Dropbox in the browser and write the credentials that --backend dropbox needs to a file.")
        static final class Login implements java.util.concurrent.Callable<Integer> {
            @Spec
            CommandSpec spec;

            @Option(
                    names = "--app-key",
                    paramLabel = "<key>",
                    description =
                            "Use a Dropbox app of your own, from https://www.dropbox.com/developers/apps, instead of syncr's.")
            String appKey;

            @Option(
                    names = "--credentials-file",
                    required = true,
                    paramLabel = "<file>",
                    description =
                            "Where to write appKey and refreshToken (owner-only). Pass the same file to init/connect/sync.")
            Path credentialsFile;

            @Option(
                    names = "--paste-code",
                    description =
                            "Paste a code from Dropbox instead of waiting for the browser. For a computer without one: open the address on another.")
            boolean pasteCode;

            @Mixin
            NoSecretArguments secrets;

            @Override
            public Integer call() throws java.io.IOException {
                java.io.PrintWriter out = spec.commandLine().getOut();
                if (secrets.rejected()) {
                    spec.commandLine().getErr().println("syncr dropbox login: " + NoSecretArguments.MESSAGE);
                    return Exit.USAGE;
                }
                SecretPlacement.requireOutside(Daemon.configDir(), SecretPlacement.named(null, credentialsFile));
                io.fginc.syncr.storage.dropbox.DropboxLogin.Granted granted;
                try {
                    var browser = pasteCode
                            ? java.util.Optional.<io.fginc.syncr.storage.dropbox.DropboxBrowserLogin>empty()
                            : browserLogin(appKey);
                    granted = browser.isPresent() ? inBrowser(browser.get(), out) : pasted(out);
                } catch (io.fginc.syncr.storage.spi.StorageException e) {
                    spec.commandLine().getErr().println("syncr dropbox login: " + e.getMessage());
                    return Exit.FAILURE;
                }
                java.util.Properties p = new java.util.Properties();
                if (java.nio.file.Files.isRegularFile(credentialsFile)) {
                    try (java.io.InputStream in = java.nio.file.Files.newInputStream(credentialsFile)) {
                        p.load(in);
                    }
                }
                p.setProperty("appKey", io.fginc.syncr.storage.dropbox.DropboxLogin.keyFor(appKey));
                p.setProperty("refreshToken", granted.refreshToken());
                try (java.io.OutputStream o = java.nio.file.Files.newOutputStream(credentialsFile)) {
                    p.store(o, "Dropbox credentials for syncr; keep private");
                }
                try {
                    java.nio.file.Files.setPosixFilePermissions(
                            credentialsFile,
                            java.util.Set.of(
                                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
                } catch (UnsupportedOperationException ignored) {
                    // Windows
                }
                out.println("authorized"
                        + granted.accountId().map(a -> " as account " + a).orElse("") + "; wrote " + credentialsFile);
                out.println("next: syncr init <folder> --backend dropbox --location "
                        + io.fginc.syncr.storage.dropbox.DropboxLogin.DEFAULT_ROOT + " --credentials-file "
                        + credentialsFile);
                return Exit.OK;
            }

            private static io.fginc.syncr.storage.dropbox.DropboxLogin.Granted inBrowser(
                    io.fginc.syncr.storage.dropbox.DropboxBrowserLogin login, java.io.PrintWriter out) {
                try (login) {
                    out.println(
                            "Allow access in the browser, where Dropbox calls syncr YourSyncr. If no page opens, use this address:");
                    out.println("   " + login.url());
                    out.println("No browser here? Stop with Ctrl+C and add --paste-code.");
                    out.flush();
                    Ui.browse(login.url());
                    return login.answer().join();
                } catch (java.util.concurrent.CompletionException e) {
                    if (e.getCause() instanceof io.fginc.syncr.storage.spi.StorageException why) throw why;
                    throw e;
                }
            }

            private io.fginc.syncr.storage.dropbox.DropboxLogin.Granted pasted(java.io.PrintWriter out)
                    throws java.io.IOException {
                var login = io.fginc.syncr.storage.dropbox.DropboxLogin.begin(appKey);
                out.println("1. Open this address in a browser, signed in to the Dropbox account to use:");
                out.println("   " + login.url());
                out.println("2. Click Allow, then paste the code Dropbox shows.");
                out.print("Code: ");
                out.flush();
                String code = new java.io.BufferedReader(
                                new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8))
                        .readLine();
                if (code == null || code.isBlank()) {
                    throw new io.fginc.syncr.storage.spi.StorageException(
                            io.fginc.syncr.storage.spi.FailureKind.AUTH_REQUIRED, "no code was given");
                }
                return login.finish(code);
            }
        }
    }

    @Command(
            name = "ui",
            description = "Print a one-use web UI link (valid for 60 seconds), or open it in the browser.")
    static final class Ui implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(names = "--open", description = "Open the address in the default browser.")
        boolean open;

        enum Page {
            needs,
            log
        }

        @Option(names = "--page", description = "Open Needs you or Log from a desktop notification.")
        Page page;

        /** The UI address if a daemon runs and serves one. */
        static java.util.Optional<String> url(java.nio.file.Path configDir) {
            java.nio.file.Path file = configDir.resolve(io.fginc.syncr.ui.WebUi.URL_FILE);
            if (!java.nio.file.Files.isRegularFile(file)
                    || io.fginc.syncr.engine.Daemon.connect(configDir).isEmpty()) {
                return java.util.Optional.empty();
            }
            try {
                return java.util.Optional.of(
                        java.nio.file.Files.readString(file).trim().split("[?]", 2)[0]);
            } catch (java.io.IOException e) {
                return java.util.Optional.empty();
            }
        }

        /**
         * The loopback address first, then each published address: the one to type on the other
         * device, which carries no token because it asks for the password. Empty when no daemon
         * serves a UI.
         */
        static java.util.List<String> urls(java.nio.file.Path configDir) {
            java.util.Optional<String> loopback = url(configDir);
            if (loopback.isEmpty()) {
                return java.util.List.of();
            }
            java.util.List<String> all = new java.util.ArrayList<>();
            all.add(loopback.get());
            java.nio.file.Path origins = configDir.resolve(io.fginc.syncr.ui.WebUi.ORIGINS_FILE);
            try {
                if (java.nio.file.Files.isRegularFile(origins)) {
                    java.nio.file.Files.readAllLines(origins).stream()
                            .map(String::trim)
                            .filter(o -> !o.isEmpty())
                            .forEach(o -> all.add(o + "/"));
                }
            } catch (java.io.IOException ignored) {
                // the loopback address is still the answer
            }
            return java.util.List.copyOf(all);
        }

        static java.util.List<String> browserCommand(String platform, String link) {
            String os = platform.toLowerCase(java.util.Locale.ROOT);
            if (os.contains("mac") || os.equals("darwin")) return java.util.List.of("open", link);
            if (os.contains("win")) return java.util.List.of("rundll32", "url.dll,FileProtocolHandler", link);
            return java.util.List.of("xdg-open", link);
        }

        /** Opens the link in the default browser; false when there is none to open it with. */
        static boolean browse(String link) {
            try {
                return new ProcessBuilder(browserCommand(System.getProperty("os.name", ""), link))
                                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                                .redirectError(ProcessBuilder.Redirect.DISCARD)
                                .start()
                                .waitFor()
                        == 0;
            } catch (java.io.IOException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        static java.util.Optional<String> login(Path config) throws java.io.IOException {
            var client = io.fginc.syncr.engine.Daemon.connect(config);
            if (client.isEmpty()) return java.util.Optional.empty();
            var reply = client.get().send("ui-login");
            if (reply.size() != 2
                    || !reply.getFirst().equals("OK")
                    || !reply.getLast().matches("http://127[.]0[.]0[.]1:[0-9]{1,5}/[?]code=[A-Za-z0-9_-]{43}")) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(reply.getLast());
        }

        @Override
        public Integer call() throws java.io.IOException, InterruptedException {
            Path config = Daemon.configDir();
            if (open && io.fginc.syncr.engine.Daemon.connect(config).isEmpty()) {
                if (!io.fginc.syncr.engine.DaemonConfig.load(config).ui()) {
                    spec.commandLine().getErr().println("syncr ui: web UI is disabled in daemon.properties");
                    return Exit.FAILURE;
                }
                var start = new Daemon.Start();
                start.spec = spec;
                if (start.call() != Exit.OK) return Exit.FAILURE;
            }
            java.util.Optional<String> url = login(config);
            if (open && url.isEmpty()) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (url.isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                    url = login(config);
                }
            }
            if (url.isEmpty()) {
                spec.commandLine()
                        .getErr()
                        .println("syncr ui: no daemon with a web UI is running (start one with 'syncr daemon start')");
                return Exit.FAILURE;
            }
            if (!open) {
                spec.commandLine().getOut().println(url.get());
                urls(config).stream().skip(1).forEach(spec.commandLine().getOut()::println);
            }
            if (open) {
                if (!browse(url.get() + (page == null ? "" : "#" + page.name()))) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr ui: could not open a browser; run syncr ui for a fresh link");
                    return Exit.FAILURE;
                }
            }
            return Exit.OK;
        }
    }

    @Command(
            name = "verify",
            description =
                    "Check that current files are still listed on the store and that local checksums match the remote commit. Use --full to download payloads and reconstruct.")
    static final class Verify implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--full",
                description = "Download current files from the remote store and check reconstructed checksums.")
        boolean full;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.VERIFY, Boolean.toString(full));
        }
    }

    @Command(
            name = "repair",
            description =
                    "Republish current files whose store objects are missing or corrupt, from the local copies. Damaged historical commits stay as they are.")
    static final class Repair implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(names = "--dry-run", description = "List current files that would be republished; do not upload.")
        boolean dryRun;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.REPAIR, Boolean.toString(dryRun));
        }
    }

    @Command(name = "history", description = "List the retained versions of a path, oldest first, with their parents.")
    static final class History implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Parameters(index = "0", paramLabel = "<path>", description = "Repository path, as in the folder.")
        String path;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.HISTORY, repository.file(path));
        }
    }

    @Command(
            name = "restore",
            description = "Rebuild the whole repository into an empty folder, or bring back one version of one path.")
    static final class Restore implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--into",
                paramLabel = "<dir>",
                description =
                        "Destination: an empty folder for a whole restore; for one version, the file lands at <dir>/<path> and history is untouched.")
        Path into;

        @Parameters(
                index = "0",
                arity = "0..1",
                paramLabel = "<path>",
                description = "One path to restore a version of; omit for the whole repository.")
        String path;

        @Option(
                names = "--version",
                paramLabel = "<version-id>",
                description = "The version to bring back (see 'syncr history').")
        String version;

        @Option(names = "--dry-run", description = "Say what would happen and stop.")
        boolean dryRun;

        @Option(
                names = "--allow-incomplete",
                description =
                        "Whole restore: when known changes are missing or refused, or the storage cannot be reached, restore the older state this device has and list what is missing.")
        boolean allowIncomplete;

        @Option(
                names = "--at",
                paramLabel = "<instant>",
                description =
                        "Copy the indexed state at an ISO date and time with offset, e.g. 2026-03-10T12:00:00Z. Preview with --dry-run.")
        String at;

        @Option(
                names = "--snapshot-id",
                paramLabel = "<id>",
                description = "With --at, fail if the selection differs from the preview.")
        String snapshotId;

        @Override
        public Integer call() throws java.io.IOException {
            if ((path == null) != (version == null)) {
                spec.commandLine().getErr().println("syncr restore: <path> and --version go together");
                return Exit.USAGE;
            }
            if (path != null && allowIncomplete) {
                spec.commandLine()
                        .getErr()
                        .println("syncr restore: --allow-incomplete is for a whole restore; a version is always exact");
                return Exit.USAGE;
            }
            if (path == null && into == null) {
                spec.commandLine()
                        .getErr()
                        .println("syncr restore: --into <empty dir> is required for a whole restore");
                return Exit.USAGE;
            }
            if (at != null && (path != null || allowIncomplete) || snapshotId != null && at == null) {
                spec.commandLine()
                        .getErr()
                        .println(
                                "syncr restore: use --at <instant> --into <empty dir> [--dry-run] [--snapshot-id <id>]");
                return Exit.USAGE;
            }
            if (at != null) {
                try {
                    java.time.Instant.parse(at);
                } catch (java.time.format.DateTimeParseException invalid) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr restore: include a date, time and offset, e.g. 2026-03-10T12:00:00Z");
                    return Exit.USAGE;
                }
                return repository.execute(
                        spec,
                        FolderAction.SNAPSHOT,
                        at,
                        into.toAbsolutePath().normalize().toString(),
                        Boolean.toString(dryRun),
                        snapshotId);
            }
            return repository.execute(
                    spec,
                    FolderAction.RESTORE,
                    repository.file(path),
                    version,
                    into == null ? null : into.toAbsolutePath().normalize().toString(),
                    Boolean.toString(dryRun),
                    Boolean.toString(allowIncomplete));
        }
    }
}
