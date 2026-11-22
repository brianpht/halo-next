# halo-next Benchmark Deployment Plan

> Status: Draft. Realizes Phase 6 of
> [halo-next-benchmark-plan.md](halo-next-benchmark-plan.md): capture
> authoritative benchmark baselines on a dedicated Linux host, off WSL. Modeled
> on the justrade `deploy/aws` reference (Terraform + Ansible + runtime tarball).

## 1. Goal

Stand up a reproducible, dedicated benchmark host and run the halo-next Tier 1
(JMH micro) and Tier 2 (macro workload) suites on it, then pull back
publication-grade results (JMH JSON, macro JSON/markdown, HdrHistogram `.hgrm`,
hdr-plot charts) and record them in ADR-0003. WSL numbers are indicative only;
this plan produces the numbers of record.

## 2. Why halo-next differs from the justrade reference

justrade is a distributed Aeron-cluster exchange (3 Raft nodes + read replica +
gateway + load/verify runners, UDP/TCP mesh). halo-next is an **embedded,
single-process, single-writer / multi-reader KV library**. So the deployment
collapses from a cluster to a single box, and the dominant resource shifts from
network to **storage**.

| Concern | justrade reference | halo-next benchmark host |
|---------|--------------------|--------------------------|
| Topology | 3 cluster nodes + read + gateway + runners | 1 benchmark host (+ operator) |
| Bottleneck | network / consensus latency | local disk IO + CPU cache |
| Placement group | yes (inter-node latency) | not needed (single node) |
| Open ports | UDP/TCP Aeron mesh, 8080 gateway | SSH only (no network service) |
| Storage | EBS for `/data` | local NVMe instance store (critical) |
| On-wire TLS | none (plaintext in private VPC) | N/A (no network service at all) |
| Artifact | JRE + installDist tarball | JRE + jmhJar + macro dist + hdr-plot |

Key consequence: halo-next is IO-bound (read amplification = 1, sequential
append). EBS network storage would dominate and distort the numbers. The host
MUST use **local NVMe instance storage** (ephemeral) for the DB directory.

## 3. Certificates and credentials (prerequisite - SATISFIED)

Per the operator, all certificates and keys required to deploy are already
provisioned and ready. For this single-host, no-network-service benchmark that
means:

- SSH keypair imported to the cloud and available to the operator (host access).
- Cloud API credentials configured locally (`aws configure` or equivalent) for
  Terraform.

There is no on-the-wire TLS to configure: halo-next exposes no network listener
during benchmarking (the harness runs in-process against local files). "Deploy
certificates" here are host-access credentials only, and they are ready.

## 4. Target topology

```mermaid
flowchart LR
    op[Operator laptop / CI runner] -- SSH + scp --> host[Benchmark host]
    subgraph host[Dedicated Linux host - local NVMe]
        jmh[JMH micro suite - jmhJar]
        macro[Macro harness - benchmarkRun]
        db[(DB dir on NVMe)]
        hgrm[.hgrm + JMH JSON]
    end
    jmh --> db
    macro --> db
    jmh --> hgrm
    macro --> hgrm
    host -- scp results back --> op
    op --> plot[hdr-plot charts + ADR-0003 update]
```

Instance selection (reference, adjust per cloud):

- Storage-optimized with NVMe instance store, e.g. AWS `i4i.xlarge` /
  `i3en.xlarge` / `c6id.xlarge` (local NVMe). Avoid burstable (`t3`) and
  EBS-only shapes.
- Pin a known CPU generation for repeatability; record the exact instance type
  and kernel in every result set.
- Single AZ, no placement group required.

## 5. Artifact: `halo-next-bench.tgz`

Mirror justrade `deploy/aws/build-artifacts.sh`: build everything on the
operator side, ship one self-contained tarball so the host needs no toolchain
or internet.

Contents:

```
jre/                 Temurin 21 JRE (pinned URL for reproducibility)
jmh/benchmarks.jar   output of the `jmhJar` task (executable JMH uber-jar)
benchmark/lib/*      macro harness classpath (benchmark source set + deps)
hdr-plot/            vendored tmp/hdr-plot script for on-host or operator plots
bin/                 run scripts (run-jmh.sh, run-macro.sh, plot.sh)
```

Build steps (new `deploy/bench/build-artifacts.sh`, to be written in 6a):

1. `./gradlew jmhJar` - executable benchmarks jar (me.champeau.jmh provides it).
2. Package the `benchmark` source set runtime classpath (add an
   `installDist`-style distribution for `BenchmarkRunner`, or stage
   `benchmarkRuntimeClasspath` jars).
3. Download and unpack the pinned Temurin 21 JRE.
4. Stage `bin/` run scripts and vendored hdr-plot, then `tar czf`.

This keeps the JDK, gradle, and dependency resolution entirely on the operator;
the host just extracts and runs `java`, exactly like the justrade tarball.

## 6. Infrastructure (Terraform) - `deploy/bench/terraform/`

Single-instance analogue of justrade `deploy/aws/terraform`:

- `aws_vpc` + `aws_subnet` (public IP for SSH), no placement group.
- `aws_instance`: storage-optimized shape, instance-store NVMe, pinned AMI
  (Temurin-friendly base, e.g. Ubuntu LTS or Amazon Linux).
- Security group: **SSH (22) from the operator CIDR only**. No service ports.
- Outputs: `host_public_ip`, `host_private_ip`, `nvme_device`.

Reuse justrade's sysctl approach but for IO, not Aeron sockets.

## 7. Provisioning (Ansible) - `deploy/bench/ansible/`

One play, one host group. Tasks:

1. Format and mount the NVMe instance-store device at `/data` (xfs, `noatime`),
   which is where the harness writes the DB directory.
2. IO/CPU determinism for low variance:
   - CPU governor = `performance`; disable turbo if variance matters.
   - Transparent Huge Pages = `never` (tail-latency stability).
   - `vm.swappiness = 1`; ensure no swap thrash.
   - Isolate benchmark cores (`isolcpus` or run under `taskset`/`cgroup`).
3. Extract `halo-next-bench.tgz` to `/opt/halo-next-bench`.
4. Drop the run scripts and a results directory `/data/results`.

No systemd services are enabled (unlike justrade's long-running nodes); the
benchmark runs are one-shot commands invoked by the run playbooks.

## 8. Run workflow (Ansible run playbooks)

- `run-jmh.yml`: executes the JMH suite with full rigor (not `-PquickBench`):
  multiple forks, warmup + measurement iterations, `-prof gc`. Enforces the
  ADR-0003 budgets (this is the authoritative gate, where the WSL caveat no
  longer applies). Writes `results/jmh/results.json`.
- `run-macro.yml`: runs the macro tiers in order, each pinned to isolated cores
  with `taskset`, dropping the page cache between IO-bound tiers
  (`echo 3 > /proc/sys/vm/drop_caches`) so cold-read numbers are honest:
  - `smoke` and `small` for sanity, then `medium` for the baseline of record,
    optionally `release` (500M x 1KB ~ 500 GB) if the NVMe has capacity.
  - Latency workloads (`READ_RANDOM`, `READ_AND_UPDATE`, `SOAK`) emit `.hgrm`.
  - `SOAK` runs with an allocation profiler to assert zero steady-state GC.
- GC strategy per the engine rules: ZGC / Shenandoah for operational windows;
  Epsilon + sized heap for zero-GC measurement windows.

Each run records the instance type, kernel, JDK build, mount options, and
`drop_caches` state alongside the numbers.

## 9. Result collection and ADR update

- `scp` / `ansible fetch` pulls `/data/results` back to the operator:
  JMH `results.json`, macro `*.json` / `*.md`, `*.hgrm`.
- Render charts with the existing `benchmarkPlot` task (or vendored hdr-plot) on
  the operator: overlay tiers / workloads for comparison.
- Update ADR-0003 (or a new ADR-0007 "Macro and host baselines"): record the
  authoritative Tier 1 numbers and the first real Tier 2 macro baselines, plus
  the > 10 percent regression threshold. These supersede the WSL "indicative"
  table for gating decisions.

## 10. Teardown and cost

- `terraform destroy` after results are fetched; instance store is ephemeral so
  nothing persists - fetch before destroy.
- The host is short-lived (spin up, run, collect, tear down); cost is bounded to
  the benchmarking window. Document the run in the ADR so it is reproducible
  without keeping the host alive.

## 11. Security

- Ingress is SSH-only from the operator CIDR; no public service ports (halo-next
  runs nothing on the network during benchmarking).
- Host-access certificates / keys are pre-provisioned (section 3).
- The artifact is built and signed-off on the operator side; the host never
  compiles code or fetches dependencies.
- Instance-store data is ephemeral and destroyed with the host.

## 12. CI integration

- Not part of the per-commit gate. Triggered on demand or nightly against a
  freshly provisioned host.
- The operator-side `./gradlew jmhBudgetCheck -PquickBench` smoke gate stays in
  CI; the full-rigor JMH run on the dedicated host is the authoritative baseline
  capture, run out-of-band.

## 13. Implementation phases (deploy scaffolding to build next)

1. 6a - `deploy/bench/build-artifacts.sh` + `jmhJar` wiring + a `BenchmarkRunner`
   distribution; produce `halo-next-bench.tgz`.
2. 6b - `deploy/bench/terraform/` single-instance, NVMe, SSH-only.
3. 6c - `deploy/bench/ansible/` provisioning (NVMe mount, THP/governor/sysctl,
   extract tarball).
4. 6d - `run-jmh.yml` + `run-macro.yml` run playbooks with core pinning and
   cache-drop.
5. 6e - result fetch + hdr-plot charts + ADR-0003/0007 baseline update.

## 14. Open questions

- Cloud vs bare metal: a fixed bare-metal box gives the most stable tails; the
  Terraform path is for convenience and repeatability. Decide per budget.
- `release` tier (500 GB) requires a large NVMe; confirm the instance store size
  before enabling it, else cap at `medium`.
- Whether to also vendor async-profiler into the tarball for on-host flame graphs
  during SOAK, or keep profiling operator-side.
