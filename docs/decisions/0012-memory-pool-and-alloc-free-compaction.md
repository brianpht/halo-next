# ADR-0012: Memory-Pool Index Strategy and Allocation-Free Compaction

- Status: Accepted
- Date: 2026-12-31
- Deciders: halo-next

## Context

Two optimizations were deferred during the port (see
docs/plan/halo-next-port-plan.md, Sprints 2 and 5):

1. The off-heap index allocated a right-sized native block per key
   (`ChainedIndexSegment`). For a uniform-key workload this fragments native
   memory and makes per-entry memory non-deterministic. HaloDB offered a
   fixed-slot memory pool (`SegmentWithMemoryPool`) for exactly this case.
2. The background compaction path allocated a key array and a value array per
   migrated record, then re-encoded the record. These heap allocations run on the
   compaction agent, outside the foreground hot path, but still add GC pressure
   proportional to the volume of live data rewritten.

Constraints: no change to the record / index-entry / tombstone / `META` layouts;
no foreground hot-path (`get` / `put` / `delete`) regression; correctness and
durability unchanged; compaction stays a rate-limited background activity.

## Decision

Deliver both optimizations.

- Index strategy split: the per-segment logic (bucket table, chaining, spin lock,
  lookup / mutation) moves to `AbstractIndexSegment`, which delegates entry
  backing-memory to a subclass. `ChainedIndexSegment` keeps the default
  malloc-per-entry behaviour (any key length in [1, 255]).
  `MemoryPoolIndexSegment` carves fixed-size slots out of preallocated native
  chunks and recycles freed slots through an intrusive free list threaded on the
  entry's `next` field, so allocation and free are themselves allocation-free.
  Selected with `HaloDBOptions.useMemoryPool` plus a `fixedKeySize` that bounds
  every key. Off by default.
- Allocation-free compaction: the record bytes are already in a direct buffer
  during iteration, so compaction (a) looks up and relocates a record through new
  direct-buffer-region index methods (`OffHeapIndex.get` / `replace` over a
  `DirectBuffer` offset, with a matching `Hashing64.hash` over a buffer region)
  and (b) copies the record verbatim into the compaction file
  (`DataFile.appendRawRecord`) and writes its index entry from the buffer
  (`IndexFile.write` over a buffer region). No key or value array is materialized,
  and the already-valid CRC is preserved by the verbatim copy.

## Consequences

Positive:

- Memory pool gives predictable per-entry memory and zero fragmentation for
  uniform-key workloads; chunks are reused on `clear` and dropped on `close`.
- Compaction no longer allocates per migrated record. A thread-allocation test
  (`CompactionAllocationIT`) confirms a full compaction pass allocates far less
  than the two-arrays-per-record baseline would, and the cost scales with file
  count rather than record count.
- No on-disk format change: the memory pool is purely an in-memory index layout,
  and verbatim record copy keeps bytes identical. quickBench stays within the
  ADR-0003 budget (get ~0.6 us, put ~2.5 us, index lookup ~115 ns), and the
  default chained strategy is unchanged.

Negative / neutral:

- The memory pool requires every key to fit in `fixedKeySize`; a longer key is
  rejected. It is therefore opt-in and only appropriate for uniform-key
  workloads.
- `put` on a brand-new key now dispatches through one virtual
  `allocateEntry` call (two implementations). This is off the steady-state
  overwrite / lookup path and is not measurable in quickBench.
- Compaction now depends on the iteration buffer being direct (off-heap), which
  it already is (`FileChannels.readAll`).

## Alternatives Considered

- Keep a single segment class and branch internally on a pool flag: rejected. The
  allocation hook differs per strategy; a subclass keeps the hot lookup path free
  of per-call strategy branches and keeps the proven chained logic untouched.
- Store the free list in an on-heap structure: rejected. An intrusive free list
  in the slot's own `next` field keeps slot recycling allocation-free, matching
  the project's zero-allocation rules.
- Decode each migrated record and re-encode it (status quo): rejected. The source
  bytes are a valid, checksummed record, so a verbatim buffer-to-buffer copy is
  both allocation-free and cheaper, with no re-checksum.
