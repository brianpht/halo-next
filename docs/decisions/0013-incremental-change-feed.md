# ADR-0013: Incremental (Delta-Scaled) Change Feed

- Status: Accepted
- Date: 2027-01-01
- Deciders: halo-next

## Context

The sequence-based change feed (ADR-0010) brings a replica up to date with
`HaloEngine.replayFrom(fromSequence, consumer)`. As first delivered, each call
scans every live data file and every tombstone file, emitting the records whose
sequence number is at or after `fromSequence`. That cost scales with the whole
dataset, not with the size of the delta since the last cursor. A follower polling a
large, mostly-idle store therefore re-reads hundreds of gigabytes on every call to
deliver a handful of new records - the problem replication Sprint 3 (the halo-next
analogue of Aeron Archive streaming) must remove.

Data files are append-only and immutable once rolled; the single writer assigns a
monotonic `sequenceNumber` to every mutation. So each immutable file covers a fixed,
contiguous-ish band of sequence numbers, and a file whose highest sequence is below
`fromSequence` cannot contain any record the call must deliver. Skipping those files
makes the feed cost scale with the delta.

## Decision

Track, in memory, the maximum sequence number present in each file and skip files
that cannot hold a record at or after the requested cursor.

- Index structure: a single `Long2LongHashMap fileMaxSequence` keyed by the global
  file id (data, compaction, and tombstone file ids share one monotonic id space),
  holding a safe upper bound on the highest sequence number in each immutable file.
- Skip rule: `replayFrom` skips any data or tombstone file whose recorded max
  sequence is below `fromSequence`. The mutable current write, compaction, and
  tombstone files have no recorded max and are always scanned, so newly written
  records are never missed.
- Maintenance (cold path only, never per hot-path record beyond one field write):
  - the write path records the current write file's last sequence in a field and
    publishes it into the map when the file rolls;
  - the delete path does the same for the current tombstone file;
  - the compaction agent accumulates the max migrated sequence and publishes it when
    a compaction file rolls;
  - `retireFile` removes a file's entry when the file is deleted.
- Concurrency: every mutation of `fileMaxSequence` happens under the existing
  `writeLock` (or single-threaded during recovery). The scan snapshots the set of
  files to read - and their skip decisions - under one `writeLock` acquisition after
  pausing compaction, then scans without the lock, so concurrent writers never race
  the map and never change an already-immutable file's band. This matches the feed's
  existing non-blocking, eventually-consistent contract.
- Recovery: the map is an in-memory index with no on-disk representation. It is
  rebuilt on open - data-file maxima from the recovered off-heap index (the exact max
  live sequence per data file, after either a full replay or a fast recovery), and
  tombstone-file maxima during the tombstone replay. After a fast recovery, tombstone
  files are not replayed, so their maxima stay unknown and those files are
  conservatively always scanned (tombstones are a small fraction of the data).

## Consequences

Positive:

- Feed cost scales with the delta: a small change set on a large dataset reads only
  the file(s) holding new records. `IncrementalFeedIT` asserts this directly via the
  count of files scanned.
- No on-disk format change and no new dependency. The catalog, record, index-entry,
  tombstone, and META layouts are untouched, so there is no format version bump and
  no backward-compatibility concern.
- No hot-path regression: the write and delete paths add one primitive field write
  each (already under `writeLock`); the map is touched only at file roll and retire.

Negative / neutral:

- The recorded maximum is a monotonic upper bound, so a file whose highest record has
  since been superseded may still be scanned (correct, just not maximally skipped).
  Compaction eventually retires such files. Data-file maxima restored from the index
  on open are exact (max live sequence); only long-lived files accumulate slack.
- The map is rebuilt on open rather than persisted, adding one O(n) pass over the
  off-heap index during recovery (cheap relative to replay or checkpoint load, which
  already iterate every entry).
- After a fast recovery, tombstone files are scanned until they roll or are cleaned
  up. This is bounded and affects only the tombstone portion of the feed.

## Alternatives Considered

- Persist min/max sequence in the catalog file descriptor (format v2 + ADR):
  durable and avoids the open-time index pass, but requires growing the descriptor
  slot, a catalog format version bump, and reconciliation of the new field on
  recovery; it also does not cover tombstone files (which are not in the catalog).
  Rejected in favor of the simpler, format-free in-memory index; revisit if the
  open-time pass ever shows up as a cost.
- Recompute per-file maxima by scanning the whole index on every `replayFrom` call:
  no extra state, but the cost is O(dataset) per call - exactly what this change sets
  out to remove. Rejected.
- A source-side push cursor that emits records as files roll: a natural extension for
  bounding follower lag, but larger and orthogonal to the skip optimization. Deferred
  to the replay-merge sprint (R4).
