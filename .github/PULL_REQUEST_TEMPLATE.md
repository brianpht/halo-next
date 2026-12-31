<!--
halo-next pull request. Keep it ASCII only: no em-dashes and no emojis (use " - ").
Delete sections that do not apply, but do not delete the checklist.
-->

## Summary

<!-- What does this change do, and why? One or two sentences. -->

## Changes

<!-- Bullet the notable changes (public API, engine behavior, file formats, options). -->

-

## Hot path and performance impact

<!--
Does this touch a hot-path operation (get, put, delete, lookup, append,
encodeRecord, decodeRecord, compactFile, onIndexEntry) or Agent.doWork()?
If yes: confirm zero steady-state allocation and attach JMH before/after numbers
(./gradlew jmh), including tail percentiles (p99 / p99.9 / p99.99). A regression
greater than 10% on any percentile must be rolled back or justified with an ADR.
If no: state "No hot-path impact".
-->

- Hot-path impact:

## Durability and on-disk format

<!--
- Does this change the record / index-entry / tombstone / db-metadata layout?
  If so, a format version bump and an ADR in /docs/decisions are required.
- Does it change the durability contract (syncWrite, flushDataSizeBytes,
  dataSyncLevel / catalogSyncLevel, META clean/dirty gating)? Document it.
-->

- On-disk format change: No / Yes (format version bump + ADR link)
- Durability contract change: No / Yes (describe)

## Testing

<!-- Which of these were added or exercised? Paste the gradle command(s) you ran. -->

- [ ] Unit tests (pure logic, deterministic clocks)
- [ ] Integration tests (real temp dir, open / write / read / reopen, compaction)
- [ ] Property tests (codec round-trip, sequence arithmetic, index invariants)
- [ ] Crash-recovery / replay tests (dirty shutdown, identical reads after reopen)
- [ ] JMH benchmarks (required for hot-path changes)

## Checklist

<!-- All CI gates below must pass with zero errors and zero warnings before merge. -->

- [ ] `./gradlew spotlessApply` (formatting auto-fixed)
- [ ] `./gradlew checkstyleMain checkstyleTest` (zero violations)
- [ ] `./gradlew compileJava` (zero compiler warnings, -Werror)
- [ ] `./gradlew test integrationTest` (all pass)
- [ ] `./gradlew jmh -PquickBench` (no regression > 10% vs baseline; hot-path changes only)
- [ ] Toolchain is JDK 21 LTS
- [ ] Architectural decisions recorded in `/docs/decisions`; no new rules under `/docs/sessions`
- [ ] No em-dashes or emojis in code, Javadoc, or markdown; diagrams use Mermaid
- [ ] Apache 2.0 license and HaloDB / Agrona attribution preserved in `NOTICE`
