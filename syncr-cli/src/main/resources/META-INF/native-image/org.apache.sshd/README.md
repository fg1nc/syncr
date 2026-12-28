# Vendored SSHD reachability metadata

`reachability-metadata.json` for `sshd-core` and `sshd-sftp`, copied verbatim from
GraalVM's reachability metadata repository at commit
[`baf24b9`](https://github.com/oracle/graalvm-reachability-metadata/tree/baf24b9559864c1d0f34b19943d7861967d8b8b9/metadata/org.apache.sshd),
`metadata/org.apache.sshd/<artifact>/2.18.0/`. That repository is CC0-1.0, so these files
carry no obligation; the provenance is recorded because a generated file nobody can trace
is a file nobody dares change.

## Why a copy and not the repository

The plugin already consults that repository and would find these entries by itself — except
that they were published on 2026-09-15 and the newest *released* repository version, 1.0.15,
is from 2026-09-14. Only `SNAPSHOT` carries them. A moving metadata repository has no place
in a build that locks every dependency and promises byte-identical archives, so the two files
are taken at a commit instead. Overriding with `moduleToConfigVersion` does not help either:
it selects which *published* version to apply, and none of them contain SSHD yet.

## What they are for

`AbstractFactoryManager`'s constructor wraps SSHD's session, channel and port-forwarding
listeners in a dynamic proxy, so **every** `SshClient` needs those interfaces registered —
there is no SFTP path that avoids one. Without this the native image throws
`MissingReflectionRegistrationError` before it opens a socket.

They are not sufficient on their own. SSHD reaches the JCE by name at nearly every step, and
what that touches depends on what the client actually negotiates, which no library-level
metadata can know. `../io.fginc.syncr/syncr/reachability-metadata.json` holds the rest,
traced from syncr's own SFTP path.

## Regenerating the traced half

Needs `docker compose -f docker/compose.yaml up -d` (SSH on 127.0.0.1:2222) and a JDK 25:

```sh
./gradlew :syncr-cli:installDist
mkdir -p /tmp/agentrun/notes && cd /tmp/agentrun
: > kh && echo hello > notes/a.txt
printf 'traced-disposable\n' > pass && chmod 600 pass
printf 'password=syncr-test\n' > creds && chmod 600 creds
CP="$OLDPWD/syncr-cli/build/install/syncr/lib/*"
SYNCR_CONFIG=/tmp/agentrun/config java -agentlib:native-image-agent=config-output-dir=/tmp/agentmeta \
  -cp "$CP" io.fginc.syncr.cli.SyncrCli init /tmp/agentrun/notes \
  --backend sftp --location sftp://syncr@localhost:2222/config/traced \
  --known-hosts kh --trust-host-key --passphrase-file pass --credentials-file creds
for c in sync verify; do
  SYNCR_CONFIG=/tmp/agentrun/config java -agentlib:native-image-agent=config-merge-dir=/tmp/agentmeta \
    -cp "$CP" io.fginc.syncr.cli.SyncrCli $c --folder /tmp/agentrun/notes \
    --passphrase-file pass --credentials-file creds
done
```

Then copy `/tmp/agentmeta/reachability-metadata.json` over the traced file, keeping its
leading `comment`. The trace covers password authentication and whatever host key that
server offers; a path it never walked is a registration it never recorded.

## When to delete this directory

When a released metadata repository version contains `org.apache.sshd` — check
[the releases](https://github.com/oracle/graalvm-reachability-metadata/releases) against
[`metadata/org.apache.sshd`](https://github.com/oracle/graalvm-reachability-metadata/tree/master/metadata/org.apache.sshd).
Then delete these two files and, if the pinned SSHD version is still ahead of the metadata's,
say so with `moduleToConfigVersion` in `syncr-cli/build.gradle.kts`. The SFTP leg of
`tools/native_smoke.py` is what tells you whether the removal was premature.
