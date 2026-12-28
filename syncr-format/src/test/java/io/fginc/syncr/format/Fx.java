package io.fginc.syncr.format;

import io.fginc.syncr.crypto.ActorKey;
import io.fginc.syncr.crypto.Identifier;
import io.fginc.syncr.crypto.KeyHierarchy;
import io.fginc.syncr.crypto.RandomSource;
import io.fginc.syncr.crypto.SecretBytes;
import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Deterministic repository setup shared by the format tests and the fixture generator. */
final class Fx {

    /** The smallest B keeps tests fast; P = 262,096. */
    static final WireSize SIZE = new WireSize(WireSize.MIN);

    final RandomSource random;
    final Identifier repoId;
    final ActorKey key;
    final Identifier actor;
    final ObjectSealer sealer;
    final Map<String, byte[]> store = new HashMap<>();
    final ObjectFetcher fetcher = (ns, name) -> {
        byte[] b = store.get(ns + "/" + name);
        if (b == null) {
            throw new io.fginc.syncr.crypto.FormatException("missing " + ns + "/" + name);
        }
        return b;
    };
    private long seq;

    Fx(long seed) {
        random = RandomSource.seeded(seed);
        repoId = Identifier.random(random);
        key = ActorKey.generate(random);
        actor = key.actor();
        KeyHierarchy keys = KeyHierarchy.forEpoch(repoId, SecretBytes.adopt(random.bytes(32)));
        sealer = new ObjectSealer(keys, SIZE, random);
    }

    void store(SealedObject object) {
        store.put(object.namespace() + "/" + object.name(), object.bytes());
    }

    void storeAll(Iterable<SealedObject> objects) {
        objects.forEach(this::store);
    }

    long nextSeq() {
        return ++seq;
    }

    Version fileVersion(String path, byte[] bytes) {
        long s = nextSeq();
        return new Version(
                new VersionId(Identifier.random(random).encoded()),
                new RepositoryPath(path),
                Kind.FILE,
                new Dot(new ActorId(actor.encoded()), s),
                VersionVector.of(Map.of(new ActorId(actor.encoded()), s)),
                Set.of(),
                new Content(Sha256.hex(Sha256.of(bytes)), bytes.length),
                Attributes.of(Map.of("mtime", "1700000000", "mode", "0644")));
    }

    Version tombstone(String path) {
        long s = nextSeq();
        return new Version(
                new VersionId(Identifier.random(random).encoded()),
                new RepositoryPath(path),
                Kind.TOMBSTONE,
                new Dot(new ActorId(actor.encoded()), s),
                VersionVector.of(Map.of(new ActorId(actor.encoded()), s)),
                Set.of(),
                null,
                Attributes.none());
    }

    static byte[] bytes(long seed, int length) {
        byte[] out = new byte[length];
        new Random(seed).nextBytes(out);
        return out;
    }
}
