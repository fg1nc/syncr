package io.fginc.syncr.cli;

import static org.junit.jupiter.api.Assertions.*;

import io.fginc.syncr.storage.spi.Providers;
import io.fginc.syncr.storage.spi.StorageProviderFactory;
import io.fginc.syncr.testkit.MemoryStorageProviderFactory;
import java.util.List;
import java.util.ServiceLoader;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class StorageRegistryTest {
    @Test
    void generatedRegistryIncludesAllProductionDescriptorsButNoTestFixtures() {
        var expected = new TreeSet<String>();
        for (var factory : ServiceLoader.load(StorageProviderFactory.class)) {
            if (!(factory instanceof MemoryStorageProviderFactory)) expected.add(factory.id());
        }
        assertEquals(expected, StorageRegistry.INSTANCE.ids());
        assertFalse(expected.contains("memory"));
        SyncrCli.commandLine();
        assertSame(StorageRegistry.INSTANCE, Providers.discover());
    }

    @Test
    void completionAndParsingUseInstalledIdsAndPreserveFtps() {
        var expected = new TreeSet<>(StorageRegistry.INSTANCE.ids());
        expected.add("ftps");
        for (String command : List.of("init", "connect", "peer backend")) {
            var parser = SyncrCli.commandLine();
            for (String part : command.split(" "))
                parser = parser.getSubcommands().get(part);
            var option = parser.getCommandSpec().findOption("--backend");
            var candidates = new TreeSet<String>();
            option.completionCandidates().forEach(candidates::add);
            assertEquals(expected, candidates);
        }
        var converter = new Backends.Names();
        assertEquals("s3", converter.convert("S3"));
        assertEquals("ftps", converter.convert("FtPs"));
        assertThrows(picocli.CommandLine.TypeConversionException.class, () -> converter.convert("memory"));
    }

    @Test
    void aDifferentRegistryNeedsNoCliListAndGetsNoFtpAlias() {
        var registry = Providers.of(List.of(new MemoryStorageProviderFactory()));
        assertEquals(List.of("memory"), Backends.Names.names(registry));
    }
}
