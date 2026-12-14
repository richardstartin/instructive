# Hardware memory samples in Instructive

This experimental Linux recorder adds an independent stream to a CPU recording.
It answers which compiled instruction or native mapping accessed memory, what the
hardware reported about the access and where the data was mapped. The target is one JVM.

## First recording

Build with `./gradlew :cli:dist`. Use the script in `cli/build/instructive/bin`.
Run as the target user in its mount namespace with a writable output directory.

```bash
instructive mem events "$pid"
instructive record "$pid" --mem -t load -d 10s -o app.rec --detach
instructive hotspots app.rec
instructive mem app.rec -t load -s code,mem,tlb --top 15
instructive profile app.rec 1 --mem
```

The optional probe attaches, tries to open and map the default load and store
events disabled in the target, and detaches if it loaded the agent. A CPU with
only load support can still work with `record --mem -t load`. A successful probe
cannot guarantee scheduling, sufficient buffers for all threads or usable samples.
Probe once per deployment if needed. You can record directly to avoid an extra attach.

The rank is from `hotspots`. A compilation with memory samples alone can be
selected by name, optionally with `--compile-id N`. With a name the most sampled
matching compilation wins. Use `--range 0x20-0x60` for inclusive byte offsets.
The memory view shows exact IPs on decoded instruction starts and flags a
load/store disagreement. The grouped report retains inexact and unresolved IPs.

## What has to be installed?

| Goal | Requirements and limits |
| --- | --- |
| Existing CPU profile | Python 3 for attach, the agent distribution, HotSpot with attach and dynamic agent loading allowed. Linux builds cover x86-64 and AArch64, glibc and musl. Upstream tests JDK 17, 21 and 25. CPU sampling uses timers. |
| JIT assembly and machine rules | JVMTI compilation events provide code addresses and names. The [VMStructs reader](../agent/src/main/cpp/vm_structs.cpp) uses dynamic exports from the running libjvm. Instructive brings its own disassemblers. No JVM debuginfo package, hsdis, frame pointers, class path, source files, JIT log or perf map required. Missing VM metadata can prevent a safe compilation join. |
| Hardware memory samples | Little-endian Linux, a supported PMU, kernel driver, visible sysfs and procfs, and permission in the target to call perf_event_open and map its rings. Container policy, perf limits and file descriptor limits apply. The perf executable is unnecessary. Translated execution and macOS memory capture are unsupported. |
| Offline analysis | Java 17+ with the CLI jars. The analysis machine can have a different ISA and needs no PMU or live target. |

See the [upstream requirements](../README.md#status-and-limitations), the
[JVMTI compilation event](https://docs.oracle.com/en/java/javase/21/docs/specs/jvmti.html#CompiledMethodLoad),
[javac debug options](https://docs.oracle.com/en/java/javase/21/docs/specs/man/javac.html)
and the [Linux perf ABI](https://man7.org/linux/man-pages/man2/perf_event_open.2.html).

## Event selection

The target discovers its own sysfs PMU type, aliases and bit layouts. Unsupported
requests fail explicitly. All events are user-space only. The default is
`-t load,store --period 1000003`. A larger period generally gives fewer samples.
The unit and the sampled population depend on the PMU.

| Backend | Interpretation | Validation |
| --- | --- | --- |
| AMD IBS Op on x86-64 | The recorder counts non-memory operations in `other` and filters them before writing. Load weights cover DC miss latency. A hardware threshold requires IBS ldlat support and load-only capture (128–2048). | Live Ryzen 9 7950X, Linux 7.1.13. No hardware threshold on this host. |
| Intel PEBS on x86-64 | Uses cpu/mem-loads/ with default ldlat 30 and mem-loads-aux where advertised, plus mem-stores when requested. Use latency includes pipeline effects. Hybrid cpu_core/cpu_atom selection is pending. | Compiled, awaiting hardware validation. |
| Arm SPE on AArch64 | Uses arm_spe_0 with timestamps and load/store filters. AUX decoding retains total latency and architectural cache/TLB events. Implementation-specific source codes stay raw. CPU id can be unknown. No ldlat translation. | AArch64 musl build, synthetic packet test and cross-ISA analysis under QEMU. Live SPE validation pending. |

## Investigating the data

```bash
instructive mem app.rec -s code,site --where mem=RAM --by samples
instructive mem app.rec -s dso,region,snoop --by weight --format json
instructive mem app.rec -D > samples.tsv
```

* `-s` groups by code, site, op, mem, tlb, snoop, locked, blocked, region, dso,
  cpu, tid, precision or addr. Use `--where key=value` for equality
  filters. `-D` includes raw event fields.
* Reports split operations. The default ranks by summed positive weights and
  falls back to sample counts when an operation has no positive weights. Mean
  uses positive weights only. `--by mean` shows sample share. `--by perf-weight`
  gives missing weights a value of one. Percentages use the filtered operation
  as denominator. A load threshold changes that population.
* Check loss, dropped records, throttling, failed opens, enabled/running time,
  exact IPs and weight coverage first. Missing latency is unknown. A large
  weight share is neither a CPU-time percentage nor potential speedup.
* `filtered` includes `other` and operations excluded by `-t` at record time.
  On Arm, `auxCollisions` counts AUX buffers reporting collisions and
  `auxTruncated` counts truncations. The SPE RAM column shows `n/a` (JSON
  `null`) because an LLC miss alone cannot identify DRAM. The filter
  `--where mem=RAM` therefore excludes SPE samples.
* `failedOpens` counts failed attempts. `peakUncovered` is the largest number
  of eligible threads seen without an event group in any one scan. A larger
  period can reduce drops. It cannot cover threads without events.
* Default redaction removes raw data addresses. It retains offsets in files,
  code addresses, machine code, mapping labels and method names. Treat recordings
  as sensitive. `--addresses raw` also retains data addresses and map bases.

### Does the load matter?

Start with timer samples for the **same compilation**. `profile --mem` also
shows Instructive's inferred IPC for its CPU-hot region, with the offset and
number of timer samples. This context always covers the full recording, even
when filtering memory operations. Check whether the sampled load belongs to
that region. Use `gantt` and the PointerChasing annotation to look for a
dependent use before the next iteration can start. Independent misses can
overlap. A hot dependent load with many expensive misses is a stronger lead
than a single slow load in cold code.

The timer counts interrupted PCs. IPC would require retired instructions and
cycles over the same execution interval. A thread-wide ratio cannot be assigned
to a particular instruction, and dividing memory weights into timer counts has
no IPC interpretation. The current model uses instruction costs and dependency
chains. It does not fit the measured memory latencies. A future opt-in experiment
could group instructions and cycles per thread and compare deltas over time
windows, rejecting multiplexed or incomplete intervals. That would supply
phase context only. There are no extra IPC events in the recorder.

## Recording budget and checks

The CPU signal handler stays unchanged. A recorder thread drains per-thread
rings every 20 ms into a reused direct buffer of 4096 records. The starting
thread rotates so a full buffer does not always exclude the same workers.
Thread changes trigger a refresh, with a periodic scan every 250 ms. Very
short-lived threads can be missed. Each event uses one metadata page and
eight data pages, plus 16 AUX pages for SPE. Limits are 512 threads, 32 MiB
of ring mappings and 128 MiB of sample payload. CPU windows, code and metadata
are additional.

When adding events, the agent budgets up to a quarter of the descriptors
spare without the profiler, leaving at least 32 free. This includes PEBS
auxiliary leaders. The JVM's limits stay unchanged. Concurrent opens and
later application demand can still exhaust the limit. The first group must
fit. Further threads can go uncovered until a slot opens.

An executable mapping notification or an unmapped native PC triggers a
map refresh after the batch, at most every 250 ms. Earlier samples and new
data-only mappings can lack labels. `unmappedCode` counts unresolved
native PCs. `mapsTruncated=1` indicates the 16,384 mapping limit was reached.
`mapsFailed=1` means a map read failed. Labels from the last successful
snapshot may be stale.

A failed drain or payload cutoff sets `incomplete=true` and the CLI reports
a partial recording. `budgetExhausted=true` means there was less than a full
batch left in the budget. If memory metadata is missing at close, the writer
marks the stream partial and saves CPU windows and shared code when possible.

No stack walking, heap inspection or bytecode extraction runs on the sample path.

Run `bash docs/mem-probe/live.sh` after building on a supported host. It prints
a temporary directory with the recording. The mixed workload used
`javac -g:none`, native `-g0` and no JVM flags on Linux x86-64 with JDK 17, 21
and 25. A 4-second JDK 21 run on AMD retained 9,333 loads and 15 stores,
filtered 11,328 other operations and reported zero loss or drops.
The loop had 231 of 399 CPU timer samples and inferred IPC 1.14.
The Java pointer load at +0x32 had 896 RAM samples. Counts vary by run. These are functional
checks. Validate throughput, tail latency, memory and loss on a representative
service before production deployment.

See the [recording format](../recording/FORMAT.md#memory-stream-12).
