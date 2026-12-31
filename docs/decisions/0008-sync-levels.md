# ADR-0008: Tiered File Sync Levels for Durability Control

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

Durability was controlled by a single boolean, `syncWrite`, plus the
`flushDataSizeBytes` threshold. Those options control *when* a file is flushed,
but *what* a flush forced to stable storage was hard-coded and inconsistent:

- `DataFile.flush()` always called `channel.force(false)` (data pages only).
- `IndexFile.flush()` and `TombstoneFile.flush()` always called
  `channel.force(true)` (data pages and file metadata).

There was no way to trade durability for throughput (for example, let data files
stay in the OS page cache for a benchmark window), nor to set a different
durability level for the recovery-critical index/tombstone files than for the bulk
data files. Aeron Archive exposes exactly this control as `file.sync.level`
(0 = page cache, 1 = fsync data, 2 = fsync data + metadata) with a separate
`catalog.file.sync.level` for its metadata.

## Decision

Introduce a `config.SyncLevel` enum - `NONE` (0), `DATA` (1), `METADATA` (2) -
that controls what a flush forces:

- `NONE`: `flush()` forces nothing; writes reach the OS page cache only.
- `DATA`: `flush()` calls `channel.force(false)`.
- `METADATA`: `flush()` calls `channel.force(true)`.

This is the *what*; the existing `syncWrite` / `flushDataSizeBytes` options remain
the *when*. The two are orthogonal: with `SyncLevel.NONE`, `syncWrite` still
determines how often `flush()` is called, but each flush is a no-op. The hard-coded
`force(false)` / `force(true)` calls in `DataFile` / `IndexFile` / `TombstoneFile`
are replaced by `syncLevel.force(channel)`.

Two options select the level per file class:

- `dataSyncLevel` (default `DATA`) for data files.
- `catalogSyncLevel` (default `METADATA`) for the recovery-critical index and
  tombstone files.

Defaults preserve the previous behavior (data -> `force(false)`, index/tombstone
-> `force(true)`) so no existing deployment changes semantics. Making
`catalogSyncLevel` weaker than `dataSyncLevel` is discouraged and documented,
because recovery replays the index/tombstone files to rebuild the off-heap index.

The fixed-size `META` block is deliberately left on an unconditional
`force(true)`. It is the clean-vs-dirty shutdown anchor and is written only at
open / close / roll (never the hot path); keeping it always metadata-durable
preserves correct dirty-shutdown detection independent of the configured levels.

## Consequences

Positive:

- Durability is now a first-class, per-file-class tuning knob, matching the Aeron
  Archive model and the project's "document the durability contract per option"
  rule.
- Enables a zero-fsync benchmark / bulk-load window (`NONE`) and a stronger
  metadata guarantee for recovery data than for bulk data.
- No on-disk format change; no hot-path impact (`get` / `put` / `delete` do not
  force; flushing is governed by `syncWrite` / `flushDataSizeBytes` as before).

Negative / neutral:

- `DataFile.create` / `IndexFile.create` / `TombstoneFile.create` gain a
  `SyncLevel` parameter; all call sites (engine, tests, benchmarks) pass it.
- `SyncLevel.NONE` can lose data that was reported as written if the process's
  host loses power before the OS flushes the page cache. This is the documented
  trade-off and is not the default.

## Alternatives Considered

- Overload `syncWrite` to also mean "force metadata": conflates the independent
  *when* and *what* axes and cannot express `NONE`. Rejected.
- A single global sync level for all files: cannot express the common requirement
  that recovery metadata be more durable than bulk data. Rejected in favor of the
  separate `dataSyncLevel` / `catalogSyncLevel`.
