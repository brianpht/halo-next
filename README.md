# halo-next

A fast, embedded, persistent key-value store for the JVM. halo-next is a JDK 21
re-implementation of [HaloDB](https://github.com/yahoo/HaloDB) built on the
[Agrona](https://github.com/aeron-io/agrona) framework.

## Features

- Append-only, log-structured storage with immutable rolled files.
- Off-heap in-memory index: all keys and metadata off the Java heap, near-zero
  GC pressure.
- Read amplification = 1 (a single disk read per `get`).
- Single-writer, multi-reader; background compaction as an Agrona agent.
- On-disk Format v1: little-endian, CRC32C-checked.
- Fast recovery: a clean close writes an index checkpoint, so the next open
  rebuilds the index from one sequential read instead of replaying every file
  (ADR-0011). Always falls back to full replay on a crash or any mismatch.
- Per-file catalog: a durable, queryable record of every data file and its
  compaction pressure (ADR-0009), with a read-only `CatalogTool` CLI.
- Change feed: `replayFrom(sequence, consumer)` streams a put/delete delta for
  replication, incremental backup, or change-data-capture (ADR-0010).
- Consistent snapshots via hard-linking (`snapshot()` / `clearSnapshot()`).
- Configurable durability through sync levels (ADR-0008) and a single-writer
  liveness mark file (ADR-0007).
- Optional fixed-slot memory-pool index strategy for uniform-key workloads -
  predictable memory, zero fragmentation (ADR-0012).

## Usage

```java
import io.justrade.halonext.api.HaloDB;
import io.justrade.halonext.config.HaloDBOptions;

HaloDBOptions options = new HaloDBOptions()
        .setMaxFileSize(1024 * 1024 * 1024)
        .setCompactionThresholdPerFile(0.5)
        .setNumberOfRecords(100_000_000);

try (HaloDB db = HaloDB.open("/path/to/db", options)) {
    db.put("key".getBytes(), "value".getBytes());
    byte[] value = db.get("key".getBytes());
    db.delete("key".getBytes());

    // Observability and iteration
    var stats = db.stats();                 // size, data/tombstone files, stale bytes, op counts
    try (var it = db.newKeyIterator()) {
        while (it.hasNext()) {
            byte[] k = it.next();
        }
    }

    // Change feed (replication / CDC): stream the delta since a cursor.
    long head = db.replayFrom(1, new io.justrade.halonext.core.ChangeConsumer() {
        public void onPut(byte[] k, byte[] v, long seq) { /* apply to replica */ }
        public void onDelete(byte[] k, long seq) { /* apply to replica */ }
    });
}
```

Keys are 1 to 255 bytes. Run on JDK 21 with the Agrona / CRC32C module opens (see
the build JVM arguments).

### Tooling

`io.justrade.halonext.tool.CatalogTool` is a read-only CLI over a database
directory:

```
CatalogTool describe <db-directory>   # list file descriptors and data-file sizes
CatalogTool verify   <db-directory>   # check slot CRCs and cross-check data files
```

## Documentation

- [docs/architecture.md](docs/architecture.md) - module map, write/read/compaction
  paths, recovery, catalog, change feed, concurrency model.
- [docs/tuning.md](docs/tuning.md) - every `HaloDBOptions` knob and how to tune it.
- [docs/migration-from-halodb.md](docs/migration-from-halodb.md) - API mapping and
  on-disk incompatibility with HaloDB.
- [docs/examples.md](docs/examples.md) - the runnable finance-ledger example.
- [docs/decisions/](docs/decisions/) - architectural decision records (ADRs), the
  source of truth for design.
- [docs/plan/](docs/plan/) - feature and port plans with sprint status.

## Status and roadmap

Core engine, catalog, fast recovery, snapshots, change feed, and the memory-pool
index strategy are implemented. The following are planned but not yet done:

- [ ] Replication followers (replication plan, Sprints 2 - 5): a resumable
      `Follower` with a persisted cursor, an incremental / streaming cursor, live
      replay-merge, and a network transport with failover. Only the pull-based
      change feed (`replayFrom`) is implemented today.
- [ ] Version-pinning / file ref-counting (ADR-0006, Proposed): let snapshots and
      iterators pin file versions instead of pausing compaction.
- [ ] Authoritative benchmark capture (benchmark deploy plan, step 6e): run the
      Tier 1 / Tier 2 suites on a dedicated host and record the numbers in
      ADR-0003. The harness (build, Terraform, Ansible, run scripts) lives in
      `deploy/bench`.

See [docs/plan/replication-feature-plan.md](docs/plan/replication-feature-plan.md),
[docs/plan/halo-next-benchmark-deploy-plan.md](docs/plan/halo-next-benchmark-deploy-plan.md),
and the ADRs for details.

## Build

```
./gradlew build                      # library + benchmarks + tests
./gradlew test integrationTest       # unit + integration tests
./gradlew jmh                        # JMH benchmarks
./gradlew jmhBudgetCheck -PquickBench  # hot-path latency gate
./gradlew ledgerExample              # run the finance ledger example
./gradlew spotlessApply              # auto-format
```

Toolchain: JDK 21 LTS.

## Examples

Runnable usage examples live in `src/examples`. The finance ledger
([docs/examples.md](docs/examples.md)) models a durable, double-entry account
store and proves the guarantees that matter for money - value-conserving
transfers and balances that survive a restart:

```
./gradlew ledgerExample                               # defaults: 2000 accounts, 20000 transfers
./gradlew ledgerExample -Paccounts=5000 -Ptransfers=50000
```

## License

Apache 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE). Derived from HaloDB
(Copyright 2018, Oath Inc) and built on Agrona (Copyright Real Logic Limited).
