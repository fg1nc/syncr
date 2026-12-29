# Syncr roadmap

Check [VERSION](VERSION) for the source version and [releases](https://github.com/fg1nc/syncr/releases)
for published builds. These milestones describe priorities and can change.

## Release plan

| Target | User outcome | Validation |
| --- | --- | --- |
| 1.0 | Install, sync and recover with the standalone client, reclaim storage safely and connect Windows peers | Demonstrate recovery after interruptions and preserve pending edits on offline devices. Then verify signed packages, [desktop support](docs/DESKTOP-READINESS.md), [storage compatibility](docs/PROVIDER-RELEASE.md) and the [four-week pilot](docs/BETA.md). |
| 1.1 | Use S3-compatible services, review large changes more easily and restore a folder at a chosen time | Pass the storage conformance suite on each documented service and verify restored bytes. |
| 1.2 | Connect devices across networks through an optional hosted relay | Test pairing and synchronization on each supported platform. |
| 1.3 | Evaluate on-demand files | Verify that evicting a local copy cannot propagate a deletion. |
| 2.0 | Explore team administration | Validate identity, access policies and audit requirements. |

## Compatibility and recovery

The [repository format](docs/FORMAT.md), [sync protocol](docs/PROTOCOL.md) and
[security model](docs/SECURITY.md) define client behavior. See the [decision register](docs/DECISIONS.md)
for design history and [Community guarantees](docs/OPEN-CORE.md) for the boundary between the client
and optional services.

## Contributing

Start with the [documentation index](docs/README.md) and [test strategy](docs/TEST-STRATEGY.md).
Check [open issues](https://github.com/fg1nc/syncr/issues) before proposing a change.
