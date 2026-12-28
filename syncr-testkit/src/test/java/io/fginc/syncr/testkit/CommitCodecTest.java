package io.fginc.syncr.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.ActorId;
import io.fginc.syncr.model.Attributes;
import io.fginc.syncr.model.Content;
import io.fginc.syncr.model.Dot;
import io.fginc.syncr.model.Operations;
import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import io.fginc.syncr.model.VersionId;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class CommitCodecTest {

    @Test
    void roundTripsVersionsAndRejectsTruncation() {
        RepositoryPath path = new RepositoryPath("docs/notes.txt");
        Version a1 = Operations.create(
                new VersionId("a1"), path, new Dot(new ActorId("A"), 1), new Content("sha256:x", 1), Attributes.none());
        Version b1 = Operations.edit(
                new VersionId("b1"), a1, new Dot(new ActorId("B"), 1), new Content("sha256:y", 2), Attributes.none());
        Version t = Operations.delete(new VersionId("t"), b1, new Dot(new ActorId("A"), 2));
        byte[] bytes = CommitCodec.encode(List.of(a1, b1, t));
        assertEquals(List.of(a1, b1, t), CommitCodec.decode(bytes).orElseThrow());
        for (int cut = 0; cut < bytes.length; cut++) {
            assertTrue(CommitCodec.decode(Arrays.copyOf(bytes, cut)).isEmpty(), "cut at " + cut);
        }
    }
}
