# Phase 2.3d.2 — Undo Crash Safety (U01–U07)

Version **0.10.16**. Closes the undo crash window after Wave B chunk scheduling (`0.10.15`).
Does **not** redesign `ChunkImportScheduler`. Defaults stay prefetch=2, maxTickets=3, `WAL_GROUP=64`.
U08–U12 (undo prefetch / notice trim / large undo perf) are deferred.

## Contract (U01)

Per wal-group of undo targets:

```text
UNDO_BEGIN → UNDO_PREPARE (append+force) → WORLD_REMOVE (recheck) → UNDO_RESULT → UNDO_COMMIT → Core notice
```

| Rule | Meaning |
| --- | --- |
| Intent before mutate | No `setBlockState(AIR)` until durable `undo_prepare` for that group |
| World is source of truth | Crash recovery re-reads the live block; WAL `RESULT` ≠ MC chunk save |
| Recheck | `canModifyOwnedBlock` again after PREPARE; player / unowned / air mismatch → `SKIPPED` |
| Notice identity | Lost Core ACK must not mint a new `undo_id` or double-apply |

## Changes

| ID | Change |
| --- | --- |
| U01 | Durable `undo_begin` / `undo_prepare` / `undo_result` / `undo_commit` markers in `su2mc-batch.jsonl` |
| U02–U03 | Group PREPARE-before-AIR; recheck ownership/block; never blind delete |
| U04–U05 | End-of-undo uses async `writeOwnedCheckpoint()` (not blocking `maybeOwnedCheckpoint(true)`); STRUCTURAL stays non-retryable |
| U06 | `resumeIncompleteUndoFromWal` finishes PREPARE-without-RESULT using world recheck (air+owned → complete REMOVED) |
| U07 | `stop` / park release import tickets; notice send remains idempotent |
| U11 (partial) | GameTest: PREPARE-before-world, force-fail-only, player-modified skip, notice-retry, exit mid-undo `held==0` |

`BatchRecovery.groupWalTransactions` treats undo markers like `owned_delta` (standalone; no `batch_id`), so undo WAL never quarantines batch grouping.

## Out of scope (next undo ship)

- U08 chunk-index prefetch for undo
- U09 notice serialization trim
- U12 1k/10k/100k undo perf matrix
- User undo UI / multi-layer history editor / new DB

## Verification

- Core unittest green
- `runPanelGameTest` green (incl. U11 undo inject)
- Package JAR/RBZ **0.10.16**
