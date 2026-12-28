# Syncr

Synchronize folders between trusted devices. Store encrypted copies with a provider,
connect devices directly, or use both paths for the same folder. When two devices
edit the same file independently, Syncr keeps both versions for you to compare.

[User guides](https://docs.getsyncr.io/) · [Documentation index](docs/README.md) · [Roadmap](ROADMAP.md) · [Contributing](CONTRIBUTING.md)

**Pre-release.** Use disposable files for your first test. Keep an independent
backup and practise restoring it before relying on Syncr.

## Try it

From a checkout with JDK 25, build the CLI and check the version.

```sh
./gradlew :syncr-cli:installDist
./syncr-cli/build/install/syncr/bin/syncr --version
```

On Windows use `gradlew.bat :syncr-cli:installDist` and the generated `syncr.bat`.
See [installation and upgrades](docs/DISTRIBUTION.md) for other options.

| What you want to do | Start here |
| --- | --- |
| Sync a folder through storage | [First sync](docs/GETTING-STARTED.md) and [provider setup](docs/PROVIDER-QUICKSTART.md) |
| Connect a second device | [Share a repository](docs/SHARING.md) or [pair directly](docs/P2P-CLI.md) |
| Inspect unexpected changes | [Resolve conflicts](docs/CONFLICTS.md) and [review bulk edits](docs/BULK-REVIEW.md) |
| Get a file back | [Restore by date](docs/SNAPSHOT-RESTORE.md) or [rebuild a folder](docs/RECOVERY.md) |

Windows supports storage-backed folders. Direct and hybrid folders require macOS or Linux.
See [desktop support](docs/DESKTOP-READINESS.md) and [provider compatibility](docs/STORAGE-PLUGINS.md)
before choosing a setup. Amazon S3 and Google Drive are experimental.

## Commands

From a synchronized folder, run `syncr status` to see pending changes and
`syncr sync` to receive and publish edits. Use `--folder` to select another root.
See [everyday commands](docs/GETTING-STARTED.md#working-from-a-folder).

## Recovery

Keep the recovery kit, passphrase and storage credentials outside the synchronized
folder. A rebuild can only recover data that reached storage. Check pending deliveries
before retiring a device. Follow the [recovery guide](docs/RECOVERY.md).

## Re-creation and migration

[Changing repositories](docs/MIGRATION.md) covers retirement, key changes and migration.
Keep the old repository and recovery material until all devices have switched.

## Security and licensing

Syncr encrypts file contents and names locally. A storage provider can still observe
traffic patterns, withhold objects or delete them. Devices and installed plugins are
trusted. Read the [security model](docs/SECURITY.md) and
[reporting instructions](CONTRIBUTING.md#reporting-a-vulnerability).

The client uses the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE).
The optional relay is distributed separately under [its own terms](docs/RELAY-OPERATOR.md#license).
The [relay protocol](docs/RELAY.md) is public.

[Syncany](docs/REFERENCES.md) inspired the architecture. Syncr has its own implementation and format.
