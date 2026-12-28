package io.fginc.syncr.engine.peer;

import io.fginc.syncr.engine.PrivateFiles;
import io.fginc.syncr.engine.SecretPlacement;
import java.io.IOException;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;

/**
 * This device's relay routes: importing an admission credential, forgetting one, and switching one
 * off without throwing it away. Importing is the one with the checks — everything that can be
 * established without contacting anyone — and the two owner-only files that record the result.
 *
 * <p>The checks live here rather than in the command that first held them because the same import
 * now happens in two places — the command itself on a device with no daemon, and the daemon's
 * control channel on a device that has one. A check that existed in only one of them would be a
 * check anyone could walk around by starting or stopping a process, and the whole point of making
 * them is that a credential rejected by a relay days later is a failure nobody can read.
 */
public final class RelayRoutes {

    private RelayRoutes() {}

    /**
     * Verifies the credential against the operator's key, this device and the approved peer, then
     * stores it beside the peer configuration and records the route to present it on.
     *
     * @param repoId the repository the folder's approved peer entry names
     * @param peerDeviceId the device that folder is paired with
     * @param deviceId this installation's own fingerprint
     * @throws io.fginc.syncr.engine.EngineException when the credential file or the
     *     configuration directory lies in a synchronized folder; nothing has been written
     * @throws IllegalArgumentException with a message fit for the person who ran the command;
     *     nothing has been written when it is thrown
     */
    public static RelayConfiguration.Entry admit(
            Path configDir,
            String repoId,
            String peerDeviceId,
            String deviceId,
            String host,
            int port,
            Path credentialFile,
            PublicKey issuer)
            throws IOException {
        SecretPlacement.requireOutside(
                configDir,
                List.of(
                        new SecretPlacement.Secret(SecretPlacement.Kind.CONFIGURATION, configDir),
                        new SecretPlacement.Secret(SecretPlacement.Kind.RELAY_CREDENTIAL, credentialFile)));
        RelayCredential credential = RelayCredential.load(credentialFile);
        RelayCredential.Claims claims = credential.claims();

        // An unsigned credential is not a credential. Refusing it here costs one line; accepting
        // it means a relay rejects this device later for no visible reason.
        if (!credential.verify(issuer)) {
            throw new IllegalArgumentException("this credential is not signed by that issuer key");
        }
        if (!claims.deviceId().equals(deviceId)) {
            throw new IllegalArgumentException("this credential was issued to device " + claims.deviceId()
                    + ", not to this one (" + deviceId + ")");
        }
        if (!claims.repoId().equals(repoId)) {
            throw new IllegalArgumentException(
                    "this credential is for repository " + claims.repoId() + ", and this folder is " + repoId);
        }
        if (!claims.peerDeviceId().equals(peerDeviceId)) {
            throw new IllegalArgumentException("this credential pairs with device " + claims.peerDeviceId()
                    + ", and the approved peer for this folder is " + peerDeviceId);
        }
        if (!credential.current(Instant.now())) {
            throw new IllegalArgumentException("this credential is not valid now (it expires "
                    + Instant.ofEpochSecond(claims.expiresAt()) + "); ask the operator for a current one");
        }

        // A file name derived from the credential itself, so two credentials never collide and no
        // caller chooses a path.
        String name = claims.credentialId() + ".credential";
        RelayConfiguration.Entry entry =
                new RelayConfiguration.Entry(claims.repoId(), host, port, claims.relayId(), issuer, name, true);
        PrivateFiles.directory(RelayConfiguration.directory(configDir));
        credential.save(RelayConfiguration.credentialFile(configDir, entry));
        RelayConfiguration.load(configDir).with(entry).save(configDir);
        return entry;
    }

    /** Forgets a repository's relay and deletes the credential it selected; false if there was none. */
    public static boolean forget(Path configDir, String repoId) throws IOException {
        RelayConfiguration configuration = RelayConfiguration.load(configDir);
        var entry = configuration.find(repoId);
        if (entry.isEmpty()) return false;
        configuration.without(repoId).save(configDir);
        java.nio.file.Files.deleteIfExists(RelayConfiguration.credentialFile(configDir, entry.orElseThrow()));
        return true;
    }

    /**
     * Keeps a repository's relay but stops or resumes using it; false if there is no relay to
     * switch. Disabling deliberately keeps the credential: a relay turned off for an afternoon is
     * not a relay the operator has to issue again.
     */
    public static boolean switched(Path configDir, String repoId, boolean enabled) throws IOException {
        RelayConfiguration configuration = RelayConfiguration.load(configDir);
        var found = configuration.find(repoId);
        if (found.isEmpty()) return false;
        RelayConfiguration.Entry current = found.orElseThrow();
        configuration
                .with(new RelayConfiguration.Entry(
                        current.repoId(),
                        current.host(),
                        current.port(),
                        current.relayId(),
                        current.issuerKey(),
                        current.credential(),
                        enabled))
                .save(configDir);
        return true;
    }
}
