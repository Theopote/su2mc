# Phase 2.3d.1 Wave B — Chunk Scheduling & Locality

Version **0.10.13**. Continues after Wave A persistence finale (`0.10.12`).
Does **not** change default `WAL_GROUP` (still 64). Does **not** change Core `_queue_key` production order.

## Changes

| ID | Change |
| --- | --- |
| H01 | After disk gate frees, `WAIT_OLD_DISK_TASK` re-runs `prepareWorld` when `!worldLoaded` before connect |
| H02/I04 | Critical clear vs checkpoint maintenance; tick `retryCheckpointMaintenance` |
| H03/I01 | `userPaused` / `persistenceBlocked` + typed `PersistenceBlockReason`; `togglePause` resumes or retries |
| I05 | `prepareWorld` clears only `ARCHIVE_GATE` blocks; keeps structural / WAL recovery blocks |
| I06 | `CHUNK_LOAD` retry clears scheduler failed flag and re-requests |
| G07/I03 | `ChunkImportScheduler` demand-priority `syncWindow` (no LRU eviction of remaining-op chunks) |
| G08/G15 | Unified `releaseAll` on pause, park, pairing redirect, stop, batch/undo complete |
| G09/G14/I02 | Fixed PREPARED focus + **active** prefetch while generating current chunk |
| G10/I07 | Load latency vs ticket hold latency; wait tick ≤1/tick; prefetch hit once; active max on request/release |
| G11 | Keep chunk-major Core `_queue_key`; serpentine control tests only |
| G12 | Defaults: focus 1 + prefetch 2 (max 3 tickets) |
| I08 | Multi-chunk advance / distant no-thrash / mid-prefetch release / pause+typed retry GameTests; McPerfBaseline timeouts report `userPaused` / `persistenceBlocked` / reason |
| I09–I11 | `SU2MC_MC_PERF=1` runs Experiment A (prefetch 0–3) + B (Group 64/128/256 on A2) via `replaceChunkImportsForTest` / `setWalGroupForTest` |
| I12 | Production defaults remain focus=1, prefetch=2, maxTickets=3, WAL_GROUP=64 |

## Defaults (I12)

| Parameter | Value |
| --- | --- |
| Current focus chunks | 1 |
| Prefetch | 2 |
| Max import tickets | 3 |
| WAL Group default | 64 |
| Tick apply budget | 2 ms |

## Verification (wrap-up)

- Core unittest green (incl. G11) — 194 tests
- `runPanelGameTest` green (H01/H03/G09/G12/G15/I01/I08 + persistence)
- `tools/package.py` + `check_package.py` for `0.10.13`
- Perf matrix / I12: [`docs/phase23d1-wave-b-perf-notes.md`](phase23d1-wave-b-perf-notes.md)

## Out of scope

- User panel scheduler settings
- Production Core serpentine sort
- Phase 2.3d.2 undo crash window
