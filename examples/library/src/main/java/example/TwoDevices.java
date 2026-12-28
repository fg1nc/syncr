package example;

import io.fginc.syncr.crypto.WireSize;
import io.fginc.syncr.engine.ManualSync;
import io.fginc.syncr.engine.Restorer;
import io.fginc.syncr.engine.Workspace;
import io.fginc.syncr.storage.spi.Providers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Two folders synchronized through an encrypted storage directory, then restored into a third one.
 * Everything is created in a temporary directory.
 */
public final class TwoDevices {
    public static void main(String[] args) throws IOException {
        Path base = Files.createTempDirectory("syncr-example-").toRealPath();
        Path settings = Files.createDirectory(base.resolve("settings"));
        Path laptop = Files.createDirectory(base.resolve("laptop"));
        Path desktop = Files.createDirectory(base.resolve("desktop"));
        Map<String, String> storage = Map.of("root", base.resolve("storage").toString());
        Providers providers = Providers.discover();

        Files.writeString(laptop.resolve("notes.txt"), "written on the laptop");

        // The passphrase array is wiped by each call, so every call gets its own.
        try (Workspace first =
                Workspace.init(laptop, "filesystem", storage, passphrase(), WireSize.defaults(), providers)) {
            check(ManualSync.run(first, settings));

            try (Workspace second = Workspace.connect(
                    desktop, "filesystem", storage, first.config().repoId(), passphrase(), providers)) {
                check(ManualSync.run(second, settings));
                new Restorer(second).restore(base.resolve("restored"));
            }
        }

        for (String folder : new String[] {"desktop", "restored"}) {
            String text = Files.readString(base.resolve(folder).resolve("notes.txt"));
            if (!text.equals("written on the laptop")) throw new IllegalStateException(folder + ": " + text);
        }
        System.out.println("synchronized and restored in " + base);
    }

    private static char[] passphrase() {
        return "an example passphrase".toCharArray();
    }

    private static void check(ManualSync sync) {
        if (!sync.result().complete()) {
            throw new IllegalStateException(sync.result().detail());
        }
    }
}
