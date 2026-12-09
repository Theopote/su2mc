# Phase 2.3d.2 — Undo Crash Safety (through Wave B / 0.10.17)

Version **0.10.17**. Wave A (`0.10.16`) introduced Undo WAL markers; Wave B closes the recovery loop (U13–U22).
Defaults stay prefetch=2, maxTickets=3, `WAL_GROUP=64`. U04 full async / U08 prefetch / U09 notice trim / U12 perf matrix remain deferred.

## Contract

```text
UNDO_BEGIN → UNDO_PREPARE (+force) → WORLD_REMOVE (recheck) → UNDO_RESULT → UNDO_COMMIT → Core notice
```

### Invariants

1. No world mutate without durable PREPARE.
2. Durable `undo_result` alone rebuilds ownership + history + Notice (`expected`, `owned_remove`).
3. Unloaded chunks wait via `undoRecoveryQueue` — never early COMMIT.
4. COMMIT only when every PREPARE has a legal RESULT (`scanOpenUndo` refuses incomplete COMMIT clears).
5. Same `undo_id` Notice immutable until Core ACK.
6. Incomplete undo spans are never partially compacted (`WalCompactCompute` + `markUndoRowsToKeep`).

## Wave B changes

| ID | Change |
| --- | --- |
| U13 | `undo_result` carries `expected`/`owned_remove`; `collectOwnedDeltasInWalOrder` + `rebuildUndoFromDurableResults` |
| U14 | Cross-tick `undoRecoveryQueue`; gate `acceptBatch` / new undo until safe |
| U15 | `scanOpenUndo`: COMMIT does not discard open PREPARE; incomplete → STRUCTURAL |
| U16–U17 | `durableUndoWalAppend` + `WalWriteOutcome` (force-only / truncation); keep RESULT rows for NOT_APPENDED retry |
| U18 | Whole-group undo compact retain by `undo_id` |
| U19–U20 | `canStartUndo()` — allow `userPaused`; refuse WAL/CP/archive/recovery gates |
| U21–U22 | GameTest: RESULT rebuild, PREPARE force-fail, incomplete COMMIT, compact protect, reload seed |

## Deferred

U04 full undo async · U08 undo prefetch · U09 incremental Notice · U12 1k/10k/100k undo perf.

## Verification

- Core unittest green
- `runPanelGameTest` green (U21/U22)
- Package JAR/RBZ **0.10.17**
