package io.fginc.syncr.engine;

import io.fginc.syncr.crypto.Argon2;
import io.fginc.syncr.crypto.Bootstrap;
import io.fginc.syncr.crypto.FormatException;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.crypto.UnsupportedFormatException;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.filesystem.IgnoreRules;
import io.fginc.syncr.format.MembershipRecord;
import io.fginc.syncr.format.ObjectSealer;
import io.fginc.syncr.format.RepositoryReader;
import io.fginc.syncr.format.RepositoryWriter;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.state.h2.CommitLog;
import io.fginc.syncr.state.h2.StateStore;
import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One local root with its state, keys and provider session. {@link #init}
 * creates the repository (a fresh random subnamespace under the configured
 * location, SECURITY.md section 4) and the bootstrap object; {@link #open}
 * unlocks it again. Close releases the state store and the provider.
 *
 * <p>Every unlock opens the newest bootstrap on the store (one per
 * membership epoch, SYN-027), then walks the membership records down to
 * epoch 1 to collect the older epoch roots, so the key ring reads every
 * object ever published. A root whose actor the newest record retires is
 * refused with {@link RetiredException}.
 */
public final class Workspace implements AutoCloseable {

    /** Peer links share the verification window until the root is closed. */
    final PeerReplicator.Verification peerVerification = new PeerReplicator.Verification();

    static final int MAX_EPOCHS = 1024;

    /** The first epoch's bootstrap object: namespace {@code meta}, name {@code bootstrap}. */
    public static final ObjectKey BOOTSTRAP = new ObjectKey("meta", "bootstrap");

    /** Thrown when this root's actor was retired: it must rejoin under a fresh actor. */
    public static final class RetiredException extends EngineException {
        private static final long serialVersionUID = 1L;

        RetiredException(String message) {
            super(message);
        }
    }

    /** What an unlock yields: the key ring (current epoch first), its root, and the newest membership record. */
    record Unlocked(
            List<KeyHierarchy> ring,
            SecretBytes epochRoot,
            Bootstrap.Descriptor descriptor,
            Optional<MembershipRecord> membership) {
        void close() {
            ring.forEach(KeyHierarchy::close);
            epochRoot.close();
        }
    }

    final TransferActivity activity = new TransferActivity();
    final DesktopHealth health = new DesktopHealth();
    private final Downloads downloads = new Downloads();
    private boolean closed;
    private final Path root;
    private final BulkReview review = new BulkReview(this);

    public BulkReview bulkReview() {
        return review;
    }

    private final Config config;
    private final StateStore state;
    private final StorageProvider provider;
    private final List<KeyHierarchy> ring;
    private final SecretBytes epochRoot;
    private final ObjectSealer sealer;
    private final Bootstrap.Descriptor descriptor;
    private final Optional<MembershipRecord> membership;

    /**
     * Retained history, which for a hybrid root is not the provider. A root can keep its history
     * locally for peers and publish the same commits to a backend; the two are destinations for
     * the same bytes, so neither is the other's source of truth.
     */
    private final Optional<RetainedStore> retained;

    private volatile SyncPolicy policy;

    SyncPolicy policy() {
        return policy;
    }

    void changePolicy(SyncPolicy next) throws IOException {
        PeerProgress.invalidate(this);
        try {
            next.save(root);
        } finally {
            // A directory force can fail after replacement. Follow the file in either case.
            policy = SyncPolicy.load(root);
        }
    }

    private volatile String fence;
    private volatile boolean stopped;

    private Workspace(
            Path root,
            Config config,
            StateStore state,
            StorageProvider provider,
            Unlocked unlocked,
            Bootstrap.Descriptor descriptor,
            Optional<MembershipRecord> membership) {
        this(
                root,
                config,
                state,
                provider,
                provider instanceof RetainedStore store ? Optional.of(store) : Optional.<RetainedStore>empty(),
                unlocked,
                descriptor,
                membership);
    }

    private Workspace(
            Path root,
            Config config,
            StateStore state,
            StorageProvider provider,
            Optional<RetainedStore> retained,
            Unlocked unlocked,
            Bootstrap.Descriptor descriptor,
            Optional<MembershipRecord> membership) {
        this.retained = retained;
        this.root = root;
        this.policy = SyncPolicy.load(root);
        this.config = config;
        this.state = state;
        this.provider = provider;
        this.ring = List.copyOf(unlocked.ring());
        this.epochRoot = unlocked.epochRoot();
        this.sealer = new ObjectSealer(this.ring, config.size(), RandomSource.secure());
        this.descriptor = descriptor;
        this.membership = membership;
        String recreated = EpochAnchor.read(root, config.repoId()).recreated();
        if (!recreated.isEmpty()) {
            this.fence = "repository was re-created as " + recreated + "; publication into this one remains stopped";
        }
        if (retained.isPresent()) new PeerProgress(this).recover();
    }

    /** The bootstrap for an epoch: {@code meta/bootstrap} for the first, {@code meta/bootstrap.<e>} after a rotation. */
    public static ObjectKey bootstrapKey(int epoch) {
        return epoch == 1 ? BOOTSTRAP : new ObjectKey(BOOTSTRAP.namespace(), BOOTSTRAP.name() + "." + epoch);
    }

    /** The epoch a name in the {@code meta} namespace denotes, or -1 when it is not a bootstrap. */
    static int bootstrapEpoch(String name) {
        if (name.equals(BOOTSTRAP.name())) {
            return 1;
        }
        String prefix = BOOTSTRAP.name() + ".";
        if (!name.startsWith(prefix)) {
            return -1;
        }
        try {
            int epoch = Integer.parseInt(name.substring(prefix.length()));
            return epoch >= 2 ? epoch : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The epochs that have a bootstrap on the store, lowest first; empty when the location holds no repository. */
    public static List<Integer> bootstrapEpochs(StorageProvider provider) {
        List<Integer> epochs = new ArrayList<>();
        try {
            Optional<String> token = Optional.empty();
            do {
                ListPage page = provider.list(BOOTSTRAP.namespace(), token);
                for (String name : page.names()) {
                    int epoch = bootstrapEpoch(name);
                    if (epoch > 0 && !epochs.contains(epoch)) {
                        epochs.add(epoch);
                    }
                }
                token = page.nextToken();
            } while (token.isPresent());
        } catch (StorageException e) {
            if (e.kind() != FailureKind.NOT_FOUND) {
                throw e;
            }
        }
        epochs.sort(null);
        return epochs;
    }

    /**
     * The epoch the store is in, probed by name: the membership record that
     * opens each epoch after the first exists exactly when the repository
     * moved there. One fetch per epoch beyond the first, normally a single
     * absent object, and no listing to lag behind.
     */
    static int currentEpoch(StorageProvider provider) {
        int epoch = 1;
        while (membershipExists(provider, epoch + 1)) {
            if (epoch >= MAX_EPOCHS) {
                throw new EngineException(
                        "membership chain exceeds the supported epoch limit; use trusted recovery material");
            }
            epoch++;
        }
        return epoch;
    }

    /** Fetches the bootstrap of the epoch the store is in. */
    private static byte[] latestBootstrap(StorageProvider provider, int maxLength) {
        int epoch = currentEpoch(provider);
        try {
            return provider.getBytes(bootstrapKey(epoch), maxLength);
        } catch (StorageException e) {
            if (e.kind() != FailureKind.NOT_FOUND) {
                throw e;
            }
            throw new EngineException(
                    epoch == 1
                            ? "no bootstrap object at the repository location"
                            : "the repository moved to epoch " + epoch
                                    + " but its bootstrap is not on the store yet; retry shortly",
                    e);
        }
    }

    /** True when the membership record opening {@code epoch} is on the store: the repository is at least there. */
    private static boolean membershipExists(StorageProvider provider, int epoch) {
        try {
            provider.getBytes(new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(epoch)), WireSize.MAX);
            return true;
        } catch (StorageException e) {
            if (e.kind() == FailureKind.NOT_FOUND) {
                return false;
            }
            throw e;
        }
    }

    private static Unlocked unlock(
            StorageProvider provider, Identifier repoId, WireSize size, byte[] bootstrap, char[] passphrase) {
        try (Bootstrap.Unlocked unlocked = Bootstrap.unlockWithPassphrase(bootstrap, passphrase)) {
            if (!unlocked.repoId().equals(repoId)) {
                throw new EngineException("the bootstrap belongs to another repository than this root's configuration");
            }
            return chain(provider, repoId, size, unlocked);
        }
    }

    /**
     * Walks the membership records beneath the unlocked epoch. Every record
     * is sealed under the epoch it opens and carries the previous epoch's
     * root, so a passphrase for the current epoch reads all history and an
     * old one reads nothing new.
     */
    private static Unlocked chain(
            StorageProvider provider, Identifier repoId, WireSize size, Bootstrap.Unlocked unlocked) {
        return chain(new ProviderFetcher(provider, size), repoId, size, unlocked);
    }

    private static Unlocked chain(
            io.fginc.syncr.format.ObjectFetcher fetcher,
            Identifier repoId,
            WireSize size,
            Bootstrap.Unlocked unlocked) {
        List<KeyHierarchy> ring = new ArrayList<>();
        SecretBytes root = null;
        try {
            int epoch = unlocked.descriptor().epoch();
            if (epoch > MAX_EPOCHS) {
                throw new EngineException("membership chain exceeds the supported epoch limit");
            }
            root = SecretBytes.adopt(unlocked.epochRoot().reveal());
            ring.add(KeyHierarchy.forEpoch(repoId, unlocked.epochRoot()));
            Optional<MembershipRecord> newest = Optional.empty();
            for (int e = epoch; e >= 2; e--) {
                MembershipRecord record;
                try {
                    record = new RepositoryReader(new ObjectSealer(ring.getLast(), size, RandomSource.secure()))
                            .readMembership(fetcher, e);
                } catch (UnsupportedFormatException ex) {
                    throw new EngineException("cannot open the repository: " + ex.getMessage(), ex);
                } catch (FormatException ex) {
                    throw new EngineException(
                            "the membership record for epoch " + e + " is missing or damaged: " + ex.getMessage(), ex);
                }
                if (newest.isEmpty()) {
                    newest = Optional.of(record);
                }
                // adopt() wipes the record's copy of the root when the hierarchy is derived
                try (SecretBytes previousRoot = SecretBytes.adopt(record.previousEpochRoot())) {
                    ring.add(KeyHierarchy.forEpoch(repoId, previousRoot));
                }
            }
            return new Unlocked(ring, root, unlocked.descriptor(), newest);
        } catch (RuntimeException e) {
            ring.forEach(KeyHierarchy::close);
            if (root != null) {
                root.close();
            }
            throw e;
        }
    }

    private static void refuseIfRetired(Unlocked unlocked, Identifier actor) {
        if (unlocked.membership().isEmpty()) {
            return;
        }
        for (MembershipRecord.Retired r : unlocked.membership().get().retired()) {
            if (r.actor().equals(actor)) {
                throw new RetiredException(
                        "actor " + actor + " was retired in epoch " + r.epoch()
                                + "; run 'syncr repo rebuild <folder> --force' to join again under a fresh actor (local files are kept)");
            }
        }
    }

    /**
     * Creates a repository for {@code root}. {@code providerConfig} is the
     * provider's configuration for the parent location; the repository lives
     * in a random subnamespace beneath it. The passphrase array is wiped.
     */
    public static Workspace init(
            Path root,
            String providerId,
            Map<String, String> providerConfig,
            char[] passphrase,
            WireSize size,
            Providers providers) {
        return init(root, providerId, providerConfig, passphrase, size, providers, Credentials.none());
    }

    public static Workspace init(
            Path root,
            String providerId,
            Map<String, String> providerConfig,
            char[] passphrase,
            WireSize size,
            Providers providers,
            Credentials credentials) {
        if (Config.exists(root)) {
            throw new EngineException(root + " is already a syncr root");
        }
        RandomSource random = RandomSource.secure();
        Identifier repoId = Identifier.random(random);
        Map<String, String> scoped = scope(providerId, providerConfig, repoId);
        Config config = new Config(repoId, size, providerId, scoped);
        StorageProvider provider = open(providers, config, credentials);
        StateStore state = StateStore.open(Config.stateDirectory(root));
        try (SecretBytes rootSecret = SecretBytes.adopt(random.bytes(32));
                SecretBytes epochRoot = SecretBytes.adopt(random.bytes(32))) {
            Bootstrap.Descriptor descriptor =
                    Bootstrap.Descriptor.initial(Identifier.parse(state.actor().value()));
            byte[] bootstrap = Bootstrap.create(
                    size,
                    repoId,
                    rootSecret,
                    epochRoot,
                    descriptor,
                    passphrase,
                    Argon2.Params.recommended(),
                    Optional.empty(),
                    random);
            if (!provider.list(BOOTSTRAP.namespace(), Optional.empty()).names().isEmpty()) {
                throw new EngineException("the repository location is not empty; refusing to overwrite a bootstrap");
            }
            ConfirmedWrites.put(provider, BOOTSTRAP, bootstrap, "bootstrap object");
            config.save(root);
            EpochAnchor.accept(root, repoId, descriptor.epoch(), bootstrap);
            Unlocked unlocked = new Unlocked(
                    List.of(KeyHierarchy.forEpoch(repoId, epochRoot)),
                    SecretBytes.adopt(epochRoot.reveal()),
                    descriptor,
                    Optional.empty());
            return new Workspace(root, config, state, provider, unlocked, descriptor, Optional.empty());
        } catch (RuntimeException e) {
            state.close();
            provider.close();
            throw e;
        }
    }

    /** Opens an initialized root, unlocking the bootstrap with the passphrase. The passphrase array is wiped. */
    public static Workspace open(Path root, char[] passphrase, Providers providers) {
        return open(root, passphrase, providers, Credentials.none());
    }

    /** Opens with provider credentials (passwords, key passphrases) that are never persisted. */
    public static Workspace open(Path root, char[] passphrase, Providers providers, Credentials credentials) {
        Config config = Config.load(root);
        if (!config.hasBackend()) {
            return openPeer(root, passphrase);
        }
        if (config.hybrid()) {
            return openHybrid(root, config, passphrase, providers, credentials);
        }
        StorageProvider provider = open(providers, config, credentials);
        StateStore state = null;
        Unlocked unlocked = null;
        try {
            state = StateStore.open(Config.stateDirectory(root));
            PendingRotation.resume(root, config, provider);
            EpochAnchor.observe(root, config.repoId(), currentEpoch(provider));
            byte[] bootstrap = latestBootstrap(provider, config.size().b());
            unlocked = unlock(provider, config.repoId(), config.size(), bootstrap, passphrase);
            EpochAnchor.accept(root, config.repoId(), unlocked.descriptor().epoch(), bootstrap);
            refuseIfRetired(unlocked, Identifier.parse(state.actor().value()));
            return new Workspace(root, config, state, provider, unlocked, unlocked.descriptor(), unlocked.membership());
        } catch (FormatException e) {
            if (unlocked != null) {
                unlocked.close();
            }
            if (state != null) {
                state.close();
            }
            provider.close();
            throw new EngineException(unlockProblem(provider, e), e);
        } catch (RuntimeException e) {
            if (unlocked != null) {
                unlocked.close();
            }
            if (state != null) {
                state.close();
            }
            provider.close();
            throw e;
        }
    }

    /**
     * Opens a root that keeps retained history and publishes to a backend. It unlocks from the
     * retained bootstrap rather than the backend's, because the backend copy may not have been
     * delivered yet and because a root must open when the network is down: the retained half is
     * the one that is always local.
     */
    private static Workspace openHybrid(
            Path root, Config config, char[] passphrase, Providers providers, Credentials credentials) {
        Path local = peerRoot(root);
        // Not contacted here. The retained half is what this root opens on, so a server that is
        // down must not stop the folder being opened, captured into, verified or served.
        StorageProvider backend = new LazyBackend(() -> open(providers, config, credentials));
        StateStore state = null;
        Unlocked unlocked = null;
        try {
            state = StateStore.open(Config.stateDirectory(local));
            RetainedStore store = new RetainedStore(state, config.size(), false);
            PendingRotation.resume(local, config, store);
            EpochAnchor.observe(local, config.repoId(), currentEpoch(store));
            byte[] bootstrap = latestBootstrap(store, config.size().b());
            unlocked = unlock(store, config.repoId(), config.size(), bootstrap, passphrase);
            EpochAnchor.accept(local, config.repoId(), unlocked.descriptor().epoch(), bootstrap);
            refuseIfRetired(unlocked, Identifier.parse(state.actor().value()));
            protectPeerState(local);
            return new Workspace(
                    local,
                    config,
                    state,
                    backend,
                    Optional.of(store),
                    unlocked,
                    unlocked.descriptor(),
                    unlocked.membership());
        } catch (RuntimeException e) {
            if (unlocked != null) unlocked.close();
            if (state != null) state.close();
            backend.close();
            throw e;
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /**
     * Adds a backend destination to a root that keeps retained history, so the same folder reaches
     * a peer directly and a server that is always up. Nothing is uploaded here: the backend starts
     * empty and the retained catalog is what gets delivered to it, which is also what makes this
     * safe to interrupt.
     */
    public static Workspace attachBackend(
            Path root,
            String providerId,
            Map<String, String> providerConfig,
            char[] passphrase,
            Providers providers,
            Credentials credentials) {
        Config current = Config.load(root);
        if (current.hasBackend()) {
            throw new EngineException(root + " already publishes to a backend (" + current.providerId() + ")");
        }
        Config config = new Config(
                current.repoId(),
                current.size(),
                providerId,
                scope(providerId, providerConfig, current.repoId()),
                true);
        StorageProvider provider = open(providers, config, credentials);
        try {
            // The location is scoped by repository id, so an occupied one is normally this same
            // repository: the other device of the pair attached first, and both publishing there
            // is the point. What must not happen is adopting somebody else's, so whatever is
            // there has to name this repository.
            if (!provider.list(BOOTSTRAP.namespace(), Optional.empty()).names().isEmpty()) {
                Identifier present = Bootstrap.header(
                                latestBootstrap(provider, current.size().b()))
                        .repoId();
                if (!present.equals(current.repoId())) {
                    throw new EngineException("the repository location already holds repository " + present
                            + "; refusing to overwrite a" + " bootstrap");
                }
            }
        } finally {
            provider.close();
        }
        config.saveReplacing(peerRoot(root), current);
        Workspace ws = openHybrid(root, config, passphrase, providers, credentials);
        try {
            // The repository's own records go there straight away, so the location is a repository
            // a second device can join rather than an empty directory. The history it is owed
            // follows in bounded passes, because attaching is configuration and not a transfer.
            new BackendDelivery(ws).deliverControls();
        } catch (java.io.IOException e) {
            ws.close();
            throw new EngineException("cannot write the repository records to " + providerId, e);
        }
        return ws;
    }

    /** The repository lives in a random subnamespace beneath the configured location, whatever the provider calls it. */
    private static Map<String, String> scope(String providerId, Map<String, String> providerConfig, Identifier repoId) {
        Map<String, String> scoped = new LinkedHashMap<>(providerConfig);
        if (providerId.equals("filesystem")) {
            String location = providerConfig.get("root");
            if (location == null) {
                throw new EngineException("the filesystem provider needs a location (root)");
            }
            scoped.put(
                    "root",
                    Path.of(location).toAbsolutePath().resolve(repoId.encoded()).toString());
        } else if (providerId.equals("memory")) {
            scoped.put("store", providerConfig.get("store") + "/" + repoId.encoded());
        } else if (providerId.equals("sftp") || providerId.equals("ftp")) {
            String location = providerConfig.get("root");
            if (location == null) {
                throw new EngineException("the " + providerId + " provider needs a remote location (root)");
            }
            scoped.put("root", (location.endsWith("/") ? location : location + "/") + repoId.encoded());
        } else if (providerId.equals("dropbox") || providerId.equals("s3") || providerId.equals("gdrive")) {
            String location = providerConfig.get("root");
            if (location == null) {
                throw new EngineException("the provider needs a location (root)");
            }
            scoped.put("root", (location.endsWith("/") ? location : location + "/") + repoId.encoded());
        } else if (providerId.equals("webdav")) {
            String url = providerConfig.get("url");
            if (url == null) {
                throw new EngineException("the webdav provider needs a url");
            }
            scoped.put("url", (url.endsWith("/") ? url : url + "/") + repoId.encoded());
        } else {
            throw new EngineException("provider " + providerId + " is not available in this build");
        }
        return scoped;
    }

    /** The configured parent location a scoped configuration was derived from: the repository's segment removed. */
    static Map<String, String> unscope(String providerId, Map<String, String> scoped, Identifier repoId) {
        Map<String, String> parent = new LinkedHashMap<>(scoped);
        String key = providerId.equals("webdav") ? "url" : providerId.equals("memory") ? "store" : "root";
        String value = scoped.get(key);
        if (value == null) {
            throw new EngineException("the " + providerId + " configuration has no " + key);
        }
        String suffix = "/" + repoId.encoded();
        String native_ = java.io.File.separator + repoId.encoded();
        if (value.endsWith(suffix)) {
            parent.put(key, value.substring(0, value.length() - suffix.length()));
        } else if (value.endsWith(native_)) {
            parent.put(key, value.substring(0, value.length() - native_.length()));
        } else {
            throw new EngineException("the configured location does not end with the repository identifier: " + value);
        }
        return parent;
    }

    /** Checks that {@code passphrase} opens the repository a configuration points at; nothing is kept. */
    public static void probe(Config config, char[] passphrase, Providers providers, Credentials credentials) {
        StorageProvider provider = open(providers, config, credentials);
        try {
            byte[] bootstrap = latestBootstrap(provider, config.size().b());
            unlock(provider, config.repoId(), config.size(), bootstrap, passphrase)
                    .close();
        } catch (FormatException e) {
            throw new EngineException(unlockProblem(provider, e), e);
        } finally {
            provider.close();
        }
    }

    /**
     * Joins an existing repository from a second root: reads its bootstrap,
     * unlocks it with the passphrase, records the configuration and allocates a
     * fresh actor. The passphrase array is wiped.
     */
    public static Workspace connect(
            Path root,
            String providerId,
            Map<String, String> providerConfig,
            Identifier repoId,
            char[] passphrase,
            Providers providers) {
        return connect(root, providerId, providerConfig, repoId, passphrase, providers, Credentials.none());
    }

    public static Workspace connect(
            Path root,
            String providerId,
            Map<String, String> providerConfig,
            Identifier repoId,
            char[] passphrase,
            Providers providers,
            Credentials credentials) {
        if (Config.exists(root)) {
            throw new EngineException(root + " is already a syncr root");
        }
        Map<String, String> scoped = scope(providerId, providerConfig, repoId);
        StorageProviderFactory factory = providers
                .factory(providerId)
                .orElseThrow(() -> new EngineException("no provider with id " + providerId + " is installed"));
        StorageProvider provider = TransferLimits.wrap(factory.open(scoped, credentials));
        Unlocked unlocked = null;
        try {
            byte[] bootstrap = latestBootstrap(provider, WireSize.MAX);
            Bootstrap.Header header = Bootstrap.header(bootstrap);
            if (!header.repoId().equals(repoId)) {
                throw new EngineException("the bootstrap at that location belongs to another repository");
            }
            unlocked = unlock(provider, repoId, header.size(), bootstrap, passphrase);
            Config config = new Config(repoId, header.size(), providerId, scoped);
            config.save(root);
            EpochAnchor.accept(root, config.repoId(), unlocked.descriptor().epoch(), bootstrap);
            StateStore state = StateStore.open(Config.stateDirectory(root));
            return new Workspace(root, config, state, provider, unlocked, unlocked.descriptor(), unlocked.membership());
        } catch (FormatException e) {
            provider.close();
            throw new EngineException(unlockProblem(provider, e), e);
        } catch (RuntimeException e) {
            if (unlocked != null) {
                unlocked.close();
            }
            provider.close();
            throw e;
        }
    }

    /**
     * Joins a repository again from a recovery kit (a saved configuration)
     * under a fresh actor: the rebuild path for a folder whose state is gone.
     */
    public static Workspace rejoin(
            Path root, Config kit, char[] passphrase, Providers providers, Credentials credentials) {
        if (kit.providerId().equals(RetainedStore.PROVIDER_ID)) {
            throw new EngineException("P2P requires retained-history recovery with a fresh actor and grant approval");
        }
        if (Config.exists(root)) {
            throw new EngineException(root + " already has a state directory");
        }
        StorageProvider provider = open(providers, kit, credentials);
        Unlocked unlocked = null;
        try {
            byte[] bootstrap = latestBootstrap(provider, WireSize.MAX);
            Bootstrap.Header header = Bootstrap.header(bootstrap);
            if (!header.repoId().equals(kit.repoId())) {
                throw new EngineException("the bootstrap at that location belongs to another repository");
            }
            unlocked = unlock(provider, kit.repoId(), header.size(), bootstrap, passphrase);
            // A hybrid root is rebuilt hybrid. Dropping the retained half would silently turn a
            // folder that reaches a peer directly into one that can only reach the server, and the
            // recovery would look complete while the other device waited for a peer that no longer
            // serves anything.
            Config config =
                    new Config(kit.repoId(), header.size(), kit.providerId(), kit.providerConfig(), kit.retained());
            Path local = config.hybrid() ? peerRoot(root) : root;
            config.save(local);
            EpochAnchor.accept(local, config.repoId(), unlocked.descriptor().epoch(), bootstrap);
            StateStore state = StateStore.open(Config.stateDirectory(local));
            Optional<RetainedStore> retained = Optional.empty();
            if (config.hybrid()) {
                // The publication boundary is local, and this one starts empty: the bootstrap is
                // seeded from the server so the root can publish and serve at all, and the rest of
                // the history is retained as it is indexed back from the backend.
                RetainedStore store = new RetainedStore(state, header.size(), true);
                store.put(bootstrapKey(unlocked.descriptor().epoch()), bootstrap);
                PeerProgress.requireBaseline(state);
                protectPeerState(local);
                retained = Optional.of(store);
            }
            return new Workspace(
                    local, config, state, provider, retained, unlocked, unlocked.descriptor(), unlocked.membership());
        } catch (FormatException e) {
            provider.close();
            throw new EngineException(unlockProblem(provider, e), e);
        } catch (RuntimeException e) {
            if (unlocked != null) {
                unlocked.close();
            }
            provider.close();
            throw e;
        }
    }

    /** Why an unlock failed, naming the epoch so a rotated passphrase is recognizable. */
    private static String unlockProblem(StorageProvider provider, FormatException e) {
        if (e instanceof UnsupportedFormatException) {
            return "cannot open the repository: " + e.getMessage();
        }
        int epoch;
        try {
            epoch = currentEpoch(provider);
        } catch (RuntimeException ignored) {
            epoch = 1;
        }
        return "cannot unlock the repository: wrong passphrase or damaged bootstrap"
                + (epoch > 1
                        ? " (the repository is in epoch " + epoch + "; if a device was retired, the passphrase changed)"
                        : "");
    }

    private static StorageProvider open(Providers providers, Config config, Credentials credentials) {
        StorageProviderFactory factory = providers
                .factory(config.providerId())
                .orElseThrow(() -> new EngineException("no provider with id " + config.providerId() + " is installed"));
        return TransferLimits.wrap(factory.open(config.providerConfig(), credentials));
    }

    public Path root() {
        return root;
    }

    void observeEpoch(int epoch) {
        EpochAnchor.observe(root, config.repoId(), epoch);
    }

    void observeRecreation(Identifier destination) {
        EpochAnchor.recreated(root, config.repoId(), destination);
        fence("repository was re-created as " + destination + "; publication into this one remains stopped");
    }

    public Config config() {
        return config;
    }

    /** What to leave out of this folder: its {@code .syncrignore}, and its own repository if that lies inside. */
    IgnoreRules ignoreRules() throws java.io.IOException {
        return StorePlacement.leavingOutStore(IgnoreRules.load(root), root, config);
    }

    public StateStore state() {
        return state;
    }

    public StorageProvider provider() {
        return provider;
    }

    /** Local retained history is the publication boundary for this root. */
    public Optional<RetainedStore> retainedStore() {
        return retained;
    }

    /**
     * Where this root reads its own history. For a hybrid root that is the retained store and not
     * the backend: serving a peer, or answering for what this device holds, must not depend on a
     * server being reachable, and must not wait for delivery to have caught up.
     */
    public StorageProvider history() {
        return retained.map(store -> (StorageProvider) store).orElse(provider);
    }

    /**
     * Joins an epoch-one peer repository from an approved bootstrap. Existing files are kept;
     * publication waits for the first complete authenticated history and baseline application.
     * The caller verifies the bootstrap hash against its trusted pairing descriptor.
     */
    public static Workspace joinPeer(Path root, char[] passphrase, byte[] bootstrap) {
        return joinPeer(root, passphrase, bootstrap, (namespace, name) -> {
            throw new EngineException("the current bootstrap requires its backward membership chain");
        });
    }

    /** Current-epoch join: reads only the current bootstrap and authenticated backward membership chain. */
    public static Workspace joinPeer(
            Path root, char[] passphrase, byte[] bootstrap, io.fginc.syncr.format.ObjectFetcher controls) {
        StateStore state = null;
        Unlocked unlocked = null;
        try {
            if (Config.exists(root)) throw new EngineException(root + " is already a syncr root");
            try (Bootstrap.Unlocked opened = Bootstrap.unlockWithPassphrase(bootstrap, passphrase)) {
                Map<ObjectKey, String> controlHashes = new LinkedHashMap<>();
                unlocked = chain(
                        (namespace, name) -> {
                            byte[] bytes = controls.fetch(namespace, name);
                            if (bytes.length != opened.size().b())
                                throw new FormatException("incomplete membership object");
                            controlHashes.put(
                                    new ObjectKey(namespace, name),
                                    io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(bytes)));
                            return bytes;
                        },
                        opened.repoId(),
                        opened.size(),
                        opened);
                Path local = peerRoot(root);
                state = StateStore.open(Config.stateDirectory(local));
                RetainedStore store = new RetainedStore(state, opened.size(), true);
                Config config = new Config(opened.repoId(), opened.size(), RetainedStore.PROVIDER_ID, Map.of());
                RepositoryReader reader =
                        new RepositoryReader(new ObjectSealer(unlocked.ring(), opened.size(), RandomSource.secure()));
                for (int epoch = opened.descriptor().epoch(); epoch >= 2; epoch--) {
                    ObjectKey key = new ObjectKey(MembershipRecord.NAMESPACE, MembershipRecord.name(epoch));
                    byte[] bytes = controls.fetch(key.namespace(), key.name());
                    if (bytes.length != opened.size().b()) throw new FormatException("incomplete membership object");
                    if (!io.fginc.syncr.format.Sha256.hex(io.fginc.syncr.format.Sha256.of(bytes))
                            .equals(controlHashes.get(key)))
                        throw new FormatException("membership changed during join");
                    reader.readMembership((namespace, name) -> bytes, epoch);
                    store.put(key, bytes);
                }
                store.put(bootstrapKey(opened.descriptor().epoch()), bootstrap);
                // Gate before publishing configuration: a crash cannot expose a ready joiner.
                PeerProgress.requireBaseline(state);
                config.save(local);
                EpochAnchor.accept(local, config.repoId(), opened.descriptor().epoch(), bootstrap);
                protectPeerState(local);
                return new Workspace(
                        local, config, state, store, unlocked, unlocked.descriptor(), unlocked.membership());
            }
        } catch (RuntimeException e) {
            if (unlocked != null) unlocked.close();
            if (state != null) state.close();
            throw e;
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /** Initializes a standalone retained repository without opening a backend or contacting any peer. */
    public static Workspace initPeer(Path root, char[] passphrase, WireSize size) {
        if (Config.exists(root)) {
            throw new EngineException(root + " is already a syncr root; backend conversion is unsupported");
        }
        Path local = peerRoot(root);
        RandomSource random = RandomSource.secure();
        Identifier repoId = Identifier.random(random);
        Config config = new Config(repoId, size, RetainedStore.PROVIDER_ID, Map.of());
        StateStore state = StateStore.open(Config.stateDirectory(local));
        try (SecretBytes rootSecret = SecretBytes.adopt(random.bytes(32));
                SecretBytes epochRoot = SecretBytes.adopt(random.bytes(32))) {
            RetainedStore store = new RetainedStore(state, size, true);
            Bootstrap.Descriptor descriptor =
                    Bootstrap.Descriptor.initial(Identifier.parse(state.actor().value()));
            byte[] bootstrap = Bootstrap.create(
                    size,
                    repoId,
                    rootSecret,
                    epochRoot,
                    descriptor,
                    passphrase,
                    Argon2.Params.recommended(),
                    Optional.empty(),
                    random);
            store.put(BOOTSTRAP, bootstrap);
            config.save(local);
            EpochAnchor.accept(local, repoId, descriptor.epoch(), bootstrap);
            protectPeerState(local);
            Unlocked unlocked = new Unlocked(
                    List.of(KeyHierarchy.forEpoch(repoId, epochRoot)),
                    SecretBytes.adopt(epochRoot.reveal()),
                    descriptor,
                    Optional.empty());
            return new Workspace(local, config, state, store, unlocked, descriptor, Optional.empty());
        } catch (RuntimeException e) {
            state.close();
            throw e;
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    /** Unlocks solely from the retained bootstrap and membership chain. */
    public static Workspace openPeer(Path root, char[] passphrase) {
        Config config = Config.load(root);
        if (!config.providerId().equals(RetainedStore.PROVIDER_ID)
                || !config.providerConfig().isEmpty()) {
            throw new EngineException("this root is not a standalone P2P retained repository");
        }
        Path local = peerRoot(root);
        StateStore state = StateStore.open(Config.stateDirectory(local));
        Unlocked unlocked = null;
        try {
            RetainedStore store = new RetainedStore(state, config.size(), false);
            PendingRotation.resume(local, config, store);
            EpochAnchor.observe(local, config.repoId(), currentEpoch(store));
            byte[] bootstrap = latestBootstrap(store, config.size().b());
            unlocked = unlock(store, config.repoId(), config.size(), bootstrap, passphrase);
            EpochAnchor.accept(local, config.repoId(), unlocked.descriptor().epoch(), bootstrap);
            refuseIfRetired(unlocked, Identifier.parse(state.actor().value()));
            protectPeerState(local);
            return new Workspace(local, config, state, store, unlocked, unlocked.descriptor(), unlocked.membership());
        } catch (RuntimeException e) {
            if (unlocked != null) {
                unlocked.close();
            }
            state.close();
            throw e;
        } finally {
            java.util.Arrays.fill(passphrase, '\0');
        }
    }

    private static Path peerRoot(Path root) {
        try {
            java.nio.file.Files.createDirectories(root);
            Path local = root.toRealPath();
            PrivateFiles.directory(Config.stateDirectory(local));
            return local;
        } catch (java.io.IOException e) {
            throw new EngineException("cannot protect P2P local state", e);
        }
    }

    private static void protectPeerState(Path root) {
        Path directory = Config.stateDirectory(root);
        try (var files = java.nio.file.Files.list(directory)) {
            for (Path file : files.toList()) {
                if (java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    PrivateFiles.restrict(file, false);
                    try (var channel = java.nio.channels.FileChannel.open(
                            file, java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        channel.force(true);
                    }
                }
            }
            RetainedFiles.force(directory);
        } catch (java.io.IOException e) {
            throw new EngineException("cannot protect or force P2P local configuration", e);
        }
    }

    public ObjectSealer sealer() {
        return sealer;
    }

    public Bootstrap.Descriptor descriptor() {
        return descriptor;
    }

    /** The membership epoch this workspace publishes in. */
    public int epoch() {
        return descriptor.epoch();
    }

    /** The newest membership record read at unlock; empty in epoch 1. */
    public Optional<MembershipRecord> membership() {
        return membership;
    }

    /** The fence of a retired actor: where its accepted history ends; empty when it is a member. */
    public Optional<MembershipRecord.Retired> retirement(Identifier actor) {
        return membership.flatMap(
                m -> m.retired().stream().filter(r -> r.actor().equals(actor)).findFirst());
    }

    /** The current epoch's root, owned by the workspace: copy it, never close it. */
    SecretBytes epochRoot() {
        return epochRoot;
    }

    /**
     * Stops publication: the store moved to a later epoch than this workspace
     * holds keys for (the passphrase was rotated), so anything published now
     * would be unreadable to the members and is refused instead.
     */
    public void fence(String reason) {
        fence = reason;
    }

    public Optional<String> fenced() {
        return PeerEpochAccess.refusal(root)
                .map(code -> "peer epoch review required: " + code.name())
                .or(() -> Optional.ofNullable(fence));
    }

    /**
     * Why nothing may be written to the repository: the fence, or history that only a newer version
     * of syncr can read. The second one does not stop discovery or application, and it clears itself
     * once discovery has read that history. It is durable, so a restart does not reopen publication.
     */
    public Optional<String> writeRefusal() {
        return fenced().or(() -> state.reader().needsUpdate()
                ? Optional.of("the repository has history " + CommitLog.NEEDS_UPDATE
                        + ", then sync again; until then local changes stay on this device")
                : Optional.empty());
    }

    /**
     * Cuts the publication or delivery that is running at its next object, for good: the owner of
     * this workspace is closing it. What was frozen stays in the spool, and the next workspace
     * opened on the folder finishes it.
     */
    void stopPublishing() {
        stopped = true;
    }

    /** Asked before each object goes out and before a commit becomes visible. */
    void requirePublishing() {
        if (stopped) {
            throw new EngineException("the folder is being closed; its publication resumes when it is opened again");
        }
    }

    public Identifier actor() {
        return Identifier.parse(state.actor().value());
    }

    public ActorId actorId() {
        return state.actor();
    }

    public RepositoryWriter writer() {
        return new RepositoryWriter(sealer, state.actorKey());
    }

    public RepositoryReader reader() {
        return new RepositoryReader(sealer);
    }

    /** Live control records must authenticate under current keys; historical keys grant no new control. */
    RepositoryReader currentReader() {
        return new RepositoryReader(currentSealer());
    }

    /** An old epoch may supply history, but cannot supply objects for a new publication. */
    ObjectSealer currentSealer() {
        return new ObjectSealer(ring.getFirst(), config.size(), RandomSource.secure());
    }

    Downloads downloads() {
        return downloads;
    }

    public ProviderFetcher fetcher() {
        return new ProviderFetcher(history(), provider, config.size());
    }

    /** Idempotent: a shutdown hook and a try-with-resources may both get here. */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        downloads.clear();
        ring.forEach(KeyHierarchy::close);
        epochRoot.close();
        state.close();
        provider.close();
    }
}
