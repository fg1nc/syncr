# Choosing a plugin boundary for Syncr

**Proposal on hold until users ask for a public SDK.** The [offers](OPEN-CORE.md)
start with hosted services, which need no plugin, so no planned release depends
on this work. SmartSync and MultiCloud need deeper engine access than the grants
described below. Keep the existing storage SPI. Test separate
local processes for optional features such as a history viewer. The experiment
has no installation path in Syncr. [ADR-010](DECISIONS.md) and the
[security model](SECURITY.md) still govern released builds.

## Two different jobs

A [storage provider](STORAGE-PLUGINS.md) moves opaque objects. The engine
owns paths, encryption, history and conflict resolution. On Java 25,
[Providers.discover()](../syncr-storage-spi/src/main/java/io/fginc/syncr/storage/spi/Providers.java)
uses ServiceLoader and checks for duplicate IDs and SPI major version 1.
Keep the existing providers, including Dropbox, S3 and Google Drive, available
without an optional feature or a license server.

A history viewer needs selected metadata from the engine. Granting it a
storage backend would give it the wrong interface. Instead, the daemon could
start a locally installed helper, send selected information through its
standard input and receive replies through its standard output. The daemon
retains control of writes. A trusted local UI still confirms any restore.

| Choice | Consequence |
| --- | --- |
| Load an additional JAR | Fits the JVM SPI. A GraalVM native image cannot generally discover and execute arbitrary new Java classes delivered after compilation. In-process code shares the host's memory and failure domain. |
| Compile each feature into each image | Simple startup. Every change requires rebuilding and signing the host and ties optional code to Community distribution. |
| Launch a separate executable over pipes | Allows independent packaging and version negotiation without a listening port. Adds startup cost, platform packaging, process cleanup and a protocol to maintain. Measure these before adopting it. |

## Disposable experiment

Run from the checkout with Python 3.

```sh
python3 tools/plugin_probe.py
python3 -m unittest discover -s tools -p 'test_plugin_probe.py'
```

The Python host and fixed child exchange four UTF-8 JSON objects, one per
line. The host writes lines 1 and 3. The child writes lines 2 and 4.

```jsonl
{"type":"hello","version":1,"capabilities":["probe.echo"]}
{"type":"ready","version":1,"capabilities":["probe.echo"]}
{"type":"echo","id":1,"text":"café"}
{"type":"result","id":1,"text":"café"}
```

A frame has a maximum of 4096 bytes including the final LF. Version 1 here
only identifies this experiment. It is independent of the storage SPI,
repository format and peer protocol. Require the exact message schemas,
grant list, sequence, request ID and echoed text. Reject unknown capabilities,
oversized or malformed frames, trailing output, premature EOF and nonzero
exit. Require EOF after the result and a successful child exit. Use one
five-second deadline after spawn for both exchanges and child exit.

This is a control channel for synthetic data. Never send repository objects
through this experiment. The Python round trip alone cannot establish
that either shipped runtime can host extensions.

## Conditions for a production host

1. **Installation.** Require deliberate local installation and activation.
   Check the package signature against the expected publisher and bind the
   manifest to the executable digest, platform, plugin ID, version, supported
   protocol versions and requested permissions. Launch the verified path
   directly with an allowlisted environment and private working directory.
   Repository contents never select executable code.
2. **Consent.** Start with zero grants. The user selects a folder and approves
   capabilities for that plugin. Offer only the intersection of manifest,
   user grants and host policy. Reject escalation and recheck each request.
   A first read-only trial could return a count of historical versions for
   one opaque folder handle. Access to filenames, file bytes, provider
   credentials, daemon control and restore operations stays outside that grant.
3. **Trust.** The grants cover only what Syncr sends over the protocol.
   A process running under the same OS identity can independently access
   local resources. Continue to require trusted software. Separate processes
   improve crash containment but provide no sandbox guarantee.
4. **Failure and updates.** Reject incompatible majors before sharing data.
   Bound queues, enforce deadlines and reap failed children. Record only
   safe error codes. Stop the helper on revocation and invalidate handles.
   Recheck signatures on update, request approval for added grants and
   allow rollback to a compatible verified package.
5. **Recovery.** Keep plugin state outside the repository and separate from
   core configuration. Missing, disabled, expired or incompatible extensions
   leave Community sync, verification and basic restore usable offline.
   Keep the interface and test fixtures available to independent authors.

## Evidence needed before an SDK decision

- Repeat the exchange with Java 25 and GraalVM native hosts on the supported
  Linux, macOS and Windows targets. Record the OS, architecture, toolchain,
  artifact revision, cold startup time and peak memory. Include paths with
  spaces and Unicode and verify the host runs without a system JDK.
- Replay invalid frames, version mismatch, unexpected grants, hangs and
  crashes. Check bounded termination, no abandoned processes, no private
  payloads in logs and successful subsequent sync.
- Verify rejection of altered packages, wrong publishers and cross-folder
  requests. Revoke a grant while the helper is active. Verify a disabled
  helper receives no further events.
- Use two disposable clients, one with the helper and one without. Sync both
  ways, disable the helper, restore a previous version using only Community,
  compare bytes and run full verification. Repeat after rolling back a plugin.
- Link the results and trade-offs in [the decision register](DECISIONS.md)
  before committing to a stable SDK. Update the trust model and normative
  contract together if the decision changes either.
