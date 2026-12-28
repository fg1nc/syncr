# Using Syncr in a Java project

The parts of Syncr are libraries on Maven Central, from version 0.4.0. They need Java 25.

```kotlin
dependencies {
    implementation("io.fginc.syncr:syncr-engine:0.4.0")
    runtimeOnly("io.fginc.syncr:syncr-storage-sftp:0.4.0")
}
```

**Before 1.0 any version may change these interfaces.** They were written for the application.
Pin an exact version, use the same one for every module, and read the release notes before
moving to the next.

| Module | Use it to |
| --- | --- |
| `syncr-engine` | Create, connect, sync, verify and restore an encrypted folder. Brings the modules it needs. |
| `syncr-storage-local`, `-sftp`, `-webdav`, `-ftp`, `-dropbox` | Reach a storage. Add one for each kind your program supports. |
| `syncr-storage-online` | Reach Amazon S3 and Google Drive. Experimental. |
| `syncr-storage-spi` | Write a [storage provider](STORAGE-PLUGINS.md#plugin-author-guide). |
| `syncr-testkit` | Check a storage provider against the conformance tests. |
| `syncr-format`, `syncr-crypto`, `syncr-model` | Read the [repository format](FORMAT.md) without the engine. |

The command line and the web interface are programs, not libraries. To drive an installed Syncr
from another language, run its commands.

## A complete program

[TwoDevices.java](../examples/library/src/main/java/example/TwoDevices.java) creates an encrypted
repository in a directory, syncs a second folder with it and restores a third one. Run it from a
checkout with `./gradlew -p examples/library run`.

The calls that matter:

```java
Providers providers = Providers.discover();
try (Workspace folder = Workspace.open(path, passphrase, providers)) {
    ManualSync sync = ManualSync.run(folder, settings);
    if (!sync.result().complete()) log.warn(sync.result().detail());
}
```

- `Workspace` holds the folder open. A second one on the same folder is refused, from any
  process, so stop the Syncr daemon for that folder first.
- `Workspace` wipes the passphrase array it receives. Give each call its own.
- `settings` is a directory for the program's own settings. Do not put it inside the folder, nor
  use the one of an installed Syncr.
- `ManualSync.run` makes one pass. Call it again to follow changes.

## A storage provider of your own

In your own program, add its JAR to the classpath: `Providers.discover()` finds it. An installed
Syncr does not load extra JARs. To offer the provider there,
[build Syncr with it](STORAGE-PLUGINS.md#plugin-author-guide).
