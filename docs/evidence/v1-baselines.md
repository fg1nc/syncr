# V1 performance baselines

Run on a disposable local volume, with other workloads stopped and transfer
limits unset. The test uses a filesystem provider on the same host, no WAN,
no injected latency and no compression-friendly input. Record the CPU, RAM,
filesystem, available space, power settings and load with each run. Keep the
JSON with the commit ID, JVM, processor count and OS. Compare at least three
fresh runs on the same machine before attributing a change to the code.

```sh
SYNCR_BENCHMARK=1 SYNCR_V1_PROFILE=smoke ./gradlew :spikes:benchmark:test --tests '*V1Baselines' --rerun --no-build-cache
cat spikes/benchmark/build/v1-baseline.json
```

Choose `full` instead of `smoke` for the release baseline. Allow over 500 GB
free on the test temporary volume. The interrupted case checks available
space before generating data. Run individual cases with a method suffix
such as `*V1Baselines.oneByteEdit`. Each invocation replaces the report.

| Case | Smoke | Full | Check |
| --- | ---: | ---: | --- |
| directoryAndIdle | 1,000 files | 100,000 files | 512 bytes each, list the same 100 children 20 times before and after growth, then publish unchanged |
| oneByteEdit | 16 MiB | 1 GB | Flip the middle byte and publish with 1 MiB objects |
| interruptedTransfer | 32 MiB | 100 GB | Interrupt during object upload, reopen without the source and restore on a fresh client with byte comparison |

The interruption hook fires after roughly half the data objects. Concurrent
requests can finish before shutdown. Restart reuses the frozen ciphertext.
It can replay PUTs for already stored objects for verification. Compare
bytes_written before interruption and on resume to quantify this cost.
The counter records payload lengths for provider operations, including
duplicate PUTs. bytes_read counts provider GET bytes. Neither includes
local scanner reads or protocol overhead. Heap samples every 20 ms include
uncollected garbage and omit native memory. Timings exclude corpus generation.

The directory case also samples the daemon control socket every 25 ms during
a sync with an additional 32 MiB file. Check median, maximum and count at or
above one second. Investigate any normal status reply exceeding one second,
including contention or JVM pauses. The idle publish checks for zero writes.
Run the peer and storage probes separately to distinguish filesystem and
backend reads and check cache invalidation:

```sh
./gradlew :syncr-engine:test --tests '*PeerProgressTest' --tests '*IdleStorageTest' --tests '*ParentReadTest' --tests '*RetainedHistoryTest'
```

See [local state](../LOCAL-STATE.md) for directory scaling and peer checks.

The idlePeerReads case warms a peer with a 32 MiB file and records JFR
FileRead events at zero threshold during three apply passes. A 32-byte
positive control for the same path must appear in the trace. The expected
additional JVM reads are zero. Use a POSIX filesystem and JDK 25 with JFR.
