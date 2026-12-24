# Phase 2.3d.1 Wave B — Chunk Scheduling & Locality

Version **0.10.14** (J01–J10 final wrap-up). Continues after Wave A persistence finale (`0.10.12`) and Wave B `0.10.13`.
Does **not** change default `WAL_GROUP` (still 64). Does **not** change Core `_queue_key` production order.

## Changes

| ID | Change |
| --- | --- |
| H01 | After disk gate frees, `WAIT_OLD_DISK_TASK` re-runs `prepareWorld` when `!worldLoaded` before connect |
| H02/I04/J03 | Critical clear vs checkpoint maintenance; async `writeOwnedCheckpoint` retry + backoff |
| H03/I01 | `userPaused` / `persistenceBlocked` + typed `PersistenceBlockReason`; `togglePause` resumes or retries |
| I05 | `prepareWorld` clears only `ARCHIVE_GATE` blocks; keeps structural / WAL recovery blocks |
| I06 | `CHUNK_LOAD` retry clears scheduler failed flag and re-requests |
| J01 | Protect set ≠ full remaining WAITING; ahead prefetch admitted into `desiredWindow` |
| J02 | Chunk-change-driven window + WAITING/PREPARED index (no per-op full Batch rescan) |
| J04 | `METADATA_CLEAR` success clears only that block |
| J05 | `blockWalRecovery` uses `STRUCTURAL` |
| G07/I03 | `ChunkImportScheduler` demand-priority `syncWindow` |
| G08/G15 | Unified `releaseAll` on pause, park, pairing redirect, stop, batch/undo complete |
| G09/G14/I02 | Fixed PREPARED focus + **active** prefetch while generating current chunk |
| G10/I07/J07 | Load vs hold latency; wait tick deduped by SyncBridge tick seq; prefetch hit once |
| G11 | Keep chunk-major Core `_queue_key`; serpentine control tests only |
| G12/I12 | Defaults: focus 1 + prefetch 2 (max 3 tickets) — **provisional** |
| J06 | Exact held-set GameTests (A0–A3 cold windows) |
| J08–J10 | Cold 10k A / Real Tick Group B / 100k D harness |

## Defaults (I12 / J10 — provisional)

| Parameter | Value |
| --- | --- |
| Current focus chunks | 1 |
| Prefetch | 2 |
| Max import tickets | 3 |
| WAL Group default | 64 |
| Tick apply budget | 2 ms |

Not labeled “winner” until cold A/B medians show a clear stable win.

## Verification

- Core unittest green (incl. G11)
- `runPanelGameTest` green (incl. J06 exact-window)
- Package JAR/RBZ `0.10.14`
- Perf matrix: [`docs/phase23d1-wave-b-perf-notes.md`](phase23d1-wave-b-perf-notes.md)

## Out of scope

- User panel scheduler settings
- Production Core serpentine sort
- Phase 2.3d.2 undo crash window (next phase)
