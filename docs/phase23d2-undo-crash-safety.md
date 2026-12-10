# Phase 2.3d.2 — Undo Crash Safety + Performance Closeout (0.10.21 → 0.10.22)

Version **0.10.21** closed Phase 2.3d.2. **0.10.22** starts Phase 2.3d.3 (throughput) without changing Undo crash contracts. Builds on UndoExecPhase + Worker async (`0.10.18`–`0.10.19` / U23–U41) with local reliability (U42–U48), chunk-ordered undo + prefetch (U08), Notice-from-RESULT (U09), U12 perf matrix, and closeout fixes U49–U54.

Defaults stay prefetch=2, maxTickets=3, `WAL_GROUP=64`.

## Contract

```text
UNDO_BEGIN → UNDO_PREPARE (+force) → WORLD_REMOVE (recheck) → UNDO_RESULT → UNDO_COMMIT → Core notice → ACKED
```

### UndoExecPhase

| Phase | Action | On APPENDED_NOT_DURABLE |
| --- | --- | --- |
| BEGIN_PENDING | durable BEGIN | keep bytes; force → PREPARE_PENDING |
| PREPARE_PENDING | durable group PREPARE | keep group; force → WORLD_REMOVE_READY |
| WORLD_REMOVE_READY | recheck chunk + AIR | n/a (no WAL) |
| RESULT_PENDING | durable RESULT | keep `pendingUndoResultRows`; force → next group |
| COMMIT_PENDING | durable COMMIT | `undoCommitPhase` APPENDED→DURABLE; never re-append |
| READY_TO_SEND | send Notice (COMMIT must be DURABLE) | — |
| ACKED | Core confirm → `finishUndoTransaction` | — |

### Async completion (U31–U41)

1. Submit return ≠ durable. Only `onUndoWalDurable` / force-success sets `DURABLE` and advances business cleanup.
2. `forceInFlight()` is checked **before** any Undo append/force retry; submit helpers refuse to replace an active handle.
3. RESULT durable clears `pendingUndoResultRows` and resumes remaining active-group targets or drains to COMMIT.
4. Recovery flushes at most one RESULT task per tick.
5. WORLD_REMOVE requires `hasLoadedChunk` (no sync load).
6. Active group is a cursor: successful targets are removed; partial failure keeps the remainder.
7. Core ACK enters `ACKED` so `canStartUndo()` works again.
8. Undo disk busy blocks Batch background force (one authoritative task per archive).
9. WAL `undo_commit` restores `undoCommitPhase = DURABLE` on seed (no duplicate COMMIT).

### Closeout reliability + performance (U42–U54, U08, U09, U12)

1. Structural / archive blocks freeze all Undo retries and clear pending WAL bytes (U42).
2. Import tickets release at drain / finish — not after Core ACK (U43).
3. Compact protects open notice / reconcile `undo_id` spans until Core ACK (U44).
4. Notice file cleanup is bound to `undo_id` (U45); disk admit precedes pending-state replace; durable callbacks match task identity (U46).
5. Slow-disk multi-tick GameTests use `PersistenceIoFault.delayNextForces` (U47).
6. Hot-path COMMIT uses in-memory `openUndoPrepareKeys` (U48); WAL scan only on seed/recovery.
7. Undo work queue is chunk-ordered with `ChunkImportScheduler` prefetch=2 for live + recovery (U08).
8. Notice is persisted once at drain / READY_TO_SEND from RESULT-backed positions — no per-group full rewrite (U09).
9. Perf matrix S-U1..S-U6 in `docs/phase23d2-undo-perf.md` (U12).
10. `applyDurableUndoIndexDelta` unifies append+force and force-only success for open-PREPARE keys (U49).
11. `undoRemainingByChunk` makes Undo window probes O(1) (U50).
12. `advanceUndoPersist` respects structural disk blocks; force-only requires task-id match + archive gate (U51).
13. GameTest covers RESULT force-only → index clear → COMMIT DURABLE (U52).
14. Real Tick / cold / outcome counters corrected in McPerfBaseline (U53); Undo-specific markdown table (U54).

### Invariants

1. No world mutate without durable PREPARE.
2. Ownership only via `collectOwnedDeltasInWalOrder`; Notice/history rebuild from durable `undo_result` (ignores checkpoint LSN) — never `owned.remove` in rebuild.
3. Unloaded chunks wait via `undoRecoveryQueue` — never early COMMIT.
4. COMMIT only when queues empty, no open PREPARE; DURABLE only in success callback.
5. Same `undo_id` Notice immutable until Core ACK; multiple unfinished ids → STRUCTURAL.
6. Incomplete / unacked undo spans are never partially compacted (`WalCompactCompute` + `markUndoRowsToKeep` + protect ids).
7. Chunk-lag REMOVED: finish AIR only via `canModifyOwnedBlock`; never blind-delete.

## Changes in 0.10.20

| ID | Change |
| --- | --- |
| U42 | Structural gate freezes Undo retries / pending bytes |
| U43 | Release import tickets after world work (drain/finish) |
| U44 | Compact protects committed-but-unacked undo spans |
| U45 | Notice cleanup bound to undo_id |
| U46 | Disk admit before pending mutate; task-id callback match |
| U47 | Real slow-disk multi-tick GameTests |
| U48 | Open-PREPARE index (no hot-path full WAL scan) |
| U08 | Chunk-ordered undo queue + prefetch window |
| U09 | Notice once from RESULT at drain |
| U12 | S-U1..S-U6 perf report |

## Changes in 0.10.21

| ID | Change |
| --- | --- |
| U49 | Shared `applyDurableUndoIndexDelta` for append+force and force-only |
| U50 | `undoRemainingByChunk` O(1) window remaining probe |
| U51 | Structural block on `advanceUndoPersist`; force-only task-id + archive gate |
| U52 | RESULT force-only → open-key clear → COMMIT DURABLE GameTest |
| U53 | Production Real Tick, outcome counters, cold unload before S-U4 |
| U54 | Undo-specific perf markdown columns |
| U12 | Measured rows filled under `SU2MC_MC_PERF` / `WRITE_DOCS` |

## Verification

- Core unittest green
- `runPanelGameTest` green (U42–U54 / U08 / U09 gates)
- Package JAR/RBZ **0.10.21** (2.3d.2 closeout); **0.10.22** continues in `docs/phase23d3-large-model-throughput.md`
