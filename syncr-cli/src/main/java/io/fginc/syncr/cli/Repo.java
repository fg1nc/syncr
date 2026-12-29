package io.fginc.syncr.cli;

import io.fginc.syncr.cli.SyncrCli.Daemon;
import io.fginc.syncr.cli.SyncrCli.RepositoryOptions;
import io.fginc.syncr.engine.FolderAction;
import io.fginc.syncr.engine.SecretPlacement;
import io.fginc.syncr.engine.StorePlacement;
import io.fginc.syncr.filesystem.IgnoreRules;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

@Command(
        name = "repo",
        description = "Repository maintenance: checkpoints, recovery kit, rebuild, members, collection.",
        subcommands = {
            Capacity.class,
            Repo.Checkpoint.class,
            Repo.Checkpoints.class,
            Repo.Kit.class,
            Repo.Rebuild.class,
            Repo.Members.class,
            Repo.Retire.class,
            Repo.PassphraseUpdate.class,
            Repo.Gc.class,
            Repo.Recreate.class,
            Repo.Switch.class
        })
final class Repo implements java.util.concurrent.Callable<Integer> {
    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        throw new CommandLine.ParameterException(
                spec.commandLine(),
                "Missing required subcommand: capacity, checkpoint, checkpoints, kit, rebuild, members, retire, passphrase, gc or recreate");
    }

    @Command(
            name = "checkpoint",
            description =
                    "Write a checkpoint of everything this device has published, so another one reads it instead of every commit. The daemon does it by itself every 50 commits.")
    static final class Checkpoint implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.CHECKPOINT);
        }
    }

    @Command(
            name = "checkpoints",
            description = "List the checkpoints on the repository, the latest of each device first.")
    static final class Checkpoints implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.CHECKPOINTS);
        }
    }

    @Command(
            name = "kit",
            description =
                    "Write the recovery kit of a folder: repository id and backend configuration (no secrets). With the passphrase and, for remote backends, the credentials file it rebuilds the folder anywhere.")
    static final class Kit implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(
                names = "--folder",
                paramLabel = "<folder>",
                description = "Managed root; defaults to the enclosing syncr folder.")
        Path folder;

        @Option(names = "--into", required = true, paramLabel = "<file>", description = "Where to write the kit.")
        Path into;

        @Override
        public Integer call() throws java.io.IOException {
            Path root = FolderContext.root(folder);
            if (!io.fginc.syncr.engine.Config.exists(root)) {
                spec.commandLine().getErr().println("syncr repo kit: " + root + " is not a syncr root");
                return Exit.FAILURE;
            }
            io.fginc.syncr.engine.Config config = io.fginc.syncr.engine.Config.loadConfigurationOnly(root);
            config.saveFile(into.toAbsolutePath().normalize());
            if (Files.isRegularFile(root.resolve(IgnoreRules.FILE_NAME), LinkOption.NOFOLLOW_LINKS)) {
                spec.commandLine()
                        .getOut()
                        .println(
                                "Save .syncrignore separately and restore it before rebuild. The kit excludes local rules.");
            }
            spec.commandLine()
                    .getOut()
                    .println("wrote " + into + " for repository " + config.repoId() + "; keep the passphrase"
                            + (config.providerId().equals("filesystem") ? "" : " and the credentials file")
                            + " elsewhere");
            return Exit.OK;
        }
    }

    @Command(
            name = "rebuild",
            description =
                    "Rebuild a folder's lost or corrupt state from the repository: a fresh actor joins, local files that already hold the current versions are adopted, missing ones are installed, differing ones are kept and published as siblings.")
    static final class Rebuild implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<folder>", description = "The folder, with or without its files.")
        Path folder;

        @Option(
                names = "--kit",
                paramLabel = "<file>",
                description =
                        "The recovery kit from 'syncr repo kit'; without it the folder's own configuration is used (a retired device joining again).")
        Path kit;

        @Option(names = "--passphrase-file", paramLabel = "<file>")
        Path passphraseFile;

        @Option(names = "--credentials-file", paramLabel = "<file>")
        Path credentialsFile;

        @Option(
                names = "--identity",
                paramLabel = "<key file>",
                description = "sftp: private key on this computer, when the one the kit names is not here.")
        Path identity;

        @Option(
                names = "--known-hosts",
                paramLabel = "<file>",
                description =
                        "sftp: known-hosts file on this computer; webdav/ftps: PKCS12/JKS trust store for a private CA. Needed when the one the kit names is not here.")
        Path knownHosts;

        @Option(
                names = "--dry-run",
                description = "Preview the local files eligible for publishing, without opening the repository.")
        boolean dryRun;

        @Option(names = "--force", description = "Move an existing .syncr aside instead of refusing.")
        boolean force;

        @Mixin
        NoSecretArguments secrets;

        @Override
        public Integer call() throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            if (secrets.rejected()) {
                spec.commandLine().getErr().println("syncr repo rebuild: " + NoSecretArguments.MESSAGE);
                return Exit.USAGE;
            }
            Path root = folder.toAbsolutePath().normalize();
            Path state = io.fginc.syncr.engine.Config.stateDirectory(root);
            io.fginc.syncr.engine.Config config;
            if (kit != null) {
                config = io.fginc.syncr.engine.Config.loadFile(
                        kit, kit + " is not a recovery kit (see 'syncr repo kit')");
            } else if (io.fginc.syncr.engine.Config.exists(root)) {
                config = io.fginc.syncr.engine.Config.loadReadOnly(root);
            } else {
                spec.commandLine()
                        .getErr()
                        .println("syncr repo rebuild: " + root
                                + " has no configuration to rebuild from; pass --kit <file>");
                return Exit.USAGE;
            }
            config = new io.fginc.syncr.engine.Config(
                    config.repoId(),
                    config.size(),
                    config.providerId(),
                    Backends.onThisDevice(config.providerId(), config.providerConfig(), identity, knownHosts),
                    config.retained());
            Path ignore = root.resolve(IgnoreRules.FILE_NAME);
            if (!Files.notExists(ignore, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(ignore, LinkOption.NOFOLLOW_LINKS)) {
                throw new java.io.IOException("expected a regular .syncrignore file");
            }
            if (!Files.exists(ignore)) {
                out.println(
                        "Warning: no .syncrignore. Restore your local exclusions before rebuilding to avoid publishing unwanted files.");
            }
            if (dryRun) {
                out.println("Local inventory only. Rebuild can publish local differences as siblings.");
                if (Files.notExists(root)) {
                    out.println("No existing files at the destination.");
                    return Exit.OK;
                }
                var scan = io.fginc.syncr.filesystem.Scanner.metadataOnly(
                                root, StorePlacement.leavingOutStore(IgnoreRules.load(root), root, config))
                        .scan();
                scan.entries().forEach(entry -> out.println("  " + entry.path().value()));
                out.printf(
                        "%d local entries, %d ignored, %d problems%n",
                        scan.entries().size(), scan.ignored(), scan.problems().size());
                return scan.complete() ? Exit.OK : Exit.FAILURE;
            }
            var named = SecretPlacement.named(passphraseFile, credentialsFile);
            if (kit != null) named.addAll(SecretPlacement.privateKeys(config.providerId(), config.providerConfig()));
            SecretPlacement.requireOutside(Daemon.configDir(), root, named);
            if (kit != null) StorePlacement.requireApart(Daemon.configDir(), root, config);
            else StorePlacement.requireApart(Daemon.configDir(), root);
            if (java.nio.file.Files.exists(state)) {
                if (config.providerId().equals(io.fginc.syncr.engine.RetainedStore.PROVIDER_ID)
                        || java.nio.file.Files.exists(
                                state.resolve("retained"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    spec.commandLine()
                            .getErr()
                            .println(
                                    "syncr repo rebuild: P2P requires retained-history recovery and fresh actor approval; existing state preserved");
                    return Exit.FAILURE;
                }
                if (!force) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr repo rebuild: " + state + " exists; pass --force to move it aside");
                    return Exit.FAILURE;
                }
                Path aside = root.resolve(".syncr.broken-" + System.currentTimeMillis());
                java.nio.file.Files.move(state, aside);
                out.println("moved the old state to " + aside);
            }
            java.nio.file.Files.createDirectories(root);
            char[] passphrase = Passphrase.read(java.util.Optional.ofNullable(passphraseFile), "Repository passphrase");
            try (io.fginc.syncr.engine.Workspace ws = io.fginc.syncr.engine.Workspace.rejoin(
                    root,
                    config,
                    passphrase,
                    io.fginc.syncr.storage.spi.Providers.discover(),
                    Backends.credentials(credentialsFile))) {
                io.fginc.syncr.engine.Indexer.PollReport poll = new io.fginc.syncr.engine.Indexer(ws).poll();
                poll.notes().forEach(n -> out.println("  ! " + n));
                io.fginc.syncr.engine.Rebuilder.Report r = new io.fginc.syncr.engine.Rebuilder(ws).rebuild();
                r.notes().forEach(n -> out.println("  ! " + n));
                io.fginc.syncr.engine.Publisher.Outcome o = new io.fginc.syncr.engine.Publisher(ws).publish();
                out.printf(
                        "rebuilt %s as actor %s: %d commits indexed, %d paths adopted, %d installed, %d deleted, %d kept local; %s%n",
                        root,
                        ws.actor(),
                        poll.indexed(),
                        r.adopted(),
                        r.installed(),
                        r.deleted(),
                        r.keptLocal(),
                        o.state());
                Daemon.register(root, passphraseFile, credentialsFile);
            }
            return Exit.OK;
        }
    }

    @Command(name = "members", description = "List the actors of the repository: members and retired devices.")
    static final class Members implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Override
        public Integer call() throws java.io.IOException {
            return repository.execute(spec, FolderAction.MEMBERS);
        }
    }

    @Command(
            name = "retire",
            description =
                    "Exclude devices: the repository moves to a new epoch with a fresh key and a new passphrase, the retired actors' later publications are rejected, and every other device must enter the new passphrase (syncr repo passphrase).")
    static final class Retire implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Parameters(
                arity = "1..*",
                paramLabel = "<actor>",
                description = "Actor identifiers (or unambiguous prefixes) from 'syncr repo members'.")
        java.util.List<String> actors;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--new-passphrase-file",
                paramLabel = "<file>",
                description = "Read the new passphrase from a file instead of prompting.")
        Path newPassphraseFile;

        @Override
        public Integer call() throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            Path root = repository.root();
            PassphraseUpdate.requireOutside(newPassphraseFile);
            io.fginc.syncr.engine.Members.Rotated rotated;
            try (io.fginc.syncr.engine.Workspace ws = repository.open()) {
                io.fginc.syncr.engine.Members members = new io.fginc.syncr.engine.Members(ws);
                new io.fginc.syncr.engine.Indexer(ws).poll();
                java.util.List<io.fginc.syncr.crypto.Identifier> known = members.list().stream()
                        .map(io.fginc.syncr.engine.Members.Member::actor)
                        .toList();
                java.util.List<io.fginc.syncr.crypto.Identifier> chosen = new java.util.ArrayList<>();
                for (String prefix : actors) {
                    java.util.List<io.fginc.syncr.crypto.Identifier> matches = known.stream()
                            .filter(id -> id.encoded().startsWith(prefix))
                            .toList();
                    if (matches.size() != 1) {
                        spec.commandLine()
                                .getErr()
                                .println("syncr repo retire: " + prefix
                                        + (matches.isEmpty() ? " names no known actor" : " is ambiguous")
                                        + "; see 'syncr repo members'");
                        return Exit.FAILURE;
                    }
                    chosen.add(matches.getFirst());
                }
                char[] passphrase =
                        Passphrase.read(java.util.Optional.ofNullable(newPassphraseFile), "New repository passphrase");
                rotated = members.retire(chosen, passphrase);
            }
            out.printf(
                    "repository moved to epoch %d; retired %s; %d members retained%n",
                    rotated.epoch(),
                    String.join(
                            ", ",
                            rotated.retired().stream().map(Object::toString).toList()),
                    rotated.retained().size());
            rotated.notes().forEach(n -> out.println("  ! " + n));
            PassphraseUpdate.store(spec, root, newPassphraseFile, repository.credentialsFile);
            out.println("on every other device you keep: syncr repo passphrase --folder <folder>"
                    + " --passphrase-file <new>");
            out.println("on a retired device you want back: syncr repo rebuild <folder> --force (its files stay)");
            return Exit.OK;
        }
    }

    @Command(
            name = "passphrase",
            description =
                    "After a retirement elsewhere: check the new passphrase opens the repository, store it where the daemon reads it, and have a running daemon reopen the folder.")
    static final class PassphraseUpdate implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Override
        public Integer call() throws java.io.IOException {
            Path root = repository.root();
            requireOutside(repository.passphraseFile);
            try (io.fginc.syncr.engine.Workspace ws = repository.open()) {
                spec.commandLine()
                        .getOut()
                        .printf(
                                "the passphrase opens %s in epoch %d%n",
                                ws.config().repoId(), ws.epoch());
            }
            store(spec, root, repository.passphraseFile, repository.credentialsFile);
            return Exit.OK;
        }

        /**
         * Refuses a new passphrase whose file, or the daemon's copy of it, would be synchronized.
         * Call it before the repository changes: afterwards it is the only passphrase that opens it.
         */
        static void requireOutside(Path passphraseFile) throws java.io.IOException {
            var secrets = SecretPlacement.named(passphraseFile, null);
            secrets.add(new SecretPlacement.Secret(SecretPlacement.Kind.CONFIGURATION, Daemon.configDir()));
            SecretPlacement.requireOutside(Daemon.configDir(), secrets);
        }

        /**
         * Records a passphrase that proved right: into the daemon's own secret
         * file when the folder was set up through it, otherwise by registering
         * the file the user named; then asks a running daemon to reopen.
         */
        static void store(CommandSpec spec, Path root, Path passphraseFile, Path credentialsFile)
                throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            Path configDir = Daemon.configDir();
            io.fginc.syncr.engine.Roots roots = io.fginc.syncr.engine.Roots.load(configDir);
            java.util.Optional<io.fginc.syncr.engine.Roots.Entry> entry = roots.find(root);
            Path secrets = configDir.resolve("secrets");
            boolean reference = io.fginc.syncr.engine.PassphraseFiles.keychain(passphraseFile);
            if (reference) {
                Daemon.register(
                        root,
                        passphraseFile,
                        credentialsFile != null
                                ? credentialsFile
                                : entry.flatMap(io.fginc.syncr.engine.Roots.Entry::credentialsFile)
                                        .orElse(null));
                out.println("registered the Keychain reference. Existing local secret files are unchanged.");
            } else if (entry.isPresent()
                    && entry.get().passphraseFile().isPresent()
                    && entry.get().passphraseFile().get().startsWith(secrets)) {
                if (passphraseFile == null) {
                    out.println("the daemon's copy of the passphrase was not updated (no --passphrase-file);"
                            + " run 'syncr repo passphrase' with one");
                    return;
                }
                io.fginc.syncr.engine.FolderSetup.updatePassphrase(
                        configDir, root, io.fginc.syncr.engine.PassphraseFiles.read(passphraseFile));
                out.println("updated the daemon's copy of the passphrase");
            } else if (passphraseFile != null) {
                Daemon.register(root, passphraseFile, credentialsFile);
                out.println("registered " + passphraseFile + " as the passphrase file of " + root);
            } else {
                out.println("not registered for the daemon; nothing stored");
                return;
            }
            var registered = io.fginc.syncr.engine.Roots.load(configDir).find(root);
            io.fginc.syncr.engine.Daemon.connect(configDir).ifPresent(client -> {
                try {
                    client.call("remove " + root);
                    io.fginc.syncr.engine.Roots again = io.fginc.syncr.engine.Roots.load(configDir);
                    if (again.find(root).isEmpty()) {
                        Daemon.register(
                                root,
                                registered
                                        .flatMap(io.fginc.syncr.engine.Roots.Entry::passphraseFile)
                                        .orElse(passphraseFile),
                                registered
                                        .flatMap(io.fginc.syncr.engine.Roots.Entry::credentialsFile)
                                        .orElse(credentialsFile));
                    }
                    Daemon.print(spec, client.call("add " + root));
                } catch (java.io.IOException | io.fginc.syncr.engine.EngineException e) {
                    spec.commandLine().getErr().println("the running daemon could not reopen it: " + e.getMessage());
                }
            });
        }
    }

    @Command(
            name = "gc",
            description =
                    "Report unreferenced objects without changing the store. Automatic physical deletion is disabled; retain the objects and use this report for backup and migration planning.")
    static final class Gc implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(names = "--delete", description = "Disabled: physical deletion is refused without changing the store.")
        boolean delete;

        @Option(
                names = "--grace-only",
                description =
                        "Disabled: a grace period cannot establish that every writer has stopped; this flag is refused.")
        boolean graceOnly;

        @Override
        public Integer call() throws java.io.IOException {
            if (delete || graceOnly) {
                spec.commandLine()
                        .getErr()
                        .println(
                                "syncr repo gc: automatic physical deletion is disabled. Run without --delete or --grace-only "
                                        + "for a report; retain the objects until an external all-client shutdown and backup are verified.");
                return Exit.FAILURE;
            }
            return repository.execute(spec, FolderAction.GC);
        }
    }

    @Command(
            name = "recreate",
            description =
                    "Re-create the repository into a fresh namespace: retained versions, conflicts and tombstones are exported, re-keyed and re-sized; then switch every device with syncr repo switch. The old repository is retained; automatic physical deletion is disabled.")
    static final class Recreate implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--new-passphrase-file",
                paramLabel = "<file>",
                description = "The new repository's passphrase (a retired device cannot join it).")
        Path newPassphraseFile;

        @Option(
                names = "--same-passphrase",
                description = "Keep the passphrase; refused when a device was retired, since it could join again.")
        boolean samePassphrase;

        @Option(
                names = "--object-size",
                paramLabel = "<bytes>",
                description = "Wire size of the new repository; defaults to the current one.")
        Integer objectSize;

        @Option(names = "--heads-only", description = "Export the presented heads only, no history or tombstones.")
        boolean headsOnly;

        @Option(names = "--dry-run", description = "Report what would be exported; nothing is created.")
        boolean dryRun;

        @Option(
                names = "--finish",
                description =
                        "Disabled: old-repository deletion is refused. Switch devices to the new repository and retain the old one.")
        boolean finish;

        @Override
        public Integer call() throws java.io.IOException {
            if (finish) {
                spec.commandLine()
                        .getErr()
                        .println(
                                "syncr repo recreate: automatic physical deletion is disabled. Switch devices with "
                                        + "syncr repo switch and retain the old repository until an external all-client shutdown and backup are verified.");
                return Exit.FAILURE;
            }
            java.io.PrintWriter out = spec.commandLine().getOut();
            Path root = repository.root();
            if (!dryRun) PassphraseUpdate.requireOutside(newPassphraseFile);
            try (io.fginc.syncr.engine.Workspace ws = repository.open()) {
                io.fginc.syncr.engine.Recreation recreation = new io.fginc.syncr.engine.Recreation(ws);
                io.fginc.syncr.crypto.WireSize size =
                        objectSize == null ? ws.config().size() : new io.fginc.syncr.crypto.WireSize(objectSize);
                if (dryRun) {
                    new io.fginc.syncr.engine.Indexer(ws).poll();
                    io.fginc.syncr.engine.Recreation.Plan plan = recreation.plan(headsOnly);
                    plan.notes().forEach(n -> out.println("  ! " + n));
                    out.printf(
                            "would export %d paths, %d versions (%d files, %d MiB), %d with conflicts, %d skipped, into a new repository with B = %d%n",
                            plan.paths(),
                            plan.versions(),
                            plan.files(),
                            plan.bytes() / (1024 * 1024),
                            plan.conflicts(),
                            plan.skipped(),
                            size.b());
                    return Exit.OK;
                }
                if (newPassphraseFile == null && !samePassphrase) {
                    spec.commandLine()
                            .getErr()
                            .println("syncr repo recreate: give --new-passphrase-file or --same-passphrase");
                    return Exit.USAGE;
                }
                boolean retiredExist =
                        ws.membership().map(m -> !m.retired().isEmpty()).orElse(false);
                if (samePassphrase && retiredExist) {
                    spec.commandLine()
                            .getErr()
                            .println(
                                    "syncr repo recreate: devices were retired from this repository; with the same passphrase they could join the new one. Use --new-passphrase-file.");
                    return Exit.FAILURE;
                }
                char[] passphrase = samePassphrase
                        ? Passphrase.read(
                                java.util.Optional.ofNullable(repository.passphraseFile), "Repository passphrase")
                        : Passphrase.read(java.util.Optional.of(newPassphraseFile), "New repository passphrase");
                io.fginc.syncr.engine.Recreation.Result r = recreation.recreate(
                        Daemon.configDir(),
                        passphrase,
                        size,
                        headsOnly,
                        io.fginc.syncr.storage.spi.Providers.discover(),
                        Backends.credentials(repository.credentialsFile));
                r.notes().forEach(n -> out.println("  ! " + n));
                out.printf(
                        "re-created as repository %s (B = %d): %d versions in %d commits, %d MiB re-uploaded, by exporter %s%n",
                        r.target().repoId(),
                        r.target().size().b(),
                        r.versions(),
                        r.commits(),
                        r.bytes() / (1024 * 1024),
                        r.exporter());
            }
            // This folder switches like every other member.
            Path switchPassphrase = samePassphrase ? repository.passphraseFile : newPassphraseFile;
            Switch.perform(spec, root, repository.passphraseFile, switchPassphrase, repository.credentialsFile);
            out.println("other devices: syncr repo switch --folder <folder> --passphrase-file <old>"
                    + (samePassphrase ? " --same-passphrase" : " --new-passphrase-file <new>")
                    + "; retain the old repository and its backup. Automatic physical deletion is disabled.");
            return Exit.OK;
        }
    }

    @Command(
            name = "switch",
            description =
                    "Move this folder to the repository its current one was re-created as: join it under a fresh actor, adopt the local files, and acknowledge in the old repository.")
    static final class Switch implements java.util.concurrent.Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Mixin
        RepositoryOptions repository;

        @Option(
                names = "--new-passphrase-file",
                paramLabel = "<file>",
                description = "The new repository's passphrase.")
        Path newPassphraseFile;

        @Option(names = "--same-passphrase", description = "The passphrase did not change with the re-creation.")
        boolean samePassphrase;

        @Override
        public Integer call() throws java.io.IOException {
            if (newPassphraseFile == null && !samePassphrase) {
                spec.commandLine()
                        .getErr()
                        .println("syncr repo switch: give --new-passphrase-file or --same-passphrase");
                return Exit.USAGE;
            }
            Path root = repository.root();
            PassphraseUpdate.requireOutside(newPassphraseFile);
            perform(
                    spec,
                    root,
                    repository.passphraseFile,
                    samePassphrase ? repository.passphraseFile : newPassphraseFile,
                    repository.credentialsFile);
            return Exit.OK;
        }

        static void perform(CommandSpec spec, Path root, Path oldFile, Path newFile, Path credentialsFile)
                throws java.io.IOException {
            java.io.PrintWriter out = spec.commandLine().getOut();
            char[] oldPassphrase = Passphrase.read(java.util.Optional.ofNullable(oldFile), "Repository passphrase");
            char[] newPassphrase = newFile == null || newFile.equals(oldFile)
                    ? oldPassphrase.clone()
                    : Passphrase.read(java.util.Optional.of(newFile), "New repository passphrase");
            io.fginc.syncr.engine.Recreation.Switched s = io.fginc.syncr.engine.Recreation.switchFolder(
                    Daemon.configDir(),
                    root,
                    oldPassphrase,
                    newPassphrase,
                    io.fginc.syncr.storage.spi.Providers.discover(),
                    Backends.credentials(credentialsFile));
            s.indexed().notes().forEach(n -> out.println("  ! " + n));
            s.rebuilt().notes().forEach(n -> out.println("  ! " + n));
            out.printf(
                    "switched %s to repository %s as actor %s: %d commits indexed, %d paths adopted, %d installed, %d kept local; %s (old state kept at %s)%n",
                    root,
                    s.target().repoId(),
                    s.actor(),
                    s.indexed().indexed(),
                    s.rebuilt().adopted(),
                    s.rebuilt().installed(),
                    s.rebuilt().keptLocal(),
                    s.published().state(),
                    s.previousState());
            PassphraseUpdate.store(spec, root, newFile, credentialsFile);
        }
    }
}
