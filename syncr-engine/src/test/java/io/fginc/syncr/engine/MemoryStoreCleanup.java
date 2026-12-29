package io.fginc.syncr.engine;

import io.fginc.syncr.testkit.MemoryStores;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Releases every in-memory store when a test class ends. JUnit registers it for all the classes of
 * this module, which share one JVM: the stores they leave behind would fill its heap, and a later
 * test would then lack the 64 MiB that opening a folder takes.
 */
public final class MemoryStoreCleanup implements AfterAllCallback {

    @Override
    public void afterAll(ExtensionContext context) {
        boolean nested = context.getRequiredTestClass().getEnclosingClass() != null;
        if (!nested) MemoryStores.forgetAll();
    }
}
