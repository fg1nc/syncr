package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.engine.Invite;
import io.fginc.syncr.storage.spi.Providers;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OnlineBackendsTest {
    @Test
    void locationsAndSecretsStaySeparate(@TempDir Path temp) throws Exception {
        var file = Files.writeString(
                temp.resolve("credentials"),
                "accessKeyId=test\nsecretAccessKey=test\nclientId=test\nclientSecret=test\nrefreshToken=test\n");
        for (var backend : List.of("s3", "gdrive")) {
            String location = backend.equals("s3") ? "s3://bucket/prefix" : "folder";
            var target = Backends.target(backend, location, null, null, file);
            assertEquals(Map.of("root", location.replace("s3://", "")), target.config());
            var invite = new Invite(target.providerId(), target.config(), "a".repeat(26), Optional.empty());
            var peer = Backends.fromInvite(invite, null, null, file);
            assertEquals(target.config(), peer.config());
            try (var store = Providers.discover()
                    .factory(peer.providerId())
                    .orElseThrow()
                    .open(peer.config(), peer.credentials())) {
                assertNotNull(store.capabilities());
            }
        }
    }
}
