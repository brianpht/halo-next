> Draft for review. Realizes the transport decision of replication Sprint 5
> (R5); pairs with ADR-0015 (HA and failover). Not yet implemented.

# ADR-0014: Replication Transport

- Status: Proposed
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
- Backpressure: the server copies events into a bounded Agrona `OneToOneRingBuffer`
  drained by a dedicated sender thread, so `replayFrom` (which pauses the source's
  compaction) blocks only when the ring is full - a bounded compaction pause rather
  than one that tracks a slow client.
- Threading (proposed, open): blocking thread-per-connection on the server (followers
  are few); the client loop is an `AgentRunner` mirroring `ReplayMerge`.
- Security (proposed, open): transport security (TLS) and authentication are a
  deployment concern (for example a TLS-terminating sidecar); the protocol leaves a
  handshake hook but does not mandate an in-protocol auth token in the first cut.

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

- Server threading: blocking thread-per-connection vs a single Agrona NIO selector Agent.
- In-protocol auth token now, or keep TLS / auth purely a deployment concern.
- Chunking very large catch-up ranges vs relying on the bounded ring buffer alone.
