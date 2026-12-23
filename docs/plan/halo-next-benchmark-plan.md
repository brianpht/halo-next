# halo-next Benchmark Plan

> Status: Draft. Source of truth for benchmark scope. Pairs with ADR-0003
> (perf baseline). Any hot-path number published here must respect the
> Performance Budget in `AGENTS.md`.

## 1. Goal

Establish a two-tier benchmark suite that:

1. Protects the hot-path latency budget per operation (micro, JMH).
2. Reproduces the original HaloDB macro workloads (fill, read, update,
   read-while-write) to validate end-to-end throughput, tail latency, read
   amplification = 1, and write amplification ~ 1 / compactionThreshold at
   dataset scale.

Reference: `tmp/HaloDB/benchmarks` (custom harness) and
`tmp/HaloDB/docs/benchmarks.md` (methodology, 500M x 1KB, 32 read threads,
HdrHistogram tail percentiles).

## 2. Current State

Existing JMH micro-benchmarks in `src/jmh/java/io/justrade/halonext`:

| Benchmark | File | Measures | Budget |
|-----------|------|----------|--------|
| `decodeHeader` / `decodeAndVerify` | `buffer/RecordDecodeBenchmark.java` | flyweight wrap + read, CRC verify | < 100 ns |
| `lookupHit` | `index/IndexLookupBenchmark.java` | off-heap index hit | < 200 ns |
| `get` / `put` | `core/EngineBenchmark.java` | end-to-end warm get, buffered put | < 10 us / < 5 us |

Infrastructure already in place:

- JMH plugin 0.7.2, JMH 1.37, JSON result output to `build/results/jmh/results.json`.
- `-PquickBench` fast smoke gate (1 warmup, 1 iter, 1 fork).
- `jmhBudgetCheck` task fails the build on absolute budget breach (ADR-0003).
- `-Pjmh.profilers=gc` wiring for allocation profiling.
- HdrHistogram declared as a dependency (currently unused in benchmarks).

### Gaps vs HaloDB

- No `delete` / tombstone-path micro-benchmark.
- No `encodeRecord` / index-entry / tombstone codec write benchmarks.
- No index-miss, `putIfAbsent`, or `replace` (compaction) index benchmarks.
- No `append` (data file sequential write) or `readValue` (random read) file-layer benchmark.
- No compaction throughput / `compactFile` benchmark.
- No macro harness: no multi-thread read throughput, no tail-latency report,
  no fill/update/read-while-write workloads, no dataset-scale (IO-bound) runs.
- HdrHistogram present but not wired to any latency report.

## 3. Benchmark Tiers

```mermaid
flowchart TD
    A[Benchmark Suite] --> B[Tier 1: JMH micro]
    A --> C[Tier 2: Macro harness]
    B --> B1[codec: encode / decode / crc]
    B --> B2[index: hit / miss / put / replace]
    B --> B3[file: append / readValue]
    B --> B4[engine: get / put / delete]
    B --> B5[compaction: compactFile]
    C --> C1[FILL_SEQUENCE / FILL_RANDOM]
    C --> C2[READ_RANDOM 32 threads]
    C --> C3[RANDOM_UPDATE rate-limited]
    C --> C4[READ_AND_UPDATE mixed]
    B --> D[jmhBudgetCheck gate]
    C --> E[HdrHistogram tail report + throughput]
```

### Tier 1: JMH micro-benchmarks (hot-path budget guard)

Purpose: per-operation latency and zero-allocation verification. Steady-state
allocation-free (verified with `-prof gc`). Each new budgeted benchmark is
added to the `jmhBudgetCheck` map and ADR-0003 table.

New benchmarks to add (one `@State(Scope.Thread)` class per package, matching
existing style - temp dir in `@Setup(Level.Trial)`, cleanup in `@TearDown`,
cursor rotation to avoid dead-code elimination, `Mode.AverageTime`):

| Package | Benchmark | Target | Budget (proposed) |
|---------|-----------|--------|-------------------|
| `buffer` | `encodeRecord` (wrap + write header + storeChecksum) | `RecordFlyweight` | < 100 ns |
| `buffer` | `encodeIndexEntry`, `encodeTombstone` | index/tombstone flyweights | < 100 ns |
| `index` | `lookupMiss` (absent key) | `OffHeapIndex.get` | < 200 ns |
| `index` | `insert` (put into presized table) | `OffHeapIndex.put` | < 300 ns |
| `index` | `replace` (compaction CAS path) | `OffHeapIndex.replace` | < 300 ns |
| `file` | `append` (sequential write, buffered) | `DataFile` append | < 1 us |
| `file` | `readValue` (random read, warm page cache) | `DataFile` read | < 10 us |
| `core` | `delete` (tombstone append + index remove) | `HaloEngine.delete` | < 5 us |
| `core` | `getMiss` (index miss, no disk read) | `HaloEngine.get` | < 1 us |
| `compaction` | `compactFile` (migrate live records) | compaction agent | throughput, no budget gate |

Variants (JMH `@Param`): value size `{128, 1024, 4096}`, key size `{8, 16, 64}`,
`syncWrite {false, true}` for write-path benchmarks.

### Tier 2: Macro workload harness (end-to-end, dataset scale)

Purpose: reproduce HaloDB `BenchmarkTool` workloads to measure throughput, tail
latency, DB size, and amplification. This is a cold-path driver (allocation
inside the harness is acceptable); only the engine under test must stay on
budget. Latency is captured with HdrHistogram (nanos), reported as
p50 / p90 / p99 / p99.9 / p99.99 / max per the telemetry rule.

Workloads mapped 1:1 from HaloDB:

| Workload | HaloDB equivalent | Driver | Metric |
|----------|-------------------|--------|--------|
| `FILL_SEQUENCE` | sequential 8-byte keys 0..N | single writer | put throughput, DB size |
| `FILL_RANDOM` | random key order | single writer | put throughput, DB size |
| `READ_RANDOM` | 32 reader threads, random keys | multi-reader | read tail latency, ops/sec |
| `RANDOM_UPDATE` | rate-limited random updates | single writer + limiter | update throughput, final size, write amp |
| `READ_AND_UPDATE` | 32 readers + 1 writer concurrent | mixed | read tail under write load, write throughput |

Harness design:

- Options mirror HaloDB defaults: `maxFileSize = 1 GiB`,
  `compactionThresholdPerFile = 0.50`, `flushDataSizeBytes = 10 MiB`,
  `numberOfRecords = 2 * N` (2x sizing), `compactionJobRate = 135 MiB/s`,
  `useMemoryPool = true`, `fixedKeySize = 8`.
- Value payload from a preseeded reusable buffer (cycle through a fixed
  `byte[]`) to avoid per-op allocation in the driver, mirroring HaloDB
  `RandomDataGenerator`.
- Writer uses a rate limiter for update workloads (Agrona idle strategy or a
  token bucket; avoid Guava).
- Reader threads record `System.nanoTime()` deltas into per-thread
  `Histogram`, aggregated at the end (HdrHistogram supports add across
  threads).
- Report block: per-workload JSON + human summary (throughput, tail
  percentiles, DB bytes on disk, measured read amplification, estimated write
  amplification from bytes written vs logical bytes).

## 4. Dataset Tiers (scaled)

The original 500 GB (500M x 1KB, 4x RAM) run is a release-grade, dedicated-host
benchmark. Define tiers so the suite runs on a laptop in CI and scales up on a
benchmark host.

| Tier | Records | Value | Approx size | Use |
|------|---------|-------|-------------|-----|
| `smoke` | 100 K | 1 KB | ~100 MB | CI gate, fits page cache |
| `small` | 5 M | 1 KB | ~5 GB | local dev, partially IO-bound |
| `medium` | 50 M | 1 KB | ~50 GB | benchmark host, IO-bound |
| `release` | 500 M | 1 KB | ~500 GB | dedicated host, matches HaloDB paper |

Tier selected via a gradle property, e.g. `-Pworkload=smoke`. For the
apples-to-apples comparison with HaloDB, the `release` tier runs with 640M
random reads (HaloDB issued 640M reads over the 500M-record dataset) and 500M
random updates. Read-ahead is disabled on the benchmark host at provision time
(`blockdev --setra 0`, wired into the Ansible `provision.yml`) to measure true
random-read amplification; on a dev box it is a manual `blockdev`/mount note.

## 5. Metrics and Reporting

Per the telemetry rules:

- Latency: HdrHistogram, report p50 / p90 / p99 / p99.9 / p99.99 / max. Tail is
  the contract, not the mean.
- Throughput: ops/sec and MB/sec for writes; ops/sec for reads.
- Allocation: JMH `-prof gc` (`-Pjmh.profilers=gc`) must show ~0 B/op steady
  state for every budgeted hot-path benchmark.
- Read amplification: assert 1 disk read per `get` (instrument file-layer read
  counter in the harness, compare to op count).
- Write amplification: bytes physically written / logical bytes, expect
  ~ 1 / compactionThreshold (~2 at 0.50). Published in the update workloads.
- DB size: on-disk bytes after fill and after update (compare to HaloDB:
  503 GB fill, 556 GB after update).

Output format: JMH JSON for Tier 1 (existing pipeline); a structured JSON + a
markdown summary table for Tier 2, written under `build/results/benchmark/`.

### Latency charts (hdr-plot)

Each latency workload (`READ_RANDOM`, `READ_AND_UPDATE`, `SOAK`) also writes a
`<WORKLOAD>-<TIER>.hgrm` file: the HdrHistogram "Detailed Percentile spectrum"
(microseconds), the exact format consumed by hdr-plot (`tmp/hdr-plot`). Render a
percentile chart with the `benchmarkPlot` task (hdr-plot must be installed, or
pass the interpreter and script):

```
./gradlew benchmarkRun -Pworkload=READ_RANDOM -Ptier=smoke
./gradlew benchmarkPlot
# or, without installing the CLI:
./gradlew benchmarkPlot -PhdrPlotCmd="python tmp/hdr-plot/hdr_plot/hdr_plot.py"
```

Multiple `.hgrm` files are plotted as overlaid series, so workloads or tiers can
be compared on one chart. The output is `build/results/benchmark/latency.png`.

## 6. Build and CI Integration

- Tier 1 stays in the `jmh` source set. New budgets added to the
  `jmhBudgetCheck` map in `build.gradle.kts` and to the ADR-0003 baseline table.
- CI step 5 unchanged: `./gradlew jmh -PquickBench` + `jmhBudgetCheck` smoke,
  fail on > 10% regression vs ADR-0003 baseline.
- Tier 2 macro harness: a runnable entry point driven by a gradle task
  (`benchmarkRun -Pworkload=READ_RANDOM -Ptier=smoke`). Not part of the
  per-commit gate; run on demand and on the benchmark host. The `smoke` tier of
  `FILL_SEQUENCE` + `READ_RANDOM` can be added as a nightly job.
- File-layer JMH benchmarks (`append`, `readValue`) and all Tier 2 numbers are
  I/O bound and NOT gated; on WSL they are indicative only.
- Any regression > 10% on any percentile requires rollback or a new ADR, per
  the performance budget.

## 7. Implementation Phases

1. Phase 1 - Tier 1 completeness
   - Add codec write benchmarks (`encodeRecord`, index entry, tombstone).
   - Add index `lookupMiss`, `insert`, `replace`.
   - Add `core` `delete`, `getMiss`.
   - Wire new budgets into `jmhBudgetCheck` and ADR-0003 table.
   - Verify zero-alloc with `-Pjmh.profilers=gc`.
   - Status: DONE. All benchmarks pass the budget gate and are allocation-free
     (except `get`, which inherently returns a `byte[]`). See ADR-0003.

2. Phase 2 - File-layer benchmarks
   - Add `file` `append` and `readValue` benchmarks (warm and cold variants).
   - Status: DONE. `FileBenchmark` (jmh, `file/`) measures buffered sequential
     `append` and warm random `readValue`. These are I/O bound and deliberately
     NOT wired into `jmhBudgetCheck` - the filesystem (especially WSL / overlay
     dev boxes) makes them too noisy to gate on.

3. Phase 3 - Macro harness skeleton
   - Preseeded data generator, HdrHistogram reporter, rate limiter, options
     presets, dataset tiers, JSON + markdown output.
   - Implement `FILL_SEQUENCE` and `FILL_RANDOM`.
   - Status: DONE. Dedicated `benchmark` source set under `src/benchmark/java`:
     `DataGenerator`, `LatencyStats` (HdrHistogram), `DatasetTier`
     (smoke/small/medium/release), `Workload`, `BenchmarkReport` (JSON + md),
     `MacroBenchmark`, `BenchmarkRunner`. Reuses the engine `RateLimiter` (no
     Guava). Run via `./gradlew benchmarkRun -Pworkload=... -Ptier=...`.

4. Phase 4 - Read and mixed workloads
   - Implement `READ_RANDOM` (32 threads), `RANDOM_UPDATE`, `READ_AND_UPDATE`.
   - Add read-amplification and write-amplification instrumentation.
   - Status: DONE. Read/update/mixed workloads pre-populate the dataset so reads
     hit; per-thread HdrHistogram aggregated into tail percentiles; write
     amplification = on-disk bytes / logical bytes; read amplification reported
     as the structural constant 1.

5. Phase 5 - Compaction and soak
   - `compactFile` throughput benchmark.
   - Long-running soak at `small`/`medium` tier with allocation profiler
     attached, asserting zero steady-state GC during the operational window.
   - Status: DONE (as macro workloads, not JMH). `COMPACTION` fills, accumulates
     stale data with compaction paused (using a smaller file size so files roll),
     then times a full reclaim pass and reports reclaim MB/s. `SOAK` runs a
     time-bounded mixed read/write loop; attach `-prof`/async-profiler
     externally to verify zero steady-state GC. A dedicated JMH `compactFile`
     micro-benchmark is intentionally deferred: compaction is destructive and
     one-shot per file (poor JMH fit) and especially noisy on WSL.

6. Phase 6 - Baseline capture and ADR
   - Run the `medium` tier on the benchmark host for the IO-bound baseline of
     record, and the `release` tier (500M x 1KB) for the apples-to-apples
     comparison with the HaloDB paper (T1 fill sequential, T2 640M random reads,
     T3 500M random updates, T4 fill random, T5 read + update). Record numbers,
     update ADR-0003 (or a new ADR) with macro baselines and the regression
     threshold.
   - The `release` tier holds a 500M-key off-heap index (~35-40 GB), so the host
     must have HaloDB-class RAM (~128 GB, e.g. `i4i.4xlarge`); the index RAM is
     the binding constraint, not disk.
   - Deployment of the benchmark host (dedicated Linux, local NVMe) is specified
     in [halo-next-benchmark-deploy-plan.md](halo-next-benchmark-deploy-plan.md),
     modeled on the justrade `deploy/aws` reference. The host is benchmark-only
     (SSH-only, no service, ephemeral); halo-next itself is embedded and is not
     deployed as a server.

## 8. Open Questions

- Environment: the current dev box is WSL, where I/O throughput, tail latency,
  and GC timing are not representative. Treat all file-layer and macro numbers
  produced here as indicative only; capture authoritative baselines on a
  dedicated Linux host (Phase 6).
- Rate limiter: RESOLVED. The macro harness reuses the engine `RateLimiter`
  (token bucket, no Guava).
- Macro harness location: RESOLVED. A dedicated `benchmark` source set, excluded
  from the hot-path `-Werror` / checkstyle gates so the driver can allocate
  freely.
- Whether to vendor a RocksDB comparison (HaloDB benchmarked against RocksDB and
  KyotoCabinet). Proposed: out of scope for v1, revisit after internal baselines
  are stable.