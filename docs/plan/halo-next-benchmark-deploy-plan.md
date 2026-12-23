# halo-next Benchmark Deployment Plan

> Status: Draft. Realizes Phase 6 of
> [halo-next-benchmark-plan.md](halo-next-benchmark-plan.md): capture
> authoritative benchmark baselines on a dedicated Linux host, off WSL.

## 1. Goal

Stand up a reproducible, dedicated benchmark host, run the halo-next Tier 1 (JMH
micro) and Tier 2 (macro workload) suites on it at full rigor, then pull back
publication-grade results (JMH JSON, macro JSON/markdown, HdrHistogram `.hgrm`,
hdr-plot charts) and record them in ADR-0003. These become the numbers of
record; the WSL numbers are superseded for gating.

The host exists only to run benchmarks: it is short-lived, SSH-only, exposes no
service port, runs no daemon, and is torn down after results are fetched. It is
not a deployment target for halo-next the library - halo-next is embedded and
has no server.

halo-next is embedded, single-process, single-writer / multi-reader, and
IO-bound (read amplification = 1, sequential append). The host MUST use local
NVMe instance storage for the DB directory; network storage distorts IO-bound
numbers.

## 2. Prerequisites (satisfied)

- SSH keypair imported to the cloud, available to the operator.
- Cloud API credentials configured locally for Terraform (`aws configure`).
- Operator toolchain: Terraform >= 1.5, Ansible, JDK 21.

No on-the-wire TLS is required: halo-next exposes no network listener during
benchmarking. Deploy credentials are host-access keys only, and they are ready.

## 3. Target host

Size the host to the apples-to-apples comparison with the original HaloDB
benchmark (`tmp/HaloDB/docs/benchmarks.md`): 500M x 1KB records (~500 GB),
which is the halo-next `release` tier.

- RAM is the binding constraint, not disk. The whole key set lives in the
  off-heap index: per entry `next(8) + hash(8) + keyLen(1) + meta(20) + key(8)`
  = 45 bytes, plus the bucket table sized to `2x` records. For 500M keys that is
  ~27-32 GB of entries + ~8 GB of buckets = ~35-40 GB off-heap, which must fit
  alongside the page cache. The original HaloDB box had 128 GB RAM; match it.
- Default shape: AWS `i4i.4xlarge` (16 vCPU, 128 GB RAM, a single 3.75 TB NVMe
  instance-store drive). One drive keeps the auto-detect mount simple (no RAID).
  No burstable (`t3`) or EBS-only shapes.
- CPU parity caveat: HaloDB used 24 cores / 48 threads. `i4i.4xlarge` has 16
  vCPU, so absolute read throughput will be lower; step up to `i4i.12xlarge`
  (48 vCPU) for full thread parity if the budget allows (multi-drive shapes need
  RAID0 across the instance-store drives first).
- Smaller tiers (`smoke` / `small` / `medium`) can downsize to `i4i.xlarge` to
  cut cost; those do not hold a 500M-key index.
- Single AZ, no placement group.
- Pin instance type and record the exact type, vCPU, RAM, and kernel with every
  result set.

```mermaid
flowchart LR
    op[Operator] -- SSH + scp --> host
    subgraph host[Benchmark host - local NVMe]
        jmh[JMH micro - jmhJar]
        macro[Macro harness - benchmarkRun]
        db[(DB dir on NVMe)]
        out[.hgrm + JMH JSON + macro JSON]
    end
    jmh --> db
    macro --> db
    jmh --> out
    macro --> out
    host -- scp results back --> op
    op --> plot[hdr-plot charts + ADR update]
```

## 4. Artifact: `halo-next-bench.tgz`

Build everything operator-side and ship one self-contained tarball; the host
needs no toolchain or internet.

Contents:

```
jre/                 Temurin 21 JRE (pinned URL for reproducibility)
jmh/benchmarks.jar   output of the `jmhJar` task (executable JMH uber-jar)
benchmark/lib/*      macro harness classpath (benchmark source set + deps)
hdr-plot/            vendored hdr-plot script for charts
bin/                 run scripts (run-jmh.sh, run-macro.sh, plot.sh)
```

Build (`deploy/bench/build-artifacts.sh`):

1. `./gradlew jmhJar` - executable benchmarks jar.
2. Stage the `benchmark` source set runtime classpath (add an `installDist`
   distribution for `BenchmarkRunner`, or copy `benchmarkRuntimeClasspath` jars).
3. Download and unpack the pinned Temurin 21 JRE.
4. Stage `bin/` run scripts and hdr-plot, then `tar czf halo-next-bench.tgz`.

## 5. Infrastructure - `deploy/bench/terraform/`

- `aws_vpc` + `aws_subnet` with public IP for SSH.
- `aws_instance`: storage-optimized shape, NVMe instance store, pinned AMI.
- Security group: SSH (22) from the operator CIDR only. No service ports.
- Outputs: `host_public_ip`, `host_private_ip`, `nvme_device`.

## 6. Provisioning - `deploy/bench/ansible/`

One play, one host group:

1. Format and mount the NVMe device at `/data` (xfs, `noatime`); the harness
   writes the DB directory there.
2. Determinism for low variance:
   - CPU governor = `performance`; disable turbo if variance matters.
   - Transparent Huge Pages = `never`.
   - `vm.swappiness = 1`.
   - Isolate benchmark cores (`isolcpus` or `taskset` / cgroup at run time).
3. Extract `halo-next-bench.tgz` to `/opt/halo-next-bench`.
4. Create the results directory `/data/results`.

No systemd services; benchmark runs are one-shot commands from the run playbooks.

## 7. Run workflow

- `run-jmh.yml`: full-rigor JMH (not `-PquickBench`) - multiple forks, warmup +
  measurement iterations, `-prof gc`. Enforces the ADR-0003 budgets as the
  authoritative gate. Writes `results/jmh/results.json`.
- `run-macro.yml`: runs the macro workloads in order against one shared dataset
  on NVMe, each pinned with `taskset`, dropping the page cache before the
  cold-read workloads (`echo 3 > /proc/sys/vm/drop_caches`) for honest cold-read
  numbers. Read-ahead is disabled at provision time (`blockdev --setra 0`) so a
  `get` reads exactly one block, matching HaloDB's random-read setup.
- Apples-to-apples mapping to the original HaloDB tests
  (`tmp/HaloDB/docs/benchmarks.md`), at the `release` tier (500M x 1KB), 32 read
  threads, 640M random reads, 500M random updates, compaction threshold 0.50:

  | HaloDB test | halo-next workload | In shared-dataset run |
  |-------------|--------------------|-----------------------|
  | T1 Fill Sequential | `FILL_SEQUENCE` (prime) | yes |
  | T2 Random Read (640M) | `READ_RANDOM` (`bench_reads=640M`) | yes, cold |
  | T3 Random Update (500M) | `RANDOM_UPDATE` | yes |
  | T5 Read + Update (640M) | `READ_AND_UPDATE` | yes, cold |
  | T4 Fill Random | `FILL_RANDOM` | separate fresh `db_dir` pass |

  T4 measures fill-into-empty in random key order, so it must run on an empty
  directory in its own pass (point `db_dir` at a fresh path); it is intentionally
  excluded from the shared-dataset list.
  - Latency workloads (`READ_RANDOM`, `READ_AND_UPDATE`, `SOAK`) emit `.hgrm`.
  - `SOAK` runs under an allocation profiler to assert zero steady-state GC.
- GC strategy: ZGC / Shenandoah for operational windows; Epsilon + sized heap
  for zero-GC measurement windows.

Each run records instance type, vCPU, RAM, kernel, JDK build, mount options,
read-ahead state, and `drop_caches` state alongside the numbers.

## 8. Collect and record

- `ansible fetch` / `scp` pulls `/data/results` to the operator: JMH
  `results.json`, macro `*.json` / `*.md`, `*.hgrm`.
- Render charts with the `benchmarkPlot` task (overlay tiers / workloads).
- Update ADR-0003 (or a new ADR-0007 "Macro and host baselines") with the
  authoritative Tier 1 numbers, the first real Tier 2 macro baselines, and the
  > 10 percent regression threshold. These supersede the WSL "indicative" table.

## 9. Teardown

- Fetch results first (instance store is ephemeral), then `terraform destroy`.
- The host is short-lived: spin up, run, collect, tear down. Record the run in
  the ADR so it is reproducible without keeping the host alive.

## 10. CI integration

- Not part of the per-commit gate. Triggered on demand or nightly against a
  freshly provisioned host.
- The operator-side `./gradlew jmhBudgetCheck -PquickBench` smoke gate stays in
  CI; the full-rigor host run is the authoritative baseline capture, out-of-band.

## 11. Implementation steps

1. 6a - `deploy/bench/build-artifacts.sh` + `jmhJar` wiring + a `BenchmarkRunner`
   distribution; produce `halo-next-bench.tgz`.
2. 6b - `deploy/bench/terraform/` single-instance, NVMe, SSH-only.
3. 6c - `deploy/bench/ansible/` provisioning (NVMe mount, THP / governor /
   sysctl, extract tarball).
4. 6d - `run-jmh.yml` + `run-macro.yml` with core pinning and cache-drop.
5. 6e - result fetch + hdr-plot charts + ADR baseline update.

Status: 6a-6d implemented and validated locally - `jmhJar` + `benchmarkLib`
Gradle tasks, `build-artifacts.sh` (tarball), `bin/run-jmh.sh`, `bin/run-macro.sh`,
`bin/plot.sh`, Terraform (ap-southeast-1, `terraform validate` passes), Ansible
(all playbooks pass `--syntax-check`). The extracted tarball was smoke-run on JDK
21 (JMH `decodeHeader`, macro `FILL_SEQUENCE` + `READ_RANDOM` with misses=0, and a
rendered `latency.png`). 6e (AWS provision + authoritative capture + ADR update)
runs against a real host when the benchmark window opens.

## 12. Open questions

- Cloud vs bare metal: a fixed bare-metal box gives the most stable tails; the
  Terraform path is for convenience and repeatability. Decide per budget.
- `release` tier (500M x 1KB): RESOLVED. The binding constraint is RAM for the
  ~35-40 GB off-heap index, not disk; the default host is `i4i.4xlarge`
  (128 GB RAM, single 3.75 TB NVMe), matching the HaloDB 128 GB box. Step up to
  `i4i.12xlarge` for 48-thread CPU parity, or cap at `medium` on `i4i.xlarge`
  for a cheaper IO-bound baseline.
- Whether to vendor async-profiler into the tarball for on-host SOAK flame
  graphs, or keep profiling operator-side.
