# halo-next Catalog Feature Plan

Status: Accepted (Sprints 0 - 5 delivered)
Owner: halo-next
Last updated: 2026-12-31
Source of truth for architectural decisions: `/docs/decisions` (see ADR-0009, ADR-0011)

## 1. Goal

Add a durable, queryable, per-data-file catalog to halo-next, modelled on the
Aeron Archive catalog, so the engine keeps an on-disk record of every data file and
its compaction pressure. The catalog is the foundation for per-file observability,
future recovery acceleration, and external tooling, without regressing any core
invariant (read amplification = 1, zero hot-path allocation, single-writer).

This document plans the work as a sequence of sprints. Sprints 0 - 3 describe the
delivered catalog implementation (`core.Catalog`); Sprints 4 - 5 build on it and are
now delivered too: fast recovery from an index checkpoint (ADR-0011) and read-only
catalog tooling plus snapshot integration.

## 2. Background and Motivation

halo-next persisted only a single fixed-size `META` block (clean/dirty flag, next
sequence number, max file size). It had no durable, queryable record of individual
data files, and per-file stale accounting lived only in the in-memory
`staleBytesPerFile` map, recomputed by replaying every index file on open.

Aeron Archive solves the equivalent problem with a Catalog that chronicles one
`RecordingDescriptor` per recording in fixed-size, checksummed slots, queryable at
runtime. Item 3 of the Aeron-Archive comparison proposed the same idea for halo-next
data files. See the comparison analysis and ADR-0009 for the decision record.

### Problems addressed

- No durable per-file metadata (sizes, stale bytes, liveness) outside the data and
  index files.
- Per-file compaction pressure is not inspectable by operators or tools.
- No structured substrate to later shrink open-time index replay.

### Non-goals (this feature)

- Replacing index-file replay as the authoritative index rebuild on open.
- Making the catalog authoritative for stale accounting after a crash.
- Memory-mapping the catalog or exposing it to lock-free concurrent readers.
- Changing the record / index-entry / tombstone / `META` on-disk layouts.

## 3. Scope

In scope:

- A new `CATALOG` file with a versioned header and fixed-size descriptor slots.
- A `FileDescriptorFlyweight` codec: `{ state, fileId, totalBytes, staleBytes }`.
- A `core.Catalog` that manages slots (allocate, update, free, grow) with CRC32C
  per slot and per header.
- Engine integration at data-file lifecycle events plus a reconcile-on-open step.
- An allocation-free query API on the engine and the `HaloDB` facade.
- ADR-0009 plus unit, property, and integration tests.

Out of scope (tracked in Sprints 4 - 5): fast recovery from the catalog, snapshot
inclusion, an archive-style CLI, and mmap.

## 4. Target Design

### 4.1 Component view

```mermaid
flowchart TD
    subgraph Engine [HaloEngine - single writer and compaction agent]
        W[Write path: put / delete / rollWriteFile]
        C[Compaction agent: migrate / rollCompactionFile / retireFile]
        R[recover: index replay rebuilds off-heap index]
        Q[forEachFileDescriptor query]
    end
    CAT[(Catalog - CATALOG file)]
    IDX[(Index files - authoritative on open)]

    W -->|upsert at create and roll| CAT
    C -->|upsert at roll, remove at retire| CAT
    R -->|rebuild: clear then snapshot truth| CAT
    R -->|replay rebuilds| IDX
    Q -->|read descriptors with live overlay| CAT
```

Key property: the off-heap index is still rebuilt from the index files on open; the
catalog is reconciled to that recovered truth, so a missing, stale, or corrupt
catalog never produces an incorrect read.

### 4.2 On-disk format (Format v1, CATALOG_VERSION = 1)

Little-endian, consistent with the other on-disk structures. CRC32C covers every
byte after the checksum field.

Header (16 bytes):

| Field    | Offset | Size | Notes                          |
|----------|--------|------|--------------------------------|
| crc32c   | 0      | 4    | over bytes [4, 16)             |
| version  | 4      | 1    | CATALOG_VERSION                |
| slotLen  | 5      | 2    | fixed slot length (32)         |
| capacity | 7      | 4    | number of slots currently sized|
| reserved | 11     | 5    | zero                           |

Descriptor slot (32 bytes used; 26-byte payload):

| Field      | Offset | Size | Notes                       |
|------------|--------|------|-----------------------------|
| crc32c     | 0      | 4    | over bytes [4, 26)          |
| version    | 4      | 1    | CATALOG_VERSION             |
| state      | 5      | 1    | 0 = FREE, 1 = LIVE          |
| fileId     | 6      | 4    | data file id                |
| totalBytes | 10     | 8    | bytes written to the file   |
| staleBytes | 18     | 8    | superseded or deleted bytes |

Slot addressing: data file ids are monotonic and never reused, so a dense slot
index is used with an in-memory `fileId -> slot` map. A retired file's slot is
marked FREE and returned to a free list for reuse. The slot array grows by doubling
capacity and rewriting the file.

### 4.3 Maintenance points (cold path only)

| Event                 | Catalog action                                   |
|-----------------------|--------------------------------------------------|
| open a new write file | `upsert(fileId, 0, 0)` with state LIVE           |
| roll the write file   | `upsert(fileId, writeOffset, stale)` final size  |
| open compaction file  | `upsert(fileId, 0, 0)`                           |
| roll compaction file  | `upsert(fileId, writeOffset, stale)`             |
| retire a file         | `remove(fileId)` (slot freed)                    |
| recover (post replay) | `clear()` then snapshot every open file          |
| close                 | snapshot open files, then `flush()`              |

No catalog write happens per record. The hot path (`get` / `put` / `delete` steady
state) is untouched.

## 5. Milestones

| Milestone | Theme                              | Sprints | Exit criteria                                   |
|-----------|------------------------------------|---------|-------------------------------------------------|
| C0        | Design and format decided          | 0       | ADR-0009 accepted; format locked                |
| C1        | Catalog core delivered             | 1       | Catalog + flyweight, unit and property tests    |
| C2        | Engine integration and query       | 2       | Lifecycle wiring, reconcile-on-open, query API  |
| C3        | Testing and validation             | 3       | Integration tests green; JMH within budget      |
| C4        | Fast recovery                      | 4       | Open-time replay reduced using catalog          |
| C5        | Tooling and snapshot               | 5       | Catalog CLI; snapshot includes catalog          |

## 6. Sprints

Each sprint ends with: spotless + checkstyle + `-Werror` clean, unit and
integration tests green, and (from Sprint 2 on) a JMH quickBench run with no > 10%
regression versus the ADR-0003 budget. Any format or API decision is recorded as an
ADR under `/docs/decisions`.

### Sprint 0 - Design and format (C0) - DELIVERED

Goal: lock the catalog design and on-disk format before writing code.

- Confirm the problem and non-goals against the Aeron-Archive comparison.
- Decide slot layout, header layout, addressing scheme, and durability knob
  (`catalogSyncLevel`, from ADR-0008).
- Decide the correctness boundary: index replay stays authoritative; the catalog is
  reconciled on open, never trusted for reads.
- Write ADR-0009.

Deliverables: ADR-0009 accepted; `Format.CATALOG_VERSION` and `FileNames.CATALOG_FILE`
constants reserved.

Acceptance: format table reviewed; no change to existing on-disk structures.

### Sprint 1 - Catalog core (C1) - DELIVERED

Goal: a standalone, well-tested catalog data structure.

- `buffer.FileDescriptorFlyweight`: zero-copy codec over `MutableDirectBuffer`,
  little-endian, CRC32C store/verify, matching the locked layout.
- `core.Catalog`: `open`, `upsert`, `remove`, `clear`, `forEach`, `flush`, `close`.
  - Dense slot index with a `fileId -> slot` map (`Int2IntHashMap`) and a free list
    (`IntArrayList`).
  - Grow by doubling capacity, copying the direct buffer, and rewriting the file.
  - Per-slot and per-header CRC; torn or stale slots are ignored on read.
  - All mutators synchronized (callers may be the writer thread or compaction agent).
  - `FileChannel`-based writes of a single changed slot region (no mmap).

Deliverables: `FileDescriptorFlyweightTest` (round-trip + corruption, jqwik) and
`CatalogTest` (upsert/update, remove + slot reuse, grow beyond initial capacity,
persistence across reopen, corrupt-slot tolerance, clear, empty-on-fresh-open).

Acceptance: all unit and property tests green; no public hot-path surface added.

### Sprint 2 - Engine integration and query API (C2) - DELIVERED

Goal: wire the catalog into the engine lifecycle and expose a query.

- Construct the catalog in `HaloEngine.open` before `recover`; close it (and the
  mark file) on failure.
- Update the catalog at every lifecycle point in the table in section 4.3.
- After replay, `rebuildCatalog()` = `clear()` + `snapshotCatalogLocked()` so the
  catalog matches the recovered truth.
- Snapshot open files and `flush()` on close (best-effort: never block close on the
  non-authoritative catalog).
- Add `FileDescriptorConsumer` (allocation-free visitor) and
  `forEachFileDescriptor` on `HaloEngine` and the `HaloDB` facade. Open files report
  their live size and current stale accounting.
- Honor `catalogSyncLevel` for durability.

Deliverables: integration-ready engine; facade method; no `META` behavior change.

Acceptance: lock order `writeLock -> catalog monitor` verified (no inversion);
existing engine and crash-recovery tests still green; JMH quickBench within budget.

### Sprint 3 - Testing and validation (C3) - DELIVERED

Goal: prove correctness and no regression at the engine level.

- `CatalogIT`:
  - descriptor set size equals `numberOfDataFiles` after rolling writes;
  - overwrites produce stale bytes that sum to `totalStaleBytes`;
  - catalog persists and the `CATALOG` file exists after close; descriptors rebuilt
    on reopen;
  - retired files are removed from the catalog after a driven compaction.
- Confirm crash-recovery and mark-file suites are unaffected.
- Run `spotlessApply`, `checkstyleMain/Test`, `compileJava` (-Werror),
  `test integrationTest`, and `jmh -PquickBench`.

Deliverables: green CI gates; recorded quickBench numbers (put and get within the
ADR-0003 budget).

Acceptance: all gates pass with zero warnings; tail-latency budget not regressed.

### Sprint 4 - Fast recovery from the catalog (C4) - DELIVERED

Goal: use the catalog to reduce open-time work, safely.

- A whole-index checkpoint (`core.IndexCheckpoint`, `INDEX.checkpoint`) is written on
  clean close so the off-heap index can be reconstructed without full index-file
  replay (ADR-0011).
- On a clean shutdown (`META`) with the checkpoint enabled, open loads the checkpoint
  and skips index and tombstone replay; per-file stale accounting is restored from the
  catalog. Any header/chunk CRC mismatch, entry-count mismatch, or reference to a
  missing data file falls back to full replay.
- Correctness fallback: any verification failure clears the partially loaded index and
  triggers the authoritative replay path; a dirty shutdown never trusts the checkpoint.

Deliverables: ADR-0011; `IndexCheckpointTest` (round-trip, corruption, unknown file id,
empty, missing) and `FastRecoveryIT` (recover from the checkpoint alone after deleting
index/tombstone files; overwrites and deletes survive; corrupt checkpoint falls back to
replay; checkpoint consumed on open and rewritten on close; disabled option).

Acceptance: no correctness regression (full suite green, including crash-injection);
reopen rebuilds the index from one sequential read instead of full-history replay.

### Sprint 5 - Tooling and snapshot integration (C5) - DELIVERED

Goal: operator-facing value on top of the catalog.

- An `ArchiveTool`-style read-only CLI (`tool.CatalogTool`, backed by the public
  `core.CatalogReader`): `describe` (list descriptors and the matching data-file size)
  and `verify` (report corrupt slots and cross-check each descriptor's data file
  exists and is at least its recorded total; non-zero exit on failure).
- Snapshots now include the `CATALOG` file, so a snapshot carries its descriptors; a
  snapshot opened as a fresh engine still reconciles the catalog from replay.

Deliverables: `CatalogToolIT` (describe, verify pass, verify fail on a missing data
file, usage) and `CatalogIT.snapshotIncludesCatalogAndOpensConsistently`.

Acceptance: CLI output matches the live query on a populated directory; snapshot
opened as a fresh engine remains consistent.

## 7. Testing Strategy

| Layer        | Tests                                                                 |
|--------------|-----------------------------------------------------------------------|
| Codec        | `FileDescriptorFlyweightTest`: round-trip and corruption (jqwik)      |
| Catalog unit | `CatalogTest`: upsert/update, remove + reuse, grow, reopen, corrupt, clear |
| Engine IT    | `CatalogIT`: set vs data files, stale sum, persistence, retire        |
| Regression   | existing crash-recovery, mark-file, sync-level, compaction suites     |
| Performance  | `jmh -PquickBench`: `put` and `get` within ADR-0003 budget            |

Property and crash tests follow the project rules: deterministic clocks, real temp
directories, identical reads after reopen.

## 8. Risks and Mitigations

| Risk                                             | Impact                    | Mitigation                                                        |
|--------------------------------------------------|---------------------------|-------------------------------------------------------------------|
| Catalog diverges from truth after a crash        | Wrong compaction stats    | Rebuild from authoritative replay on open; reads never use catalog|
| Catalog write on the hot path                    | Latency regression        | Update only at cold lifecycle events; JMH gate                    |
| Unbounded `CATALOG` growth from monotonic file ids | Disk bloat              | Dense slot index with free-list reuse, not fileId-indexed slots   |
| Lock inversion (writeLock vs catalog monitor)    | Deadlock                  | Single order `writeLock -> catalog monitor`; catalog never takes writeLock |
| Torn slot write on crash                         | Corrupt descriptor read   | Per-slot CRC32C; invalid slots ignored and rebuilt                |
| Fast-recovery correctness (Sprint 4)             | Data loss on open         | Verification + full-replay fallback; crash tests gate             |

## 9. Definition of Done (per sprint)

- spotless + checkstyle + `compileJava` (-Werror) clean; zero warnings.
- Unit and integration tests green; new behavior covered by tests that fail without
  the change.
- `jmh -PquickBench` within the ADR-0003 budget (from Sprint 2 on).
- On-disk or API decisions recorded as an ADR under `/docs/decisions`.
- No change to the record / index-entry / tombstone / `META` layouts without an
  explicit format version bump and ADR.
- ASCII only; no em-dashes or emojis; diagrams in Mermaid.

## 10. Open Questions

- Sprint 4: checkpoint the whole off-heap index, or per-file index digests? The
  former is simpler to reason about; the latter enables partial replay.
- Should the catalog eventually absorb the `META` fields (clean/dirty, counters) to
  become the single engine metadata file, or stay a dedicated per-file store?
- Sprint 5: standalone CLI module vs a subcommand of an existing admin entry point.
