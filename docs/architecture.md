# halo-next Architecture

halo-next is an embedded, append-only key-value store: a JDK 21 port of HaloDB
built on the Agrona framework. All keys and their metadata live in an off-heap
index; values live in append-only log files on disk. A read costs one disk
seek (read amplification = 1).

## Module map

```mermaid
flowchart TD
    API["api: HaloDB facade, iterators, stats, snapshot, change feed"] --> Core
    Tool["tool: CatalogTool read-only CLI"] --> Core
    Core["core: HaloEngine, MetaFile, Catalog, IndexCheckpoint, recovery"] --> Index
    Core --> File
    Core --> Compaction
    Index["index: OffHeapIndex, chained + memory-pool segments, NativeAllocator, Hashing64"] --> Agrona[("Agrona UnsafeApi / collections / ring buffer")]
    File["file: DataFile, IndexFile, TombstoneFile, DbDirectory"] --> Buffer
    Compaction["compaction: CompactionAgent, RateLimiter"] --> Core
    Buffer["buffer: flyweights (record, index, tombstone, meta, file descriptor) + CRC32C codec"] --> Agrona
    Config["config: HaloDBOptions, SyncLevel"] --> Core
```

## On-disk format (Format v1)

All structures are little-endian with a leading CRC32C. See
docs/decisions/0002-on-disk-format.md.

- Data record (18-byte header): crc32c, version, keySize, valueSize,
  sequenceNumber, then key, then value.
- Index entry (22-byte header): crc32c, version, keySize, recordSize,
  recordOffset, sequenceNumber, then key.
- Tombstone (14-byte header): crc32c, version, sequenceNumber, keySize, then key.
- META (19 bytes): crc32c, version, open flag, sequenceNumber, io-error flag,
  maxFileSize.

Files are named `<id>.data`, `<id>.index`, `<id>.tombstone`, plus `META`.

Two additional, non-authoritative files support observability and fast recovery:

- `CATALOG` - fixed-size, CRC32C-checked descriptor slots, one per data file
  (state, fileId, totalBytes, staleBytes). Updated only at file lifecycle events
  and close, never per record. See docs/decisions/0009-catalog.md.
- `INDEX.checkpoint` - a CRC-framed serialization of the live off-heap index,
  written on a clean close for fast recovery. See docs/decisions/0011-fast-recovery.md.

Both are reconciled or rebuilt from the authoritative index/tombstone files on
open, so a missing or corrupt copy never causes an incorrect read.

## Write path

```mermaid
sequenceDiagram
    participant C as Caller
    participant E as HaloEngine (single writer)
    participant D as DataFile
    participant X as IndexFile
    participant I as OffHeapIndex
    C->>E: put(key, value)
    E->>E: seq = nextSequenceNumber++
    E->>D: append record (roll if full)
    E->>X: append index entry
    E->>I: mark old version stale, put(key -> fileId, valueOffset, valueSize, seq)
    E-->>C: ok
```

Writes are serialized by a single write lock. Records are appended sequentially;
rolled files become immutable.

## Read path

```mermaid
sequenceDiagram
    participant C as Caller
    participant E as HaloEngine
    participant I as OffHeapIndex
    participant D as DataFile
    C->>E: get(key)
    E->>I: lookup(key) -> fileId, valueOffset, valueSize
    E->>D: read valueSize bytes at valueOffset
    D-->>C: value bytes
```

Reads do not take the write lock. The index segment spin-lock guards the lookup;
the value read is a single positional read. If a file is being retired by
compaction, `get` re-resolves through the index and retries.

## Compaction

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Queued: staleBytes/total >= threshold
    Queued --> Compacting: agent polls file id (rate-limited)
    Compacting --> Migrating: copy live records to new file, index.replace(by seq)
    Migrating --> Retired: delete old data + index files
    Retired --> Idle
```

A background Agrona `Agent` (on an `AgentRunner` with `BackoffIdleStrategy`)
drains a `ManyToOneRingBuffer` of file ids. Each file is rewritten out of place:
live records migrate to a separate compaction write file and the index is
updated with a sequence-number guard. Write amplification is approximately
`1 / compactionThresholdPerFile`.

## Snapshot and pause

`snapshot()` captures a consistent on-disk image by hard-linking (or copying) the
database files, so it must observe a quiescent compaction state. The engine uses
a pause handshake owned by the single compaction thread (see ADR-0005):

```mermaid
sequenceDiagram
    participant A as Compaction agent
    participant S as snapshot caller
    A->>A: beginCompaction() under pauseLock: poll + mark active (atomic)
    A->>A: rateLimiter.acquire(size, abort=pausePending)
    S->>S: pauseCompaction(): set pauseRequested, await !active
    A->>A: compact(fileId), then endCompaction(): clear active + signal
    S->>S: flush files, hard-link image, resumeCompaction()
```

A compaction work unit is bracketed by `beginCompaction()` and `endCompaction()`,
so it spans the rate-limit wait as well as the rewrite. `beginCompaction()` both
checks the pause flag and marks the unit active in one `pauseLock` section, so a
pause can never slip between polling a file and starting its compaction. While
`pauseRequested` stays set no new unit begins, and the rate-limit wait aborts
early on a pending pause so the pause is not delayed by throttling. Lock order is
always `pauseLock` then `writeLock`.

## Recovery

On open the engine replays every index file (ascending) to rebuild the off-heap
index, then applies tombstones (a tombstone deletes a key only if no newer
record exists). The next sequence number and file id follow the maxima seen.
Torn or corrupt trailing entries are detected by CRC32C and stop replay for that
file. The META open flag distinguishes a clean shutdown from a crash.

### Fast recovery (index checkpoint)

On a clean close the engine serializes the live off-heap index to a CRC-framed
`INDEX.checkpoint`. If the next open sees a clean shutdown (META) and a valid
checkpoint, it rebuilds the index from that single sequential read and skips
index/tombstone replay, restoring per-file stale accounting from the catalog. Any
header/chunk CRC mismatch, entry-count mismatch, reference to a missing file, or a
dirty shutdown clears the partial index and falls back to the authoritative full
replay. The checkpoint is consumed on open and rewritten on the next clean close.
Gated by `indexCheckpointEnabled` (default on). See docs/decisions/0011-fast-recovery.md.

## Catalog

A per-data-file catalog (`CATALOG`) chronicles one descriptor per data file -
state, fileId, total bytes, and stale bytes - in fixed-size, CRC32C-checked slots
addressed by a dense slot index with free-list reuse. It is updated only at file
lifecycle events (create, roll, retire) and at close, never on the hot path, and
is rebuilt from the recovered truth after replay. `HaloDB.forEachFileDescriptor`
exposes it for per-file compaction-pressure inspection, and the read-only
`tool.CatalogTool` CLI (`describe` / `verify`) reads it offline. See
docs/decisions/0009-catalog.md.

## Change feed

`HaloDB.replayFrom(fromSequence, consumer)` streams a state delta - the latest
surviving value of every key with sequence `>= fromSequence`, then a delete for
every key removed and not re-added - and returns the engine head sequence. It
pauses compaction for the scan (files are not retired under the cursor) but does
not block writers. Delivery is idempotent and resumable, the foundation for
replication, incremental backup, and change-data-capture. See
docs/decisions/0010-change-feed.md.

Status: the pull-based feed is implemented. A resumable follower, an incremental
cursor, live replay-merge, and a network transport are planned (TODO; see
docs/plan/replication-feature-plan.md, Sprints 2 - 5).

## Index strategies

The off-heap index selects a per-segment allocation strategy at open:

- Chained (default): each entry is a right-sized native allocation freed
  individually. Accepts any key length in [1, 255].
- Memory pool (`useMemoryPool` + `fixedKeySize`): entries are fixed-size slots
  carved from preallocated chunks and recycled through an intrusive free list,
  giving predictable memory and zero fragmentation for uniform-key workloads. See
  docs/decisions/0012-memory-pool-and-alloc-free-compaction.md.

Compaction migrates records buffer-to-buffer (direct-buffer index lookup/replace
plus a verbatim record copy), so it allocates no per-record key/value array.

## Durability and liveness

- Sync levels (`SyncLevel` NONE / DATA / METADATA, ADR-0008): `dataSyncLevel`
  controls what a data-file flush forces; `catalogSyncLevel` applies to the
  recovery-critical index, tombstone, and catalog files. `syncWrite` forces a
  flush after every append; `flushDataSizeBytes` flushes after a byte threshold.
- Mark file (ADR-0007): a liveness file with a heartbeat rejects a second engine
  opening a live directory, enforcing the single-writer invariant. A stale
  heartbeat (crash or clean close) is reclaimed on open.

## Concurrency model

- Single writer: all mutations serialized by one lock.
- Multi reader: readers resolve versions through sequence numbers; no write lock.
- Index: power-of-two segments (at least 2x CPUs), per-segment spin-lock.
- Compaction: one background agent thread; file-id allocation and the read-file
  array are guarded by a dedicated monitor; the index uses sequence-number
  guarded `replace`.
- Pause/snapshot: a dedicated `pauseLock` plus a condition variable quiesce the
  compaction agent for a consistent snapshot (ADR-0005); the hot path never
  touches it.

## Not yet implemented (TODO)

- Replication followers beyond the pull change feed: resumable follower + cursor
  durability, incremental/streaming cursor, replay-merge, transport + HA
  (replication plan, Sprints 2 - 5).
- Version-pinning / file ref-counting so snapshots and iterators pin versions
  instead of pausing compaction (ADR-0006, Proposed).
