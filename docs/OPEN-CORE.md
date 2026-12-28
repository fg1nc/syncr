# Community and optional services

The Apache-licensed client includes local encryption, key management, synchronization,
history, [conflict handling](CONFLICTS.md), [bulk review](BULK-REVIEW.md),
[dated restore](SNAPSHOT-RESTORE.md) and [recovery](RECOVERY.md). Storage providers
can charge for their services. See [supported storage](STORAGE-PLUGINS.md).

A [relay](RELAY-OPERATOR.md) connects two online devices. It cannot provide an offline
backup. Its operator can observe connection metadata. The first pairing currently
requires a direct connection.

The [roadmap](../ROADMAP.md) describes optional hosted services and team features.
The following guarantees are design requirements for any future subscription.

## Failure and exit guarantees

1. A clean checkout builds Community with no license server, private modules,
   commercial account or activation key. The user supplies credentials for
   their own storage. A failed access check cannot stop core sync.
2. Keep the data format, recovery instructions and decryption tools available
   to Community. A paid service cannot become the only way to recover a
   repository. Test this with a clean client and no account.
3. When a subscription ends the user returns to Community with files, history
   and keys intact. They can switch to their own relay or storage. Hosted
   storage needs a published period to retrieve data before removal.
4. If SmartSync ships, offer hydration or export for outstanding placeholders
   before expiry or removal. Never interpret eviction or an unavailable
   placeholder as a deletion. If storage is offline, preserve recovery state
   and report the incomplete step.
5. Restoring a previous file, verifying bytes and migrating storage never
   depend on an account or licensing service. Remote storage still needs its
   own connectivity.

## Ownership and distribution

The application, storage SPI and documentation use the [Apache license](../LICENSE).
The relay is a separate program, free to use but closed. You may run it for yourself,
your organization and people you know, and not sell it or a service based on it. Its
protocol is public, so anyone may write another relay. [ADR-093](DECISIONS.md) records
the reasons. Apache-2.0 also lets others sell the application, subject to its terms. See
[NOTICE](../NOTICE) and the [contribution terms](../CONTRIBUTING.md). Review third-party licenses and
branding separately.

The [libraries](LIBRARY.md) let other Java programs use the engine, without a promise of
compatibility before 1.0. See the [plugin proposal](PLUGIN-ARCHITECTURE.md) for extension boundaries.
