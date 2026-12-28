package io.fginc.syncr.storage.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProvidersTest {

    private static StorageProviderFactory factory(String id, int version) {
        return new StorageProviderFactory() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public int spiMajorVersion() {
                return version;
            }

            @Override
            public StorageProvider open(Map<String, String> config, Credentials credentials) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void registersDistinctCompatibleFactories() {
        Providers providers = Providers.of(List.of(factory("a", 1), factory("b", 1)));
        assertEquals(java.util.Set.of("a", "b"), providers.ids());
        assertTrue(providers.factory("a").isPresent());
        assertTrue(providers.factory("zzz").isEmpty());
    }

    @Test
    void rejectsDuplicateIds() {
        StorageException e =
                assertThrows(StorageException.class, () -> Providers.of(List.of(factory("a", 1), factory("a", 1))));
        assertEquals(FailureKind.INVALID_CONFIGURATION, e.kind());
    }

    @Test
    void rejectsIncompatibleSpiVersions() {
        StorageException e = assertThrows(StorageException.class, () -> Providers.of(List.of(factory("a", 2))));
        assertEquals(FailureKind.UNSUPPORTED, e.kind());
    }

    @Test
    void credentialsNeverRender() {
        Credentials c = Credentials.of(Map.of("token", "hunter2"));
        assertEquals("hunter2", c.get("token").orElseThrow());
        assertTrue(!c.toString().contains("hunter2"));
    }

    @Test
    void objectKeysArePlainSegmentsWithHierarchicalNamespaces() {
        for (String bad : List.of("", " ", "a/b", "..", ".", ".hidden", "a\\b", "a\nb")) {
            assertThrows(IllegalArgumentException.class, () -> new ObjectKey("commits", bad), bad);
        }
        for (String bad : List.of("", "a//b", "/a", "a/", "a/../b", "a/.x")) {
            assertThrows(IllegalArgumentException.class, () -> new ObjectKey(bad, "name"), bad);
        }
        assertEquals("commits/abc", new ObjectKey("commits", "abc").toString());
        assertEquals("objects/ab/xyz", new ObjectKey("objects/ab", "xyz").toString(), "namespaces are hierarchical");
    }
}
