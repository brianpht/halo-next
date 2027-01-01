# halo-next Replication Feature Plan

Status: In progress (Sprints 0 - 4 delivered; Sprint 5 delivered, one optimization deferred to 5.6)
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

### Sprint 5 - Transport and HA (R5) - DELIVERED (bounded-sender optimization deferred to 5.6)

Goal: replicate across processes / hosts and support failover, reusing the in-process
change feed (R1/R3), follower (R2), and replay-merge loop (R4) across a byte channel.
Deliver both HA models, with shared-nothing streaming as the cost-effective default and
shared-storage fencing as an optional path for deployments that already have shared
storage. Decisions are recorded in ADR-0014 (transport) and ADR-0015 (HA and fencing).

Key idea: the in-process `ChangeConsumer` boundary is the seam to take over the wire.
The source serializes each `onPut` / `onDelete` into a framed message; the follower reads
frames and replays them into its local apply path, so `replayFrom` + `Follower` +
`ReplayMerge` are reused unchanged behind a `ChangeSource` interface.

```mermaid
flowchart LR
    subgraph Primary [Primary - writer]
        ENG1[HaloDB engine]
        SRV[ReplicationServer - TCP]
        ENG1 -->|replayFrom range| SRV
    end
    subgraph Standby [Standby - read replica, own directory]
        CLI[ReplicationClient - AgentRunner]
        ENG2[HaloDB engine - applies delta]
        CUR[(CursorFile)]
        CLI -->|onPut / onDelete| ENG2
        CLI --> CUR
    end
    SRV -->|framed record / tombstone events + END head| CLI
    CLI -->|REPLAY_REQUEST fromSequence| SRV
```

#### Transport (ADR-0014)

- Default: a neutral byte-channel protocol over TCP (`SocketChannel`), reusing the
  existing `RecordFlyweight` / `TombstoneFlyweight` as payloads. No Aeron dependency,
  reliable-ordered delivery matches the sequential cursor, testable on loopback.
- Aeron IPC/UDP + SBE is deferred behind a later ADR (only if UDP / multicast fanout is
  needed); it would introduce the Aeron dependency the project avoids.
- Framing (reliable ordered stream): `[1B type][4B length LE][payload]`.

  | Type | Direction | Payload |
  |------|-----------|---------|
  | `REPLAY_REQUEST` | client -> server | `fromSequence(8B)` |
  | `PUT_EVENT` | server -> client | `RecordFlyweight` bytes (CRC32C already present) |
  | `DELETE_EVENT` | server -> client | `TombstoneFlyweight` bytes |
  | `END` | server -> client | `headSequence(8B)` - the new cursor for this range |
  | `ERROR` | server -> client | `code(4B)` |
  | `KEEPALIVE` | both | empty (liveness / timeout) |

- Backpressure: `replayFrom` pauses the source's compaction for the scan, so the server
  must not block on a slow socket. The server copies events into a bounded Agrona
  `OneToOneRingBuffer` drained by a separate sender thread, so `replayFrom` blocks only
  when the ring is full (a bounded compaction pause). The incremental feed (R3) keeps
  each delta small; the ring buffer absorbs large catch-up backlogs.
- Threading (ADR-0014): blocking thread-per-connection on the server (followers are few,
  and `replayFrom` is a blocking, compaction-pausing scan that would stall a shared NIO
  event loop) plus the client loop as an `AgentRunner` (mirrors `ReplayMerge`).
- Wire security (ADR-0014): TLS / auth is a deployment concern (private network or
  TLS-terminating proxy); the handshake exposes a pluggable `ReplicationAuthenticator`
  (default accept-all with a doc warning) so a deployment can enforce a token or mTLS
  without the library bundling crypto.

#### HA and failover (ADR-0015)

The mark file (ADR-0007) fences a single directory; it cannot elect a primary across
directories. The two models differ in exactly this:

- Case 1 - shared-storage fencing (optional): primary and standby point at the same
  directory on shared storage; only one holds the mark file as active writer, the other
  waits. On primary death the mark file goes stale and the standby reclaims it. This is
  true, coordinator-free fencing (no two active writers on that directory). Trade-off:
  it depends on shared-storage infrastructure (for example EBS multi-attach io2 or EFS),
  which raises AWS cost and is not available on every instance type; and the activity
  timeout must exceed the worst-case pause. Streaming replication is not needed for data
  in this model. halo-next already provides the primitive (`HaloMarkFile`); this sprint
  adds a thin standby-waiter helper and the failover test.
- Case 2 - shared-nothing streaming (default): each node has its own directory and local
  storage; the standby follows the primary over TCP into its own directory. Promotion
  stops the `ReplicationClient` loop and starts accepting application writes directly.
  Because the two directories have independent mark files, the mark file cannot prevent a
  surviving-but-partitioned old primary from also writing (split-brain).
  - Fencing signal without a coordinator: a monotonic `epoch` (generation) stored in
    `META` (v2: append `epoch(19,8)`, `META_VERSION = 2`, backward-compatible read so an
    upgrade needs no dirty replay), bumped on promotion and exchanged in the protocol
    handshake. A node that observes a higher epoch than its own demotes and refuses to act
    as primary. This prevents persistent split-brain (divergence that survives reconnect).
  - Promotion is an explicit minimal `promote()` on the follower handle (stop loop, bump +
    fsync epoch, mark serving); a demoted old primary re-seeds (full re-sync) rather than
    auto-merging a diverged tail. An optional pluggable `Arbiter` (external lease) hook,
    called by `promote()` with a no-op default, lets deployments add partition-safe
    failover without halo-next bundling a coordinator.
  - Documented limit: during a partition, before contact is re-established, a partitioned
    old primary can still accept writes that must later be discarded. Preventing transient
    dual-writes requires the optional `Arbiter` / external lease / STONITH; the epoch alone
    does not.

#### Sub-sprints (R5 is the largest sprint; stage it so each step is independently useful)

| Stage | Theme | Deliverable | Status |
|-------|-------|-------------|--------|
| 5.0 | ADR-0014 (transport) + ADR-0015 (HA and fencing) | both ADRs accepted | DELIVERED |
| 5.1 | `ChangeSource` interface; refactor `Follower` / `ReplayMerge` to it; wire codec (framing + event encode/decode) | `WireProtocolTest` (round-trip + corrupt-frame, jqwik) | DELIVERED |
| 5.2 | `ReplicationServer` (TCP accept, serve `replayFrom` range) | loopback IT | DELIVERED |
| 5.3 | `ReplicationClient` (reconnecting `ChangeSource`); wire into `Follower` / `ReplayMerge` | `RemoteReplicationIT` (two engines over loopback converge; incremental; delete) | DELIVERED |
| 5.4 | Failover: Case 2 `promote()` + `META` epoch (v2) + epoch handshake; `Arbiter` + `ReplicationAuthenticator` hooks | `FailoverIT` (epoch bump persists; arbiter denies; handshake delivers epoch for fencing) | DELIVERED |
| 5.5 | Hardening: liveness read timeout + keepalive, reconnecting client + SO_REUSEADDR server, Case 1 `StandbyWaiter` helper | `ReplicationHardeningIT` (idle drop; reconnect across a server restart), `StandbyWaiterIT` | DELIVERED |
| 5.6 | Optimization: bounded ring-buffer sender (bound the source compaction pause under a slow follower) | benchmark under a throttled follower | DEFERRED |

Deliverables: cross-process replication system test (`RemoteReplicationIT`); failover
test (`FailoverIT`) asserting no two writers are ever active for the shared-storage case
and that the epoch token rejects a superseded old primary for the shared-nothing case;
ADR-0014 and ADR-0015.

Acceptance: a follower in a second process converges and keeps up over TCP; a standby can
be promoted; shared-storage failover never runs two active writers (mark-file fencing);
shared-nothing promotion prevents persistent split-brain via the epoch token, with the
transient-partition limit documented.

Risks: largest and most dependency-sensitive sprint; strictly staged and gated behind
ADR-0014 and ADR-0015. Honest about the fencing boundary: full automatic split-brain
prevention across hosts needs external coordination and is out of scope.

## 6. Testing Strategy

| Layer        | Tests                                                                       |
|--------------|-----------------------------------------------------------------------------|
| Feed (R1)    | `ChangeFeedIT`: full transfer, incremental catch-up, delete propagation, head |
| Follower (R2)| `FollowerIT`: crash mid-apply then converge; cursor round-trip and corruption |
| Incremental (R3) | `IncrementalFeedIT`: delta-sized reads; min/max-sequence skipping        |
| Replay-merge (R4)| `ReplayMergeIT`: bounded lag under load; convergence on quiesce          |
| Transport/HA (R5)| `WireProtocolTest`, `RemoteReplicationIT` (cross-process converge), `FailoverIT` (no two writers; epoch rejects superseded primary) |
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
| Adopting Aeron for transport                  | Unwanted dependency    | ADR-0014: default to a neutral TCP byte-channel; Aeron deferred  |
| Promotion causing two writers (split-brain)   | Data corruption        | Shared-storage: mark-file fencing (ADR-0007). Shared-nothing: `META` epoch rejects a superseded primary; transient-partition limit documented (ADR-0015) |
| Shared-storage infra cost / availability      | Expensive, not portable | Make it optional; shared-nothing streaming is the default path  |
| Slow follower stalls source compaction        | Latency regression     | Bounded ring-buffer sender so `replayFrom` pause is bounded (R5) |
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
- Sprint 5: transport RESOLVED in ADR-0014 (neutral TCP byte-channel, no Aeron by
  default; blocking thread-per-connection server; TLS / auth a deployment concern with a
  pluggable `ReplicationAuthenticator` hook). HA scope RESOLVED in ADR-0015: deliver both
  shared-storage fencing (optional) and shared-nothing streaming (default) with a `META`
  epoch token (v2, backward-compatible read) and an explicit `promote()` plus an optional
  external-fencing `Arbiter` hook; automatic cross-host leader election stays out of scope.
- Sprint 5 remaining (later ADR): automatic divergence reconciliation for a demoted old
  primary (the first cut requires a re-seed); chunking very large catch-up ranges.
