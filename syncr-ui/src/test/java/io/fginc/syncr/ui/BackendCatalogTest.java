package io.fginc.syncr.ui;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BackendCatalogTest {
    @Test
    void rendersAndValidatesProviderMetadata() {
        String json = BackendCatalog.json(Set.of("sftp"), Set.of("sftp"));
        assertTrue(json.contains("\"control\":\"number\""));
        assertTrue(json.contains("\"max\":65535"));
        assertTrue(json.contains("\"control\":\"password\""));
        var values = new java.util.HashMap<>(
                Map.of("f.host", "example.com", "f.user", "a", "f.root", "/repo", "f.password", " secret "));
        var split = BackendCatalog.split("sftp", values);
        assertFalse(split.config().containsKey("password"));
        assertEquals(" secret ", split.secrets().get("password"));
        values.put("f.port", "65536");
        assertThrows(IllegalArgumentException.class, () -> BackendCatalog.split("sftp", values));
        values.put("f.port", "22");
        values.put("f.unexpected", "no");
        assertThrows(IllegalArgumentException.class, () -> BackendCatalog.split("sftp", values));
    }
}
