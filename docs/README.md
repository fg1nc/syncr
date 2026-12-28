# Syncr documentation

Start with the [published user guides](https://docs.getsyncr.io/) or choose a task below.
The source files on this page track `main`. Check the [release notes](https://github.com/fg1nc/syncr/releases)
when using an older build.

## Set up and recover

| Task | Guides |
| --- | --- |
| Connect a folder | [First sync](GETTING-STARTED.md) · [Storage providers](PROVIDER-QUICKSTART.md) |
| Add a device | [Share a repository](SHARING.md) · [Direct pairing](P2P-CLI.md) |
| Review edits | [Conflicts](CONFLICTS.md) · [Bulk changes](BULK-REVIEW.md) |
| Recover data | [Copy by date](SNAPSHOT-RESTORE.md) · [Rebuild or restore](RECOVERY.md) |
| Build on Syncr | [Use it in a Java project](LIBRARY.md) |

## Run Syncr

- [Installation and upgrades](DISTRIBUTION.md) · [Platform support](DESKTOP-READINESS.md)
- [Desktop alerts](DESKTOP-HEALTH.md) · [CLI and desktop behavior](CLI-DESKTOP.md)
- [Sync direction and schedules](SYNC-POLICY.md) · [Maintenance](MAINTENANCE.md) · [Migration](MIGRATION.md)
- [Device discovery](P2P-DISCOVERY.md) · [Operating a relay](RELAY-OPERATOR.md)

## Understand the implementation

- [Security model](SECURITY.md) · [Design decisions](DECISIONS.md) · [References](REFERENCES.md)
- [Storage format](FORMAT.md) · [Synchronization](PROTOCOL.md) · [State machines](STATE-MACHINES.md)
- [Local state](LOCAL-STATE.md) · [Storage providers and SPI](STORAGE-PLUGINS.md) · [Plugin proposal](PLUGIN-ARCHITECTURE.md)
- [Peer protocol](P2P.md) · [Peer storage](P2P-LOCAL-STORAGE.md) · [Relay protocol](RELAY.md)
- [Community and optional services](OPEN-CORE.md) · [Roadmap](../ROADMAP.md)

## Test and contribute

- [Contributing](../CONTRIBUTING.md) · [CI trust boundaries](CI-TRUST.md) · [Test strategy](TEST-STRATEGY.md)
- [Local test servers](LOCAL-TESTS.md) · [Peer tests](P2P-SMOKE.md) · [Hybrid tests](HYBRID-SMOKE.md)
- [Storage cost model](COST-MODEL.md) · [Provider checks](PROVIDER-RELEASE.md) · [Pilot protocol](BETA.md)
- [macOS menu bar](../macos/SyncrMenuBar/README.md) · [Windows tray](../windows/SyncrTray/BUILD.md)

[Experiments](probes/), [measurements](evidence/) and [security reviews](security/)
record results for particular revisions. Consult the current contracts above for supported behavior.

## Updating the guides

The eight setup and recovery pages above are the inputs selected in
[build_public_docs.py](../build_public_docs.py). Editing a guide updates the existing URL.
To add a guide, review the entire file for publication, then add it to the builder and this index.
Everything committed to this repository is public, including files outside the website.

From the repository root in an isolated Python 3.12 environment, run

```sh
python -m pip install mkdocs-material==9.6.14
python build_public_docs.py
```

Inspect `public-docs/` locally. Commit only the sources. The
[documentation workflow](../.github/workflows/public-docs.yml) builds changes on pull requests
and deploys from `main` after merge.
