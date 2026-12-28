# Community, Pro and Business

Syncr is one application for everyone. An offer adds services around it and
never removes a Community feature. The application is open source.

## What each offer includes

| Offer | Includes | Status |
| --- | --- | --- |
| **Community**, free | The whole application: sync, encryption, key management, conflicts, integrity checks, history, dated restore, clean-client recovery and migration. The [review of bulk changes](BULK-REVIEW.md) and [folder copy as of a date](SNAPSHOT-RESTORE.md). Every storage provider, CLI, daemon, desktop clients, peer and hybrid modes. A free relay to host yourself, whose source is closed | Pre-release |
| **Pro**, paid | Community plus a relay operated by Syncr. Hosted encrypted storage and SmartSync are candidates, each with its own decision | Planned to open with V1.2 |
| **Business**, paid | Pro plus team administration: SSO, roles, fleet policy and audit | Planned for V2.0, after pilot companies confirm the needs |

The first intended customers are freelancers and small teams who want
encrypted sync without running a server. Prices are undecided.

App versions and offers are separate. Community improves with every version.
Pro opens on a given version and stays the same application.

Check [desktop support](DESKTOP-READINESS.md) and
[storage compatibility](STORAGE-PLUGINS.md) for available features. Windows
currently supports storage-backed folders only. A provider can still require
an account and charge for storage.

## Why services come first

Access to a hosted service is checked on the server, so the application needs
no license check. SmartSync would be paid code inside the application. It
needs a private module and offline entitlements, so it comes after the
hosted services and only if its prototype succeeds.

The relay is live-only. Both devices must be online together, it stores
nothing, and today the first pairing needs a direct connection. See
[what a relay does not do](RELAY-OPERATOR.md#what-a-relay-does-not-do). The
Pro scope therefore starts with a decision on hosted storage. The operator of
a relay or store cannot read file contents but can observe connection
metadata. Say so to customers.

A public plugin SDK, MultiCloud and Automation wait for demand. Automation
stays free if built.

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

Keep the relay, service operations, billing, customer records and any paid module in
separate private projects. Build and sign each product separately. Never
bundle a proprietary binary into a Community distribution or assume
eligibility for free signing. No pricing, provider enrollment or trademark
policy is decided here.

See the [plugin proposal](PLUGIN-ARCHITECTURE.md)
and [release plan](../ROADMAP.md).
