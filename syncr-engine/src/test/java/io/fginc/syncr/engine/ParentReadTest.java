package io.fginc.syncr.engine;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.filesystem.Scanner;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ParentReadTest {
    @TempDir
    Path temp;

    @Test
    void compareAndVerifySeparately() throws Exception {
        boolean large = "1".equals(System.getenv("SYNCR_PARENT_BENCHMARK"));
        for (boolean rewrite : new boolean[] {false, true}) {
            for (int width : new int[] {1, 8}) {
                run(width, rewrite, large);
            }
        }
    }

    private void run(int width, boolean rewrite, boolean large) throws Exception {
        WireSize size = large ? WireSize.defaults() : Corpus.SIZE;
        Path root = Files.createDirectory(temp.resolve(width + "-" + rewrite));
        Path file = root.resolve("data");
        byte[] content = Corpus.bytes(81, large ? 64 << 20 : 10 * size.payloadCapacity());
        try (Workspace ws = Workspace.init(
                root,
                "filesystem",
                Map.of(
                        "root",
                        Files.createDirectory(temp.resolve("store" + width + rewrite))
                                .toString()),
                Corpus.PASSPHRASE.toCharArray(),
                size,
                Providers.discover())) {
            Files.write(file, content);
            assertTrue(new Publisher(ws).publish().published());
            if (rewrite) new java.util.Random(13).nextBytes(content);
            else content[content.length / 2] ^= 1;
            Files.write(file, content);

            AtomicInteger active = new AtomicInteger(),
                    peak = new AtomicInteger(),
                    parent = new AtomicInteger(),
                    verify = new AtomicInteger(),
                    puts = new AtomicInteger();
            StorageProvider original = ws.provider();
            StorageProvider delayed = (StorageProvider) java.lang.reflect.Proxy.newProxyInstance(
                    StorageProvider.class.getClassLoader(),
                    new Class<?>[] {StorageProvider.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("parallelTransfers")) return width;
                        if (method.getName().equals("put")) puts.incrementAndGet();
                        boolean reading = (method.getName().equals("get")
                                        || method.getName().equals("getBytes"))
                                && ((ObjectKey) args[0]).namespace().startsWith("objects/");
                        boolean comparing = reading && puts.get() == 0;
                        if (reading) {
                            if (comparing) {
                                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                                parent.incrementAndGet();
                            } else verify.incrementAndGet();
                            Thread.sleep(large ? 50 : 4);
                        }
                        try {
                            return method.invoke(original, args);
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            throw failure.getCause();
                        } finally {
                            if (comparing) active.decrementAndGet();
                        }
                    });
            var field = Workspace.class.getDeclaredField("provider");
            field.setAccessible(true);
            field.set(ws, delayed);
            long start = System.nanoTime();
            long[] frozen = {0};
            var outcome = new Publisher(ws, point -> {
                        if (point.equals("after-spool")) frozen[0] = System.nanoTime();
                    })
                    .publish(Scanner.HashPolicy.ALL);
            long end = System.nanoTime();
            field.set(ws, original);
            assertTrue(outcome.published(), outcome.toString());
            assertTrue(peak.get() <= width);
            assertTrue(peak.get() * size.b() <= Transfers.BUDGET_BYTES);
            if (!rewrite) {
                assertEquals(large ? 65 : 10, parent.get());
                assertEquals(large ? 3 : 2, verify.get());
                assertEquals(large ? 4 : 3, puts.get());
                if (width > 1) assertTrue(peak.get() > 1);
            } else assertTrue(parent.get() < (large ? 65 : 10));
            if (large)
                System.out.printf(
                        "rewrite=%s width=%d peak=%d parent=%d verify=%d puts=%d freezeMs=%d publishMs=%d%n",
                        rewrite,
                        width,
                        peak.get(),
                        parent.get(),
                        verify.get(),
                        puts.get(),
                        (frozen[0] - start) / 1000000,
                        (end - start) / 1000000);
            Path restored = temp.resolve("restored" + width + rewrite);
            new Restorer(ws).restore(restored);
            assertArrayEquals(content, Files.readAllBytes(restored.resolve("data")));
        }
    }
}
