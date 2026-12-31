# ADR-0010: Sequence-Based Change Feed (Replication Foundation)

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

halo-next is an embedded, single-writer, local store. The Aeron-Archive comparison
(item 4) proposed replication and replay-merge so a replica can be brought up to
date from a source and then follow the live stream. Aeron addresses recordings by a
linear byte position; halo-next has no global position but does assign a monotonic
`sequenceNumber` per mutation from its single writer.

Full replication (networking, live merge, cross-node transport) is a large,
high-risk effort and would pull Aeron in as a dependency, which the project
deliberately avoids. We want a correct, bounded first slice that is useful on its
own (incremental backup, change-data-capture, local follower sync) and is the
foundation the later replication sprints build on.

## Decision

Add a sequence-based change feed: `HaloEngine.replayFrom(long fromSequence,
ChangeConsumer consumer)` (and a `HaloDB` facade method).

- Semantics: it delivers a state delta that brings a replica consistent as of
  `fromSequence` up to the engine's current state:
  - `onPut(key, value, sequenceNumber)` for the latest surviving version of each key
    whose live sequence is `>= fromSequence` (identified via the off-heap index, so
    superseded versions are skipped);
  - `onDelete(key, sequenceNumber)` for each tombstone with sequence `>= fromSequence`
    whose key is currently absent from the index.
  It is a state delta, not a full operation log: intermediate superseded versions are
  not replayed. Applying puts then deletes converges a replica, because a key is
  either live (emitted as a put) or absent (emitted as a delete), never both.
- Cursor: returns the engine head sequence (latest assigned `sequenceNumber`) at the
  start of the call. A follower persists it and calls again with `head + 1` to catch
  up. `fromSequence <= 1` performs a full transfer.
- Consistency and concurrency: compaction is paused for the scan (so files are not
  retired under the cursor), mirroring the existing `RecordScanner` iterator, but
  writers are not blocked. The feed is eventually consistent at the boundary: a key
  modified concurrently during the scan is delivered on a later call. Delivery is
  idempotent (re-applying a put or delete is safe), so repeated or overlapping ranges
  are harmless.
- Cold path: the callback allocates fresh key/value arrays per event and may run
  arbitrary work (for example applying to another engine); it is never on the hot
  path and is documented as such.

## Consequences

Positive:

- A correct, testable building block for replication, incremental backup, and CDC,
  using the existing `sequenceNumber` as the replication cursor - no Aeron dependency,
  no networking, no new on-disk format.
- Reuses the compaction-pause + index-liveness pattern already proven by the live
  iterators; no hot-path or performance-budget impact.

Negative / neutral:

- State-delta (not full-log) semantics: a consumer that needs every intermediate
  version (true CDC of all operations) is not served; that requires a durable ordered
  log and is out of scope.
- Eventually consistent at the scan boundary under concurrent writes; a strongly
  consistent point-in-time cut would require blocking writers for the scan or a
  pinned version (deferred, see the replication plan).
- Each call scans all live data files and tombstones; a streaming / incremental cursor
  that reads only new segments is future work.

## Alternatives Considered

- Durable ordered operation log (every put/delete appended to a replicated journal):
  true full-log CDC and simpler ordering, but a new on-disk structure, extra write
  amplification, and a larger change. Rejected for the first slice; revisit if full
  operation history is required.
- Build directly on Aeron IPC/UDP + SBE for transport now: matches Aeron Archive but
  introduces the Aeron dependency the project avoids and couples the first slice to a
  transport. Deferred to a later replication sprint behind an explicit ADR.
- Block writers for a strongly consistent cut: simpler reasoning but a long write
  stall on large datasets. Rejected in favor of the non-blocking, eventually
  consistent feed with an idempotent, resumable cursor.
