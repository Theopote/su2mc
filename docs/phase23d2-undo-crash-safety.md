# Phase 2.3d.2 — Undo Crash Safety (through async finalization / 0.10.19)

Version **0.10.19**. Builds on UndoExecPhase + Worker async (`0.10.18` / U23–U30, U04) by fixing async completion semantics (U31–U41).
Defaults stay prefetch=2, maxTickets=3, `WAL_GROUP=64`. U08 prefetch / U09 notice trim / U12 perf matrix remain deferred.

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

### Invariants

1. No world mutate without durable PREPARE.
2. Ownership only via `collectOwnedDeltasInWalOrder`; Notice/history rebuild from durable `undo_result` (ignores checkpoint LSN) — never `owned.remove` in rebuild.
3. Unloaded chunks wait via `undoRecoveryQueue` — never early COMMIT.
4. COMMIT only when queues empty, no open PREPARE; DURABLE only in success callback.
5. Same `undo_id` Notice immutable until Core ACK; multiple unfinished ids → STRUCTURAL.
6. Incomplete undo spans are never partially compacted (`WalCompactCompute` + `markUndoRowsToKeep`).
7. Chunk-lag REMOVED: finish AIR only via `canModifyOwnedBlock`; never blind-delete.

## Changes in 0.10.19

| ID | Change |
| --- | --- |
| U31 | COMMIT DURABLE only in success callback |
| U32 | No duplicate WAL submit while `forceInFlight` |
| U33 | RESULT success clears rows + resumes/drains |
| U34 | Recovery one RESULT task at a time |
| U35 | WORLD_REMOVE chunk-loaded recheck |
| U36 | Active-group execution cursor |
| U37 | Core ACK → `finishUndoTransaction` / ACKED |
| U38 | Chunk-load failure keeps transaction |
| U39 | Unified Undo vs Batch disk gate |
| U40 | Restore COMMIT phase from WAL |
| U41 | Slow-disk / ACK GameTests + `PersistenceIoFault` delay |

## Deferred

U08 undo prefetch · U09 incremental Notice · U12 1k/10k/100k undo perf.

## Verification

- Core unittest green
- `runPanelGameTest` green (U31–U41)
- Package JAR/RBZ **0.10.19**
