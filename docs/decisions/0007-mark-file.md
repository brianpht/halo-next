# ADR-0007: Liveness Mark File to Enforce Single-Writer Per Directory

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

halo-next is single-writer / multi-reader: all mutations are serialized by one
writer that owns the current data / index / tombstone files. Nothing on disk
prevented two engine instances (in the same JVM or different processes) from
opening the same database directory concurrently. Two live writers in one
directory corrupt the append streams and the sequence-number space - a
correctness failure by the project priority order (Correctness > Durability > ...).

The existing `META` `open` flag detects a *dirty shutdown* (previous run did not
close cleanly) but cannot distinguish "a crashed run" from "a run that is still
alive right now", so it cannot reject a concurrent open.

Aeron Archive solves the same problem with a memory-mapped mark file carrying a
version and a heartbeat timestamp that the owning service refreshes each duty
cycle; a second start that observes a still-advancing timestamp fails fast. Agrona
ships the reusable `org.agrona.MarkFile` primitive used by that implementation.

## Decision

Add a liveness mark file, wrapped by `core.HaloMarkFile` over `org.agrona.MarkFile`.

- Layout: a small (4 KiB) memory-mapped file with an `int` version field at offset
  0 and a `long` heartbeat timestamp at offset 8.
- Location: a dedicated `mark/` subdirectory of the database directory. This is
  required because `MarkFile` reclaims a stale instance by deleting and recreating
  its parent directory; it must never be pointed at the database directory itself.
- Open: `HaloEngine.open` constructs the mark file before `recover()`, so a
  conflicting open fails fast before touching data. If an existing mark file's
  heartbeat is younger than `markFileTimeoutMs`, Agrona throws
  `IllegalStateException("active mark file detected")`; a stale file (crashed or
  cleanly closed) is reclaimed. A version mismatch is rejected.
- Heartbeat: a dedicated Agrona `Agent` + `AgentRunner` on a `SleepingMillisIdle`
  loop refreshes the timestamp (`timestampRelease`) every `markFileTimeoutMs / 10`.
  It is a separate loop from compaction so protection holds even when compaction is
  disabled. This is a cold / admin path, so a background thread, a clock read per
  loop, and memory mapping are all acceptable; the hot-path zero-allocation and
  no-OS-clock rules do not apply.
- Clean close: the timestamp is set stale (`0`) and the file unmapped, so an
  immediate, legitimate reopen is not blocked.
- Options: `markFileEnabled` (default `true`) and `markFileTimeoutMs` (default
  `10_000`). Disabling is intended only for in-process crash-recovery simulations
  that deliberately abandon an engine and reopen the same directory.

Clock: `SystemEpochClock` (an Agrona `EpochClock`) is injected into `HaloMarkFile`.

## Consequences

Positive:

- A second concurrent open of a live directory is rejected deterministically,
  enforcing the single-writer invariant across threads and processes.
- Reuses the battle-tested Agrona `MarkFile` liveness/heartbeat machinery and
  mirrors the Aeron Archive mark file design.
- No change to the data / index / tombstone / `META` on-disk formats; the mark file
  lives in its own subdirectory and no format version is bumped.

Negative / neutral:

- Adds one background heartbeat thread per open engine (cold path; stopped on
  `close`). No hot-path impact: `get` / `put` / `delete` never touch the mark file.
- In-process crash-recovery tests that abandon an engine and reopen the same
  directory must set `markFileEnabled(false)`, because the abandoned heartbeat
  thread keeps the file "active". Real process crashes stop the heartbeat, so the
  file goes stale after the timeout and a later reopen succeeds.

## Alternatives Considered

- Extend the `META` block with a heartbeat timestamp: would bump the on-disk format
  version and reimplement, by hand, the liveness and atomic-activation logic that
  Agrona `MarkFile` already provides. Rejected as more code and more risk for no
  additional benefit.
- OS advisory file lock (`FileChannel.tryLock`): process-scoped and not reliable
  across all platforms / network filesystems, and gives no heartbeat/age signal.
  Rejected in favor of the timestamp-based approach.
