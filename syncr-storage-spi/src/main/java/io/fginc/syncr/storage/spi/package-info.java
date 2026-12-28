/**
 * The versioned provider contract (STORAGE-PLUGINS.md, SYN-011):
 * {@link io.fginc.syncr.storage.spi.StorageProviderFactory} discovered
 * through {@code ServiceLoader} and checked by
 * {@link io.fginc.syncr.storage.spi.Providers},
 * {@link io.fginc.syncr.storage.spi.StorageProvider} sessions with
 * paginated listing, bounded streaming reads and replayable writes,
 * {@link io.fginc.syncr.storage.spi.Capabilities} for what is optional,
 * and {@link io.fginc.syncr.storage.spi.FailureKind} for what went
 * wrong. Providers move opaque bytes and never see plaintext; the conformance
 * suite in {@code syncr-testkit} is what a provider passes before it ships.
 */
package io.fginc.syncr.storage.spi;
