package io.fginc.syncr.testkit;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Kind;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import io.fginc.syncr.model.VersionVector;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A stand-in for the authenticated commit format: a text encoding of versions
 * with a trailer. A truncated object has no trailer and decodes to empty,
 * which is how the simulator models "not a complete authenticated object".
 */
public final class CommitCodec {

    private static final String HEADER = "syncr-sim-commit 1\n";
    private static final String TRAILER = "END\n";

    private CommitCodec() {}

    public static byte[] encode(List<Version> versions) {
        StringBuilder sb = new StringBuilder(HEADER);
        for (Version v : versions) {
            sb.append(v.id().value())
                    .append('\t')
                    .append(v.path().value())
                    .append('\t')
                    .append(v.kind().name())
                    .append('\t')
                    .append(v.dot().actor().value())
                    .append('\t')
                    .append(v.dot().sequence())
                    .append('\t')
                    .append(vector(v.vector()))
                    .append('\t')
                    .append(String.join(
                            ",",
                            v.parents().stream().map(VersionId::value).sorted().toList()))
                    .append('\t')
                    .append(
                            v.content() == null
                                    ? "-"
                                    : v.content().digest() + ":" + v.content().length())
                    .append('\n');
        }
        return sb.append(TRAILER).toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Empty when the bytes are not a complete commit. */
    public static Optional<List<Version>> decode(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.startsWith(HEADER) || !text.endsWith(TRAILER)) {
            return Optional.empty();
        }
        List<Version> versions = new ArrayList<>();
        String body = text.substring(HEADER.length(), text.length() - TRAILER.length());
        for (String line : body.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] f = line.split("\t", -1);
            if (f.length != 8) {
                return Optional.empty();
            }
            Kind kind = Kind.valueOf(f[2]);
            Dot dot = new Dot(new ActorId(f[3]), Long.parseLong(f[4]));
            Set<VersionId> parents = new LinkedHashSet<>();
            if (!f[6].isEmpty()) {
                for (String p : f[6].split(",")) {
                    parents.add(new VersionId(p));
                }
            }
            Content content = null;
            if (!f[7].equals("-")) {
                int colon = f[7].lastIndexOf(':');
                content = new Content(f[7].substring(0, colon), Long.parseLong(f[7].substring(colon + 1)));
            }
            versions.add(new Version(
                    new VersionId(f[0]),
                    new RepositoryPath(f[1]),
                    kind,
                    dot,
                    parseVector(f[5]),
                    parents,
                    content,
                    Attributes.none()));
        }
        return Optional.of(versions);
    }

    private static String vector(VersionVector vector) {
        StringBuilder sb = new StringBuilder();
        vector.counters().forEach((a, c) -> {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(a.value()).append('=').append(c);
        });
        return sb.toString();
    }

    private static VersionVector parseVector(String text) {
        Map<ActorId, Long> counters = new LinkedHashMap<>();
        if (!text.isEmpty()) {
            for (String part : text.split(",")) {
                int eq = part.indexOf('=');
                counters.put(new ActorId(part.substring(0, eq)), Long.parseLong(part.substring(eq + 1)));
            }
        }
        return VersionVector.of(counters);
    }
}
