package io.fginc.syncr.storage.sftp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.storage.spi.Credentials;
import io.fginc.syncr.storage.spi.FailureKind;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageException;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.SftpEventListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SftpReadBoundsTest {

    @TempDir
    Path directory;

    @Test
    void aServerThatGrowsTheFileAfterStatCannotOverflowTheDestination() throws IOException {
        int limit = 8192;
        AtomicBoolean grew = new AtomicBoolean();
        SftpEventListener growBeforeRead = new SftpEventListener() {
            @Override
            public void reading(
                    ServerSession session,
                    String handle,
                    FileHandle file,
                    long offset,
                    byte[] data,
                    int dataOffset,
                    int requested)
                    throws IOException {
                if (file.getFile().getFileName().toString().equals("growing") && grew.compareAndSet(false, true)) {
                    Files.write(file.getFile(), new byte[limit], StandardOpenOption.APPEND);
                }
            }
        };
        try (SftpTestServer server = SftpTestServer.start(directory, null, growBeforeRead);
                StorageProvider provider = new SftpStorageProviderFactory()
                        .open(
                                server.config("/repo"),
                                Credentials.of(Map.of(SftpStorageProviderFactory.PASSWORD, SftpTestServer.PASSWORD)))) {
            ObjectKey key = new ObjectKey("objects", "growing");
            provider.put(key, new byte[limit]);
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            StorageException failure = assertThrows(StorageException.class, () -> provider.get(key, received, limit));
            assertEquals(FailureKind.INTEGRITY_FAILURE, failure.kind());
            assertTrue(grew.get(), "the remote file must grow between STAT and READ");
            assertTrue(received.size() <= limit, "received " + received.size() + " bytes, limit " + limit);
            assertEquals(2L * limit, Files.size(server.root().resolve("repo/objects/growing")));
        }
    }
}
