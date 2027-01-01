# halo-next Replication Feature Plan

Status: Proposed (Sprints 0 - 4 delivered; Sprint 5 proposed)
Owner: halo-next
Last updated: 2027-01-01
Source of truth for architectural decisions: `/docs/decisions` (see ADR-0010, ADR-0013)

## 1. Goal

Give halo-next the ability to bring a replica up to date from a source engine and,
eventually, to keep following its live stream - the halo-next analogue of the Aeron
Archive replicate and replay-merge features. The work is staged so each sprint is
independently useful (incremental backup, change-data-capture, local follower sync)
and so the high-risk, dependency-heavy pieces (networking, failover) come last and
behind explicit decisions.

Core constraints preserved throughout:

- Single-writer per directory (enforced by the mark file, ADR-0007).
- No Aeron dependency unless an explicit ADR adopts it (Sprint 5).
- No hot-path (`get` / `put` / `delete`) regression and no change to the record /
  index-entry / tombstone / `META` on-disk layouts without a format bump and ADR.
- Correctness and durability over throughput (project priority order).

## 2. Background and Motivation

Aeron Archive addresses recordings by a linear byte position and offers Replicate
(copy a recording between archives) and Replay Merge (replay then join the live
stream). halo-next has no global byte position but assigns a monotonic
`sequenceNumber` per mutation from its single writer; that sequence is the natural
replication cursor.

The first slice (ADR-0010) uses this cursor for a pull-based change feed
(`replayFrom`). This plan extends it toward streaming delivery, live merge, and an
optional network transport.

### Non-goals (whole feature, unless an ADR changes them)

- Multi-writer / active-active replication. halo-next stays single-writer; replicas
  are read-only followers.
- Synchronous / quorum replication. Followers are asynchronous and eventually
  consistent.
- A full operation log (every intermediate version). The feed is a state delta;
  full-history CDC is a separate, larger effort (see Sprint 2 open question).

## 3. Design Overview

### 3.1 Roles and flow

```mermaid
flowchart LR
    subgraph Source [Source engine - single writer]
        SEQ[sequenceNumber cursor]
        FEED[replayFrom from, consumer]
    end
    subgraph Follower [Follower engine - read-only replica]
        APPLY[apply onPut / onDelete]
        CUR[(persisted cursor)]
    end
    FEED -->|put and delete delta| APPLY
    APPLY --> CUR
    CUR -->|resume at head + 1| FEED
```

### 3.2 Cursor and consistency model

- Cursor = source `sequenceNumber`. `replayFrom(fromSequence, consumer)` returns the
  source head sequence; the follower persists it and resumes with `head + 1`.
- Delivery is idempotent (re-applying a put or delete is safe), so overlapping or
  repeated ranges are harmless; this makes crash-restart of a follower trivial.
- Consistency is eventual: a key changed during a scan is delivered on a later call.
  A strongly consistent point-in-time cut is explicitly out of scope for the pull
  feed and is addressed, if needed, by pinned-version snapshots (ADR-0006 direction).

### 3.3 Format and transport posture

- Sprints 1 - 4 add no on-disk format and no transport dependency; they operate on the
  existing data, index, and tombstone files and the in-process API.
- Sprint 5 decides transport. Two candidates: (a) file/segment shipping over any byte
  channel using the existing flyweight formats; (b) Aeron IPC/UDP + SBE to mirror
  Aeron Archive replication. Option (b) introduces the Aeron dependency and is gated
  behind an ADR.

## 4. Milestones

| Milestone | Theme                                   | Sprints | Exit criteria                                         |
|-----------|-----------------------------------------|---------|-------------------------------------------------------|
| R0        | Design and cursor model                 | 0       | ADR-0010 accepted; cursor semantics fixed             |
| R1        | Pull change feed                        | 1       | `replayFrom` delivered with tests                     |
| R2        | Resumable follower and cursor durability| 2       | Follower helper + persisted cursor; crash-safe resume |
| R3        | Streaming / incremental cursor          | 3       | Delivers only new segments since cursor; no full scan |
| R4        | Replay-merge (catch up then follow live)| 4       | Follower converges then tracks live within a bound    |
| R5        | Transport and HA (proposed)             | 5       | Networked replication + failover behind an ADR        |

## 5. Sprints

Each sprint ends with: spotless + checkstyle + `-Werror` clean, unit and integration
tests green, and a JMH quickBench run within the ADR-0003 budget. Any format, API, or
dependency decision is recorded as an ADR under `/docs/decisions`.

### Sprint 0 - Design and cursor model (R0) - DELIVERED

Goal: fix the replication cursor and consistency contract.

- Choose `sequenceNumber` as the cursor; define the state-delta semantics (latest
  live value per key; delete for keys removed and not re-added).
- Define idempotent, resumable delivery and the eventual-consistency boundary.
- Decide the no-Aeron, no-format posture for the early sprints.
- Write ADR-0010.

Deliverables: ADR-0010 accepted.

Acceptance: cursor and consistency model reviewed; no on-disk or dependency change.

### Sprint 1 - Pull change feed (R1) - DELIVERED

Goal: a correct, in-process change feed.

- `core.ChangeConsumer` (`onPut`, `onDelete`) - cold-path callback.
- `HaloEngine.replayFrom(fromSequence, consumer)` and a `HaloDB` facade method:
  - scan live data files, emit the index-live version of each key with sequence
    `>= fromSequence`;
  - scan tombstones, emit a delete for each key `>= fromSequence` currently absent;
  - pause compaction for the scan (reuse the `RecordScanner` pattern); do not block
    writers; return the source head sequence.

Deliverables: `ChangeFeedIT` (full transfer converges a replica; incremental
catch-up; delete-after-sync propagates; head reflects assigned sequences).

Acceptance: a replica fed from a source matches it exactly; quickBench within budget.

### Sprint 2 - Resumable follower and cursor durability (R2) - DELIVERED

Goal: make following crash-safe and ergonomic.

- A `Follower` helper (`api.Follower`) that wraps a target `HaloDB`, applies the
  delta, and persists the last applied cursor (a tiny CRC-checked `api.CursorFile`
  written atomically via temp-file-plus-rename next to the replica).
- On follower restart, resume from the persisted cursor; rely on idempotent delivery
  so a partially applied range is safe to re-apply.
- Convenience `HaloDB.replicateTo(target, cursorFile)` that reads the cursor, calls
  `replayFrom`, applies onto the target, and writes the new cursor atomically.

Deliverables: `FollowerIT` (incremental catch-up with persisted cursor; cursor
survives a follower restart; crash mid-apply re-applies idempotently and converges;
the `replicateTo` convenience keeps the replica caught up) and `CursorFileTest`
(round-trip, zero/any cursor, truncation and CRC-corruption fall back to a full
transfer).

Acceptance: follower converges after a crash at any point; no duplicate-apply
divergence; hot path untouched (quickBench within the ADR-0003 budget).

Risks: cursor/file atomicity - mitigated with the write-temp-then-rename,
CRC-gated pattern used by `META`.

### Sprint 3 - Streaming / incremental cursor (R3) - DELIVERED

Goal: avoid re-scanning everything on each call.

- Track, per data and tombstone file, the maximum sequence number it covers in an
  in-memory `fileMaxSequence` index (keyed by the global file id), rebuilt on open
  from the recovered off-heap index and the tombstone replay. No on-disk format
  change (ADR-0013).
- `replayFrom` skips any immutable file whose max sequence `< fromSequence`, reading
  only files that can contain new records; the mutable current write, compaction, and
  tombstone files are always scanned.
- Push mode (a source-side cursor that yields new records as files roll) is deferred
  to Sprint 4 (replay-merge), where it bounds follower lag.

Deliverables: `IncrementalFeedIT` - a tiny delta on a multi-file dataset scans only
the relevant file(s) (asserted via the count of files scanned), skipping preserves
convergence (including deletes), and the optimization survives a reopen. ADR-0013.

Acceptance: a tiny delta on a large dataset reads only the relevant files; full
suite green; quickBench within the ADR-0003 budget (no hot-path regression).

Dependencies: builds on the change feed (ADR-0010). Implemented without a catalog
format bump; the min/max-sequence-in-descriptor option (format bump + ADR) was
considered and rejected in ADR-0013 in favor of the format-free in-memory index.

### Sprint 4 - Replay-merge: catch up then follow live (R4) - DELIVERED

Goal: a follower that converges and then tracks the live stream within a bound.

- `api.ReplayMerge`: a background follower loop (Agrona `Agent` + `AgentRunner` +
  `SleepingMillisIdleStrategy`) that measures the source head
  (`HaloDB.headSequenceNumber`) and, whenever the replica is behind, pulls and applies
  the incremental delta through a `Follower`, advancing the durable cursor (the
  halo-next analogue of replay-merge).
- Rate-limiting: the idle strategy sleeps for a configurable interval when caught up,
  bounding the IO the loop imposes on the source and follower; delivery is idempotent
  so stop/resume is safe.
- Lag metric: `lag()` / `sourceHead()` / `cursor()` / `isCaughtUp()` expose the
  source-head-minus-applied-cursor lag as eventually-consistent monitoring snapshots.

Deliverables: `ReplayMergeIT` (catches up from a backlog; follows continuous writes -
new keys, overwrites, deletes - and converges byte-for-value on quiesce with zero lag;
resumes from the persisted cursor after a loop restart).

Acceptance: under steady writes, the follower tracks the live stream and converges to
the source's live state on quiesce; quickBench within the ADR-0003 budget.

### Sprint 5 - Transport and HA (R5) - PROPOSED

Goal: replicate across processes / hosts and support failover.

- Transport decision ADR: file/segment shipping over a byte channel vs Aeron
  IPC/UDP + SBE (which introduces the Aeron dependency). Evaluate against the
  project's no-Aeron-by-default stance.
- A source-side server that serves `replayFrom` ranges and a follower client that
  consumes them over the chosen transport, reusing the flyweight record formats.
- Failover: promote a follower to writer only after fencing the old writer via the
  mark file (ADR-0007), preserving single-writer.

Deliverables: cross-process replication system test; failover test that asserts no
two writers are ever active (mark-file fencing).

Acceptance: a follower on a second process converges and can be promoted safely;
split-brain is prevented by mark-file fencing.

Risks: largest and most dependency-sensitive sprint; strictly gated behind the
transport ADR and the single-writer fencing guarantee.

## 6. Testing Strategy

| Layer        | Tests                                                                       |
|--------------|-----------------------------------------------------------------------------|
| Feed (R1)    | `ChangeFeedIT`: full transfer, incremental catch-up, delete propagation, head |
| Follower (R2)| `FollowerIT`: crash mid-apply then converge; cursor round-trip and corruption |
| Incremental (R3) | `IncrementalFeedIT`: delta-sized reads; min/max-sequence skipping        |
| Replay-merge (R4)| `ReplayMergeIT`: bounded lag under load; convergence on quiesce          |
| Transport/HA (R5)| cross-process convergence; failover with mark-file fencing (no split-brain)|
| Regression   | existing crash-recovery, compaction, mark-file, catalog suites               |
| Performance  | `jmh -PquickBench`: hot path within ADR-0003 budget every sprint             |

Property and crash tests follow the project rules: deterministic clocks, real temp
directories, identical reads after reopen, idempotent re-apply.

## 7. Risks and Mitigations

| Risk                                          | Impact                 | Mitigation                                                        |
|-----------------------------------------------|------------------------|-------------------------------------------------------------------|
| Full-scan cost per feed call                  | Slow sync on big data  | Sprint 3 incremental cursor (min/max sequence skip)              |
| Eventual-consistency boundary confuses users  | Wrong expectations     | Document state-delta semantics; idempotent resumable cursor      |
| Follower double-apply after crash             | Divergence             | Idempotent delivery; persisted CRC-gated cursor (Sprint 2)       |
| Adopting Aeron for transport                  | Unwanted dependency    | Gate behind Sprint 5 ADR; offer a file-shipping alternative      |
| Promotion causing two writers (split-brain)   | Data corruption        | Mark-file fencing (ADR-0007) before promotion                    |
| Replication saturating IO                     | Latency regression     | Rate-limit the follower loop (as compaction is rate-limited)     |

## 8. Definition of Done (per sprint)

- spotless + checkstyle + `compileJava` (-Werror) clean; zero warnings.
- Unit and integration tests green; new behavior covered by tests that fail without
  the change; crash/idempotency covered where relevant.
- `jmh -PquickBench` within the ADR-0003 budget.
- API, format, or dependency decisions recorded as an ADR under `/docs/decisions`.
- Single-writer and no-hot-path-regression invariants preserved.
- ASCII only; no em-dashes or emojis; diagrams in Mermaid.

## 9. Open Questions

- Full operation log vs state delta: is there a consumer that needs every
  intermediate version (true CDC), justifying a durable replicated journal?
- Should the replication cursor be exposed as a first-class, persisted engine value
  (next to `META`) rather than returned per call?
- Sprint 3: RESOLVED (ADR-0013). Per-file max sequence is an in-memory index rebuilt
  on open, not a catalog-descriptor field; no format bump or sidecar was needed.
- Sprint 5: adopt Aeron for transport (mirrors Aeron Archive, adds a dependency) or
  ship segments over a neutral byte channel to stay Agrona-only?
