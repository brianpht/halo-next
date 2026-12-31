# halo-next Tuning Guide

All knobs live on `HaloDBOptions`. Defaults favor correctness and durability.
Tune per deployment and record non-default choices under /docs/decisions.

## Sizing the index

- `setNumberOfRecords(n)` - preallocate the off-heap index. Set to about 2x the
  expected live key count to avoid rehashing. The index stores 20 bytes of
  metadata plus the key per entry, off-heap.

## File sizes and rollover

- `setMaxFileSize(bytes)` - size of each data file before rolling. Larger files
  mean fewer open handles and faster compaction accounting but slower open (more
  to replay per file). Typical production value: 1 GiB.
- `setMaxTombstoneFileSize(bytes)` - size of each tombstone file.

## Durability

- `setSyncWrite(true)` - fsync after every append. Strongest durability, lowest
  throughput. Use when a flushed write must survive power loss.
- `setFlushDataSizeBytes(n)` - fsync after n unflushed bytes. `-1` leaves
  flushing to the OS page cache (fastest, survives process crash but not power
  loss). This is the main durability-vs-throughput dial.

Visibility (read-after-write in the same process) does not require a flush; it is
served from the page cache. Flushing controls durability across power loss.

### Sync levels

What a flush forces to disk is set per file class (see ADR-0008):

- `setDataSyncLevel(level)` - durability of data files. Default `DATA`.
- `setCatalogSyncLevel(level)` - durability of the recovery-critical index,
  tombstone, and catalog files. Default `METADATA`; do not set this weaker than
  the data level, since recovery replays these files.

`SyncLevel` values: `NONE` (page cache only), `DATA` (force data pages), and
`METADATA` (force data pages and file metadata).

## Fast recovery

- `setIndexCheckpointEnabled(true)` - on by default. Writes an index checkpoint on
  a clean close so the next open rebuilds the index from one sequential read
  instead of replaying every index and tombstone file (ADR-0011). A crash or any
  checkpoint mismatch always falls back to the authoritative full replay, so this
  never affects correctness. Disable only to avoid the small close-time cost of
  serializing the index.

## Index strategy

- `setUseMemoryPool(true)` + `setFixedKeySize(bytes)` - allocate index entries
  from fixed-slot memory-pool chunks instead of a malloc per key, for predictable
  memory and zero fragmentation (ADR-0012). Every key must fit in `fixedKeySize`;
  a longer key is rejected. Enable only for workloads with a uniform, known key
  length. Off by default (the chained strategy accepts any key in [1, 255]).

## Liveness and single writer

- `setMarkFileEnabled(true)` - on by default. A liveness mark file rejects a
  second engine opening the same live directory, enforcing single-writer (ADR-0007).
  Disable only for in-process crash-recovery simulations that intentionally
  abandon an engine and reopen the same directory.
- `setMarkFileTimeoutMs(ms)` - activity timeout; a mark file whose heartbeat is
  older than this is treated as stale (crashed or cleanly closed) and reclaimed on
  open.

## Compaction

- `setCompactionThresholdPerFile(ratio)` - a file is compacted when
  `staleBytes / totalBytes >= ratio`. Write amplification is approximately
  `1 / ratio`. Lower ratio = less space amplification, more write amplification.
  0.5 is a balanced starting point; 0.75 favors write throughput.
- `setCompactionJobRate(bytesPerSecond)` - caps compaction throughput so it does
  not saturate IO bandwidth. Tune against your disk and the write rate.
- `setCompactionEnabled(false)` - disables background compaction (for example for
  read-only or bulk-load phases).

## Lifecycle

- `setCleanUpInMemoryIndexOnClose(true)` - free native index memory on close.

## Validating performance

Run the JMH suite and the allocation profiler:

```
./gradlew jmh -PquickBench -Pjmh.profilers=gc
./gradlew jmhBudgetCheck -PquickBench
```

The budget gate enforces the targets in docs/decisions/0003-perf-baseline.md.
Use a full run (drop `-PquickBench`) to publish formal numbers.
