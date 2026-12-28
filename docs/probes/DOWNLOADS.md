# Fresh client downloads

Measured on 2026-12-25.
A fresh client received 201 files over WebDAV and FTP with 33 GETs instead of
88. Both providers transferred **55 MiB less** (62.5%) during poll and apply.

## Measurements

| Server | Simultaneous GET limit | Measured RTT before / after | GETs before / after | Seconds before / after |
| --- | ---: | ---: | ---: | ---: |
| Apache httpd 2.4 WebDAV | 4 | 20.36 / 20.38 ms | 88 / 33 | 16.133 / 10.217 |
| Apache FtpServer | 1 | 20.47 / 20.42 ms | 88 / 33 | 28.543 / 19.082 |

Each GET read one 1 MiB object. Each receive made four listings and no PUTs.
The author's warm poll remained at three listings and zero GETs. FTP keeps
one control connection, so its saving comes from avoiding repeated reads.
These are single observations on a shared machine. Local staging, H2 and
concurrent jobs also contribute to elapsed time.

The [transport benchmark](../../spikes/benchmark/src/test/java/io/fginc/syncr/benchmark/TransportBenchmarks.java)
publishes a 24 MiB file and 200 files of 16 KiB, edits one small file and
checks that the new client applies all 201 files. Timing starts after connect.
The selected cases ran directly through `whatDistanceCosts` with a fresh
temporary directory per case, `WEBDAV` or `FTP` and 20 ms, using
`-Xmx96m` on Temurin 25.0.5.1+2, macOS 27.2.1 arm64, 14 processors.
This measures the download change independently of local apply batching.

The WebDAV baseline used `ea53280`, followed by the working tree with the
download change before commit. FTP ran in reverse order, with the original
`Indexer`, `Workspace` and `Applier` from `ea53280` first on the classpath
for the baseline. The standard full matrix runs with a larger heap.

```sh
docker compose -f docker/compose.yaml up -d ssh apache-dav
SYNCR_BENCHMARK=1 ./gradlew --max-workers=2 :spikes:benchmark:test --tests '*TransportBenchmarks*'
```

## Availability and memory bounds

For each backend commit, the indexer fetches every distinct dependency from
the provider and checks its wire hash. A repeated key with different hashes
fails the check. The transfer width respects `parallelTransfers()` and the
existing 16 MiB transfer budget, with at least one slot for larger objects.
Workers finish before a failure returns. A missing or damaged dependency
leaves the commit pending. The filesystem and retained history keep their
existing local read paths.

Changeset decoding can reuse only this commit's checked wire bytes. Apply
can reuse checked bytes from the same workspace's poll. Both paths still
check the referenced hash and authenticate the object. Full verification,
checkpoint validation and the next commit's dependency checks query the
source directly. If a provider loses an object between polling and applying,
the client can still install its authenticated copy. A full verification
will report the provider failure.

A process-wide buffer holds up to 32 MiB of encrypted objects, split into
256 KiB chunks to limit allocation overhead with G1 on small heaps. Entries
use soft references and can disappear earlier under heap pressure. A miss or
an eviction goes through the usual fetch path. The next poll, the end of
apply (including failure) or closing the workspace drops its entries.
No temporary disk copy is required. This bound covers retained wire bytes.
In-flight transfers, the existing apply cache, decoded payloads and H2 also
use memory. The 96 MiB result covers this corpus with 1 MiB objects.

## Regression checks

```sh
./gradlew --max-workers=2 :syncr-engine:test --tests '*DownloadsTest' --tests '*TransfersTest' \
  --tests '*ApplyTest' --tests '*MultiClientTest' --tests '*EngineSecurityTest' \
  --tests '*SegmentReuseTest' --tests '*HybridPeerAndBackendTest'
```

All 48 tests passed. They cover overlap and draining, repeated and conflicting
references, cross-workspace isolation, eviction, corruption and recovery,
full verification with a warm buffer, and byte-exact installation.
