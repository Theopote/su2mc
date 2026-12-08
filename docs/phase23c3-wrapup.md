# Phase 2.3c Wrap-up (F01–F10)

Version **0.10.11**. Closes Round-26 reliability/async gaps on top of 2.3c.3.
Does **not** start Phase 2.3d (chunk scheduling / undo crash window).

## Reliability (F01–F05)

| ID | Change |
| --- | --- |
| F01 | `BatchPersistPhase.FORCE_RETRY_PENDING` — continuous force failure never returns to world-mutating `IDLE` |
| F02 | `ArchiveDiskGate.tryReclaimTerminated` only; idle/shutdown holders are not stolen |
| F03 | Tick-driven reconnect: `WAIT_OLD_DISK_TASK` before bind (no warm `prepareWorld` skip of disk idle) |
| F04 | `forceBatchWalIfNeeded(true)` forces COMMIT `APPENDED` even when `batchWalDirty` is false |
| F05 | `WalGroupRange` — `durableAppliedLsn` advances by task `lastLsn` |

## Non-blocking disk (F06–F08)

| ID | Change |
| --- | --- |
| F06 | Owned checkpoint + WAL compact: Worker `whenCompleteAsync` (no hot-path `.join`) |
| F07 | `batch_begin` via `submitDurableWalAsync`; apply waits on `batchBeginDurable` |
| F08 | Server snapshots `Map.copyOf(owned)`; checkpoint encode/write off the blocking join path |

Recovery / explicit `maybeOwnedCheckpoint(true)` still uses `writeOwnedCheckpointBlocking`.

## Verification (F09–F10)

- PanelGameTest: COMMIT append/force faults, `FORCE_RETRY_PENDING`, gate release-only, durable LSN cover, BEGIN durable wait
- Real Tick: `SU2MC_MC_PERF=1` → `RT_1k_real_tick` + group 64/128/256 samples in [`phase23c3-wrapup-perf.md`](phase23c3-wrapup-perf.md)
- Fast Drain ≠ 20 TPS in-game generation speed

## Out of scope

- Default WAL_GROUP change / user slider
- Phase 2.3d chunk tickets / undo crash rewrite
- Phase 5 retention UI
