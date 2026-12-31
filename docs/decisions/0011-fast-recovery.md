# ADR-0011: Fast Recovery from an Index Checkpoint

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

On open, the engine rebuilt the off-heap index by replaying every index file and
then every tombstone file (`HaloEngine.fullReplay`). Replay reads all index
entries - including every superseded version of a key - and de-duplicates them by
sequence number, then applies a second pass over tombstones. For a large dataset
(the `release` tier targets 500M keys) this open-time work is proportional to the
total number of writes ever made, not to the number of live keys, so reopen time
grows with history even when the live set is small.

ADR-0009 added a persistent per-file `Catalog` and explicitly deferred using it to
accelerate recovery, noting that true fast recovery "requires persisting enough
index state to reconstruct the off-heap index". This ADR delivers that, while
keeping index replay as the authoritative fallback so correctness never depends on
the checkpoint.

Constraints: no hot-path (`get` / `put` / `delete`) impact; no change to the
record / index-entry / tombstone / `META` layouts; a dirty shutdown or any
inconsistency must fall back to the authoritative replay; correctness and
durability over reopen speed.

## Decision

Write an index checkpoint on clean close and consume it on the next clean open.

- Structure: a new `INDEX.checkpoint` file with its own `CHECKPOINT_VERSION`,
  little-endian, written by `core.IndexCheckpoint`. A 24-byte CRC-gated header
  (version, entry count, max sequence) is followed by CRC-framed chunks; each chunk
  is an independently checksummed batch of `{ keyLen, fileId, valueOffset,
  valueSize, sequence, key }` entries. The checkpoint captures only the live
  version of each key, so loading needs no per-key de-duplication and no tombstone
  pass.
- Write path: `HaloEngine.close` serializes the off-heap index via an
  allocation-free `OffHeapIndex.forEach` visitor into fixed-capacity chunks, then
  fsyncs, then writes the clean `META`. The write is best-effort: any failure
  deletes the partial file, and the next open simply falls back to replay. Gated by
  `HaloDBOptions.indexCheckpointEnabled` (default on).
- Read path: on open, if `META` indicates a clean shutdown and the option is on,
  `tryFastRecover` opens the data files, loads the checkpoint into the index
  (validating every header, chunk CRC, and the final entry count, and rejecting any
  entry that references a data file not present), and restores per-file stale
  accounting from the catalog (authoritative after a clean close). Index and
  tombstone replay are skipped. Any mismatch clears the partially loaded index and
  falls back to `fullReplay`.
- Consume on open: the checkpoint is deleted once the engine is open and mutable
  (it no longer describes the live state), and a fresh one is written on the next
  clean close. A dirty reopen never trusts it (clean/dirty gated by `META`).
- Verification uses the catalog: the loader cross-checks that every referenced file
  id is an open data file; stale accounting is reconstructed from catalog
  descriptors rather than recomputed by replay.

This supersedes two deferral notes in ADR-0009: fast recovery is no longer deferred,
and snapshots now copy the `CATALOG` file (part of the same catalog tooling change);
a snapshot opened fresh still reconciles its catalog from replay, so no inconsistency
is possible.

## Consequences

Positive:

- Reopen after a clean shutdown scales with the live key count (one sequential
  checkpoint read) instead of the full write history (all index files plus a
  tombstone pass). The decisive test deletes every index and tombstone file after a
  clean close and still recovers, proving the index is rebuilt from the checkpoint
  alone.
- No hot-path or performance-budget impact: the checkpoint is written only at close
  and read only at open. quickBench stays within the ADR-0003 budget (put ~3.3 us,
  get ~0.9 us, index lookup ~130 ns).
- No change to the record / index-entry / tombstone / `META` layouts; the checkpoint
  is an additive structure with its own version.

Negative / neutral:

- Clean close does extra work proportional to the live index size (serialize + one
  fsync) and writes one additional file. Disable via
  `setIndexCheckpointEnabled(false)` to trade reopen speed for a cheaper close.
- The checkpoint is authoritative only for a clean shutdown. After a crash it is
  absent or ignored and recovery takes the full-replay path, so there is no reopen
  speedup after a crash. This is deliberate: replay remains the single source of
  truth for correctness.

## Alternatives Considered

- Persist per-file index digests and replay only changed files: finer-grained but
  needs per-file checkpoint bookkeeping and partial-replay logic. A single
  whole-index checkpoint is simpler to reason about and already removes the
  dominant cost; per-file digests can be revisited if incremental reopen is needed.
- Make the catalog authoritative and skip replay entirely: rejected. The catalog
  records per-file totals, not per-key locations, so it cannot rebuild the index by
  itself; and trusting it after a crash would make correctness depend on a
  non-authoritative structure.
- Memory-map the checkpoint and load lazily: unnecessary. Recovery needs every live
  entry in the off-heap index immediately, so a single sequential read is both
  simplest and cache-friendly.
