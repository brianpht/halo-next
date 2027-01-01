> Draft for review. Realizes the HA and failover decision of replication
> Sprint 5 (R5); pairs with ADR-0014 (transport). Not yet implemented.

# ADR-0015: Replication High Availability and Failover Fencing

- Status: Accepted
- Date: 2027-01-01
- Deciders: halo-next

## Context

Sprint 5 adds cross-process replication (ADR-0014) and must define how a standby is
promoted to primary without violating the single-writer invariant (Correctness is the
top project priority). The liveness mark file (ADR-0007) already prevents two engines
from opening the same directory concurrently, but it fences a single directory by its
own heartbeat - it cannot elect a primary across separate directories or hosts.

halo-next deliberately avoids an external coordinator (no Raft / ZooKeeper / etcd), so
automatic cross-host leader election is out of scope. The question is what HA the
project can offer with its own primitives, and where the honest boundary is.

## Decision (proposed)

Deliver two HA models, with shared-nothing streaming as the default and shared-storage
fencing as an optional path.

### Case 1 - shared-storage fencing (optional)

Primary and standby point at the same database directory on shared storage; only one
holds the mark file as the active writer, the other runs a standby-waiter loop that
retries `open`. On primary death the mark file's heartbeat goes stale and the standby
reclaims it and serves. This is true, coordinator-free fencing: a partitioned old
primary that returns finds the mark file owned by the new writer and is rejected, so
there are never two active writers on that directory.

Trade-offs: it depends on shared-storage infrastructure (for example AWS EBS
multi-attach io2 or EFS), which raises cost and is not available on every instance
type; and the activity timeout must exceed the worst-case process pause (GC / IO) to
avoid reclaiming a live-but-paused writer. Streaming replication is not needed for data
in this model. halo-next already has `HaloMarkFile`; this sprint adds only a thin
standby-waiter helper plus the failover test.

### Case 2 - shared-nothing streaming (default)

Each node has its own directory on local storage; the standby follows the primary over
TCP (ADR-0014) into its own directory. Promotion stops the client loop and starts
accepting application writes directly, continuing the sequence-number space. Because the
two directories have independent mark files, the mark file cannot stop a surviving,
partitioned old primary from also writing.

Fencing signal without a coordinator: a monotonic `epoch` (generation) stored in `META`,
bumped on each promotion and exchanged in the replication handshake. A node that sees an
epoch higher than its own demotes and refuses to act as primary. This prevents persistent
split-brain - divergence that survives reconnection.

Documented limit: during a partition, before contact is re-established, a partitioned old
primary can still accept writes that must later be discarded (rolled back to the promoted
node's history). Preventing transient dual-writes requires an external lease / quorum /
STONITH and is out of scope. This keeps halo-next honest: Case 2 prevents persistent, not
transient, split-brain.

On-disk impact: Case 2 adds an `epoch` field to the `META` block. META v1 is 19 bytes
(`crc32c(0,4) version(4,1) open(5,1) sequenceNumber(6,8) ioError(14,1) maxFileSize(15,4)`);
META v2 appends `epoch(19,8)` for a 27-byte block and bumps `META_VERSION` to 2. `epoch`
defaults to 0 (deployments without replication never bump it). To keep upgrades seamless,
the reader accepts both v1 (treating `epoch` as 0) and v2, while the writer always emits
v2; this avoids turning a clean v1 META into a one-time dirty full replay. The CRC32C
already covers the appended field; the record / index-entry / tombstone layouts are
unchanged.

### Promotion (shared-nothing)

Before promotion the standby's engine is already the single writer of its own directory
(it applies replicated put / delete as ordinary engine writes) with a running client loop
and META epoch `E`. Promotion is a small, explicit operation:

1. Stop the client loop (stop pulling from the old primary).
2. Ensure the last applied cursor is persisted (already crash-safe, ADR-0002 / Sprint 2).
3. Bump and fsync `epoch` to `E + 1` in META (the fencing token).
4. Accept application writes directly; the monotonic sequence-number space continues.
5. Optionally start a `ReplicationServer` so downstream replicas can follow the new primary.

When the old primary rejoins, the handshake exchanges epochs; seeing `E + 1 > E` it demotes
(stops accepting writes and becomes a follower). Because its partitioned tail may have
diverged, the first cut chooses safety: the demoted old primary refuses to auto-merge and
requires a re-seed (full re-sync into a fresh directory) rather than silently merging or
losing data. Automatic divergence-point reconciliation is deferred.

Promotion is exposed as an explicit, minimal `promote()` operation on the follower handle
(atomic stop-loop + epoch bump + mark-serving; programmable and testable) rather than an
error-prone manual operator procedure. For deployments that want to also prevent transient
dual-writes during a partition, promotion calls an optional user-supplied `Arbiter`
(external lease, for example an etcd / ZooKeeper / DynamoDB conditional write) before
completing; the default is a no-op. This layers cleanly: `promote()` plus the epoch token
prevents persistent split-brain out of the box, and an injected `Arbiter` adds
partition-safe failover without halo-next bundling a coordinator.

## Consequences

Positive: a real, coordinator-free HA story (Case 1) for shared-storage deployments; a
low-cost, portable HA story (Case 2) for shared-nothing deployments; both preserve
single-writer where the primitives allow, and the limit is documented rather than hidden.

Negative / neutral: Case 1 needs shared-storage infrastructure and a conservative
timeout; Case 2 cannot prevent transient dual-writes during a partition without external
fencing; Case 2 requires a `META` format bump and epoch handshake logic.

## Alternatives Considered

- Rely on mark-file fencing alone for shared-nothing failover: impossible - the mark file
  does not span directories. Rejected.
- Integrate an external coordinator (Raft / ZooKeeper) for leader election: gives true
  automatic failover without split-brain but pulls in a heavy dependency and a consensus
  subsystem, against the project's minimalism. Rejected for this sprint; revisit if a
  deployment demands fully automatic, partition-safe failover.
- No HA (replication for read replicas / backup only): smaller, but leaves promotion
  unspecified and unsafe. Rejected; the epoch token makes promotion safe against
  persistent split-brain at low cost.

## Open Questions (for review)

- (Resolved) `META` epoch field and format bump: confirmed - META v2 appends `epoch(19,8)`,
  `META_VERSION = 2`, backward-compatible read. See the Case 2 on-disk impact.
- (Resolved) Promotion surface: an explicit minimal `promote()` operation plus an optional
  pluggable `Arbiter` (external lease) hook. See Promotion.
- Re-seed vs automatic divergence reconciliation for a demoted old primary: the first cut
  requires a re-seed; automatic rollback-to-common-ancestor is deferred to a later ADR.
