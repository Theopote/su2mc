# Phase 2.3d.2 — Undo Crash Safety (through closed-loop + async / 0.10.18)

Version **0.10.18**. Wave A (`0.10.16`) introduced Undo WAL markers; Wave B (`0.10.17`) closed recovery (U13–U22); this ship adds the UndoExecPhase closed loop + Worker async (U23–U30, U04).
Defaults stay prefetch=2, maxTickets=3, `WAL_GROUP=64`. U08 prefetch / U09 notice trim / U12 perf matrix remain deferred.

## Contract

```text
UNDO_BEGIN → UNDO_PREPARE (+force) → WORLD_REMOVE (recheck) → UNDO_RESULT → UNDO_COMMIT → Core notice
```

### UndoExecPhase

| Phase | Action | On APPENDED_NOT_DURABLE |
| --- | --- | --- |
| BEGIN_PENDING | durable BEGIN | keep bytes; force → PREPARE_PENDING |
| PREPARE_PENDING | durable group PREPARE | keep group; force → WORLD_REMOVE_READY |
| WORLD_REMOVE_READY | recheck + AIR | n/a (no WAL) |
| RESULT_PENDING | durable RESULT | keep `pendingUndoResultRows`; force → next group |
| COMMIT_PENDING | durable COMMIT | `undoCommitPhase` APPENDED→DURABLE; never re-append |
| READY_TO_SEND | send Notice | — |
| ACKED | Core confirm | — |

### Invariants

1. No world mutate without durable PREPARE.
2. Ownership only via `collectOwnedDeltasInWalOrder`; Notice/history rebuild from durable `undo_result` (ignores checkpoint LSN) — never `owned.remove` in rebuild.
3. Unloaded chunks wait via `undoRecoveryQueue` — never early COMMIT.
4. COMMIT only when queues empty, no open PREPARE, `undoCommitPhase == NOT_WRITTEN` (then APPENDED→DURABLE).
5. Same `undo_id` Notice immutable until Core ACK; multiple unfinished ids → STRUCTURAL.
6. Incomplete undo spans are never partially compacted (`WalCompactCompute` + `markUndoRowsToKeep`).
7. Chunk-lag REMOVED: finish AIR only via `canModifyOwnedBlock`; never blind-delete.

## Changes in 0.10.18

| ID | Change |
| --- | --- |
| U23 | Force retry restores `undoForceSuccessPhase`; no `!undoRunning` dead-end |
| U24–U25 | Strict `canWriteUndoCommit` + `undoCommitPhase` tri-state |
| U26–U27 | Split Notice rebuild vs owned reducer; multi-id / identity → STRUCTURAL |
| U28 | Transaction-level `pendingUndoResultRows` retention |
| U29 | Conservative chunk-lag recheck |
| U04 | BEGIN/PREPARE/RESULT/COMMIT via PersistenceWorker (+ sync fallback) |
| U30 | Fault-clear completion GameTests |

## Deferred

U08 undo prefetch · U09 incremental Notice · U12 1k/10k/100k undo perf.

## Verification

- Core unittest green
- `runPanelGameTest` green (U21/U22/U30)
- Package JAR/RBZ **0.10.18**
