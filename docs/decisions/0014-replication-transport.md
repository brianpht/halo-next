> Draft for review. Realizes the transport decision of replication Sprint 5
> (R5); pairs with ADR-0015 (HA and failover). Not yet implemented.

# ADR-0014: Replication Transport

- Status: Accepted
- Date: 2027-01-01
- Deciders: halo-next

## Context

Replication Sprints 1 - 4 deliver an in-process change feed (`replayFrom` +
`ChangeConsumer`, made incremental in ADR-0013), a crash-safe resumable `Follower`,
and a background `ReplayMerge` loop - all within a single JVM. Sprint 5 takes this
across processes and hosts: a standby in a second process must follow a primary and
converge.

The plan (replication-feature-plan.md, section 3.3) names two transport candidates:
a neutral byte channel reusing the existing flyweight formats, or Aeron IPC/UDP + SBE
(which mirrors Aeron Archive but introduces the Aeron dependency the project
deliberately avoids). The single writer assigns a monotonic `sequenceNumber`, and the
feed is already a resumable, idempotent, sequential-cursor stream, so the transport
needs ordered reliable delivery rather than datagram fan-out.

## Decision (proposed)

Use a neutral byte-channel protocol over TCP (`java.nio.channels.SocketChannel`),
reusing the existing on-disk flyweights as the wire payload. No Aeron dependency.

- Seam: the in-process `ChangeConsumer` boundary. The server turns each `onPut` /
  `onDelete` from `replayFrom` into a framed message; the client replays frames into
  its local apply path. `Follower` and `ReplayMerge` are reused unchanged behind a new
  `ChangeSource` interface (`LocalChangeSource` wraps a `HaloDB`; `RemoteChangeSource`
  wraps the client).
- Framing over the reliable ordered stream: `[1B type][4B length LE][payload]`.
  - `REPLAY_REQUEST{fromSequence:8}` client to server.
  - `PUT_EVENT` = `RecordFlyweight` bytes (header + key + value), CRC32C already present.
  - `DELETE_EVENT` = `TombstoneFlyweight` bytes (header + key).
  - `END{headSequence:8}` server to client - the new cursor for the range.
  - `ERROR{code:4}` and `KEEPALIVE{}` for failures and liveness.
- Backpressure and liveness: the shipped server writes events directly on the handler
  thread (zero per-event allocation) and relies on an idle read timeout to drop a silent
  or dead connection; the reconnecting client re-handshakes after any drop. Because the
  incremental feed (R3) keeps each delta small, the direct-write compaction pause is
  proportional to the delta in the common case. A bounded decoupling (a sender thread
  draining a bounded buffer) would bound the pause even under a persistently slow follower;
  it is deferred to stage 5.6 because a fixed-slot ring buffer caps the record size and a
  byte[] frame queue adds per-event allocation, so the zero-allocation direct path is
  preferred until a throttled-follower benchmark justifies the change.
- Threading: blocking thread-per-connection on the server (followers are few), because
  `replayFrom` is a blocking, IO-bound call that pauses the source's compaction - running
  it on a shared NIO event loop would stall every connection during a scan and force the
  scan onto worker threads anyway. The client loop is an `AgentRunner` mirroring
  `ReplayMerge`. Revisit a NIO reactor only if fan-out to many replicas grows large.
- Security: transport security (TLS) and authentication are a deployment concern (for
  example a TLS-terminating sidecar, a private network, or an SSH tunnel). halo-next
  bundles no crypto. The handshake exposes a pluggable `ReplicationAuthenticator`
  (a user functional interface returning accept / reject) so a deployment can enforce a
  token or mTLS identity without the library rolling its own auth; the default accepts
  all with a prominent doc warning to run over a private network or TLS proxy.

## Consequences

Positive: no new dependency; reuses the flyweights and their CRC32C; reliable ordered
TCP matches the sequential idempotent cursor; testable on loopback; the cross-process
follower is the same `ReplayMerge` loop with a remote `ChangeSource`.

Negative / neutral: TCP only (no UDP multicast fan-out to many replicas); a very slow
client still bounds throughput (mitigated by the ring buffer, not unbounded pause); TLS
/ auth pushed to deployment in the first cut.

## Alternatives Considered

- Aeron IPC/UDP + SBE: mirrors Aeron Archive and offers multicast, but adds the Aeron
  dependency the project avoids and couples replication to a transport. Deferred behind
  a future ADR if fan-out to many replicas is ever required.
- Shipping raw segment files (data / index) wholesale: simpler to stream but transfers
  stale data and does not reuse the incremental, index-live feed. Rejected in favor of
  the event stream.

## Open Questions (for review)

- Chunking very large catch-up ranges vs relying on the bounded ring buffer alone.
- (Resolved) Server threading: blocking thread-per-connection, see Decision.
- (Resolved) Auth: deployment concern plus a pluggable `ReplicationAuthenticator` hook,
  see Decision.
