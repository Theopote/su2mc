# Phase 2.3d.1 Wave B — Chunk Scheduling & Locality

Version **0.10.13**. Continues after Wave A persistence finale (`0.10.12`).
Does **not** change default `WAL_GROUP` (still 64). Does **not** change Core `_queue_key` production order.

## Changes

| ID | Change |
| --- | --- |
| H01 | After disk gate frees, `WAIT_OLD_DISK_TASK` re-runs `prepareWorld` when `!worldLoaded` before connect; reference mutations refuse `!worldLoaded` |
| H02 | `finishBatchMetadataAndAck` splits critical `clearCommittedBatch` failure from periodic checkpoint/compact; `checkpointMaintenancePending` / `checkpointMaintenanceError` |
| H03 | `userPaused` + `persistenceBlocked`; `canGenerate = !userPaused && !persistenceBlocked`; disk callbacks clear only persistence block |
| G07 | `ChunkImportScheduler` owns import tickets |
| G08/G15 | Unified `releaseAll` on pause, non-creative park, pairing redirect, stop, batch complete, undo complete |
| G09/G14 | PREPARED recheck pins first waiting chunk; no per-op ticket thrash; prefetch neighbors |
| G10 | `McPerfStats` adds chunk wait checks, ticket request/release, reload, latency, prefetch hits, active max |
| G11 | Keep chunk-major Core `_queue_key`; controlled tests document serpentine as non-production |
| G12/G13 | Sliding window defaults: focus 1 + prefetch 2 (max 3 tickets); prefer already-loaded ops during apply |

## Defaults

| Parameter | Value |
| --- | --- |
| Current focus chunks | 1 |
| Prefetch | 2 |
| Max import tickets | 3 |
| WAL Group default | 64 (unchanged) |
| Tick apply budget | 2 ms (unchanged) |

## Verification

- Core unittest (incl. G11 queue-key controls)
- PanelGameTest: H01/H03/G09/G12/G15 guards + existing persistence suite
- Package JAR/RBZ `0.10.13`
- H04/H05: Real Tick Group 64/128/256 and 100k re-measure — see `docs/phase23d1-wave-b-perf-notes.md`

## Out of scope

- Default WAL_GROUP change
- Production Core serpentine sort
- Phase 2.3d.2 undo crash window
