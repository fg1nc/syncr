package io.fginc.syncr.storage.spi;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Implemented by a factory whose configuration pins a server's identity: an
 * SSH host key today. A front end asks what a first connection would have to
 * trust, shows it to the user, and records the answer.
 *
 * <p>The pinning is what the connection is worth: credentials go to whoever
 * answers on that address, so a server that is not the one the user meant is
 * a server that now holds their password. A provider therefore refuses an
 * unknown server rather than learning it, and only a person who has read the
 * fingerprint decides otherwise — never the code that wanted the connection.
 *
 * <p>Implementations must not offer any credential while probing.
 */
public interface ServerTrust {

    /** How the key a server offers compares with what the trust store already holds. */
    enum Status {
        /** The store holds this key: a connection verifies without asking anyone. */
        TRUSTED,
        /** The store holds no key of this kind for this server; a person may add it. */
        UNKNOWN,
        /**
         * The store holds a different key for this server, or one marked revoked. Never offer to
         * replace it: this is what an interception looks like from here, and the two cases cannot
         * be told apart without asking the server's operator.
         */
        CONFLICT
    }

    /** What one server offered, and how it stands against the trust store. */
    record Offer(
            String host,
            int port,
            String keyType,
            String fingerprint,
            Path store,
            Status status,
            List<String> alreadyTrusted) {

        public Offer {
            alreadyTrusted = List.copyOf(alreadyTrusted);
        }
    }

    /**
     * Asks the server what key it presents and abandons the connection with the
     * answer; nothing is authenticated and nothing is written.
     *
     * @throws StorageException {@link FailureKind#RETRYABLE_TRANSPORT} when the server did not answer,
     *     {@link FailureKind#INVALID_CONFIGURATION} when the configuration cannot name a server
     */
    Offer probe(Map<String, String> config);

    /**
     * Records {@code fingerprint} as trusted for the server {@code config} names,
     * and returns the offer as it now stands.
     *
     * <p>The server is asked again and must still present that exact key: the user
     * answered about a fingerprint they read, not about whatever answers next. An
     * already trusted key is left alone rather than written twice.
     *
     * @throws StorageException {@link FailureKind#INVALID_CONFIGURATION} when the key on offer is
     *     not the one accepted, or when the server is known with a different key
     */
    Offer trust(Map<String, String> config, String fingerprint);
}
