# ADR-0009: Per-File Catalog of Data File Descriptors

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

The only engine metadata persisted outside the data / index / tombstone files was
the single fixed-size `META` block (clean/dirty flag, next sequence number, max
file size). There was no durable, queryable record of the individual data files or
their compaction pressure. Per-file stale accounting lived only in the in-memory
`staleBytesPerFile` map and was recomputed from scratch by replaying every index
file on open.

Aeron Archive keeps an analogous structure - the Catalog - that chronicles one
descriptor per recording, queryable at runtime and backed by fixed-size,
checksummed slots. halo-next item 3 in the Aeron-comparison analysis proposed the
same idea for data files.

## Decision

Add a persistent `core.Catalog` that chronicles one `FileDescriptorFlyweight`
descriptor per data file: `{ state, fileId, totalBytes, staleBytes }`.

- Storage: a `CATALOG` file in the database directory. Fixed-size 32-byte slots
  after a 16-byte header. Each slot and the header carry a CRC32C, so a torn or
  stale slot write is detected and ignored on read. Little-endian, consistent with
  the other on-disk structures.
- Addressing: data file ids are monotonic and never reused, so slots are addressed
  by a dense slot index with a `fileId -> slot` map; a retired file's slot is freed
  and reused. The slot array grows by reallocating and rewriting the file.
- Maintenance: the catalog is updated only at data-file lifecycle events (create,
  roll, retire) and at close - never per record. It is therefore a cold-path store
  with no hot-path (`get` / `put` / `delete`) impact. All mutators are synchronized
  because callers may be the single writer thread or the compaction agent.
- Recovery: the off-heap index is still rebuilt from the index files on open (the
  authoritative path, unchanged). After replay, the catalog is rebuilt to match the
  recovered truth (`clear()` + snapshot), so a missing, stale, or corrupt catalog is
  always safely reconciled and never a source of incorrect reads.
- Query: a new allocation-free `forEachFileDescriptor(FileDescriptorConsumer)` on
  the engine and the `HaloDB` facade reports each file's current total and stale
  bytes (open files report their live size and current stale accounting), useful for
  inspecting per-file compaction pressure.
- Durability: the catalog honors `catalogSyncLevel` (ADR-0008). `META` is retained
  as the clean/dirty-shutdown anchor; the catalog does not replace it.

## Consequences

Positive:

- Durable, checksummed, queryable per-file accounting - a foundation for external
  tooling and for future recovery acceleration.
- No change to the record / index-entry / tombstone / `META` layouts; the catalog is
  an additive new structure with its own `CATALOG_VERSION`. The index rebuild and all
  crash-recovery guarantees are unchanged.
- No hot-path or performance-budget impact: `put` / `get` remain within the ADR-0003
  budget (quickBench: put ~2.8 us, get ~1.1 us); catalog writes occur only at roll /
  open / close.

Negative / neutral:

- Adds one `CATALOG` file and a small amount of cold-path I/O at file lifecycle
  events and close.
- The catalog is currently a write-mostly persistence and observability layer: the
  on-open fast path still replays index files to rebuild the index. Using the catalog
  to skip or shrink replay work (true fast recovery) requires persisting enough index
  state to reconstruct the off-heap index and is deliberately deferred to a later ADR.
- Snapshots do not copy the `CATALOG` file; a snapshot opened as a fresh engine
  rebuilds its catalog from replay, so no inconsistency is possible.

## Alternatives Considered

- Extend the single `META` block with per-file arrays: `META` is a fixed-size block
  written atomically; growing it per file reinvents slot management and CRC-per-entry
  that the catalog provides cleanly. Rejected.
- Memory-map the catalog (as Aeron does) with `VarHandle` release ordering: justified
  only under concurrent lock-free readers. halo-next updates the catalog solely at
  cold events under a monitor, so a plain `FileChannel` write per changed slot is
  simpler and sufficient. The mmap approach can be revisited if the catalog ever moves
  onto a hotter path.
- Make the catalog authoritative for stale accounting and skip recomputation on open:
  deferred. Index replay remains authoritative so correctness does not depend on the
  catalog being perfectly in sync after a crash.
