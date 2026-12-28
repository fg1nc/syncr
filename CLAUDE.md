# syncr

Process, branching and PR rules are in `CONTRIBUTING.md`; the plan is `ROADMAP.md`,
normative documents are under `docs/`. This file holds the local traps.

## Running the CLI by hand

The Gradle `installDist` launcher (`syncr-cli/build/install/syncr/bin/syncr`) has two traps:

- **It runs whatever `java` the environment gives it.** syncr compiles for 25; on a machine
  whose default is older, the failure reads "main method not found ... class file version
  69.0", which looks like a broken build and is not. Point at the toolchain JDK, e.g.
  `JAVA_HOME=~/.gradle/jdks/eclipse_adoptium-25-aarch64-os_x.2/jdk-25+36/Contents/Home`.
  Release launchers (from `install.sh` or `installLocal`) carry their own runtime.
- **`SYNCR_CONFIG` alone does not isolate it.** The engine reads `-Dsyncr.config`, then
  `XDG_CONFIG_HOME`; only the release launcher turns `SYNCR_CONFIG` into the property. An
  `installDist` launcher with only `SYNCR_CONFIG` set silently uses `~/.config/syncr`:
  registers test folders as real roots, adds peers, and overwrites `listen.host`/`listen.port`
  in `peers.properties` for good. Export `XDG_CONFIG_HOME=<dir>` **and**
  `SYNCR_CONFIG=<dir>/syncr` before the first CLI call, then check once with
  `syncr peer identity` (it prints `identity <file>`, naming the config it chose).

The cheaper route for a whole flow: release launchers with their own runtime, nothing in
`~/.local`; two devices are two `XDG_CONFIG_HOME` directories.

```sh
./gradlew installLocal -Psyncr.bin=/tmp/gs/bin -Psyncr.home=/tmp/gs/home \
  -Psyncr.relay.bin=/tmp/gs/bin -Psyncr.relay.home=/tmp/gs/relay
```

Clean up with `syncr daemon stop`, `syncr peer remove --folder <path>`,
`syncr daemon remove <path>`, using the *resolved* path (`/private/tmp/...` on macOS, not
`/tmp/...`): `daemon remove` matches what was recorded.

## Smoke tools

- **`python3 -m unittest discover -s tools`** reads `java` from `PATH`, not `JAVA_HOME`. Put a
  25 first, e.g. `PATH=~/.sdkman/candidates/java/25.0.4-tem/bin:$PATH`, before judging a red
  tools suite.
- **`tools/hybrid_smoke.py`** runs against the sshd of `docker/compose.yaml`. The repository
  goes under `/small`, a 512 MiB tmpfs, so the full-server scenario hits a real ENOSPC; a
  container started before that mount existed falls back to `/config` and the scenario
  records itself as skipped. Recreate it first: `docker compose -f docker/compose.yaml up -d ssh`.
  Create the server directory as the `syncr` account (`docker exec -u syncr ...`): a
  root-owned one makes the provider answer `FORBIDDEN ... permission denied`, which is a
  setup mistake, not a syncr bug. The outage scenario drops a local TCP forwarder, not the
  container.
- Actors print in two encodings: `peer init` gives hex, `repo rebuild` and `repo members`
  give base32. Compare against `repo members` output.

## Native image (`syncrn`)

A green `./gradlew build` proves nothing about the native image. For anything touching
SSHD, BouncyCastle, the JCE or `buildArgs`, build it and run it:

```sh
JAVA_HOME=~/.sdkman/candidates/java/25.1.3-graalce GRAALVM_HOME=~/.sdkman/candidates/java/25.1.3-graalce \
  ./gradlew :syncr-cli:nativeCompile
```

About 35 s; each round surfaces one more missing registration. Then drive the binary against
the compose SSH server (`127.0.0.1:2222`, user `syncr`, password `syncr-test`), not only
`tools/native_smoke.py --backend filesystem`: the class of failure changes between rounds
(reflection error, then a `SecurityException` about a provider "not registered at build
time", then nothing). Generate metadata with the tracing agent over the real command rather
than by hand; the regeneration command and provenance are in
`syncr-cli/src/main/resources/META-INF/native-image/org.apache.sshd/README.md`.

A missing registration surfaces as an `Error`, not an exception, so it walks past
`catch (RuntimeException)`. In the web UI it shows as a dead socket and the browser's own
"Load failed": when a daemon failure arrives as a browser phrase rather than a syncr
message, suspect an `Error`.
