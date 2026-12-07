# Phase 2.3c.2 — Batch Hot-path Async Persistence

Version **0.10.9**. Lands Round-24 lifecycle fixes (D01–D06) and Batch hot-path async (D07–D11). Checkpoint full async + WAL outcomes delivered in **2.3c.3** / **0.10.10** — see [`phase23c3-checkpoint-async.md`](phase23c3-checkpoint-async.md). Undo crash-window rewrite remains **2.3d**.

## Round-6 follow-ups (Java append block)

- After truncate failure, `PersistenceWorker.appendBlocked` refuses further `APPEND_BYTES`.
- **Recovery**: `prepareWorld` calls `clearAppendBlock()` (rebind / world reload path). Lean state exposes `wal_append_blocked` when set.
- Closing the world (`SyncBridge.stop`) still replaces the Worker and clears the latch.

## Lifecycle gate (D01–D06)

| ID | Change |
| --- | --- |
| D01 | `ActivePersistenceTask` replaces bare `forceInFlight`; callbacks clear only matching `taskId`; generation/stop invalidate immediately |
| D02 | `PersistenceWorker.shutdownGracefully` completes queued Futures; `SyncBridge.stop` replaces Worker only after shutdown attempt |
| D03 | `requireDiskExclusive` — sync append/force/atomic wait for idle Worker and no active task |
| D04 | `WalDisk.appendBytes` records `priorSize`, truncates on failure, optional append-block flag |
| D05 | `connect()` APPENDED force-fail **returns** before replay/recover/bind |
| D06 | Core `scene()` / `bind()` checkpoint failure → `_enter_recovery_failure` (`RECOVERY_REQUIRED`); subsequent `batch()` refused |

## Batch hot path (D07–D11)

Server-thread `BatchPersistPhase`:

`IDLE → PREPARE_PENDING → WORLD_APPLY_READY → RESULT_PENDING → COMMIT_PENDING → METADATA_PENDING → ACK_READY → IDLE`

- Serialize WAL group bytes on the server thread; Worker performs append+force.
- Callbacks apply only when `ActivePersistenceTask` + `PersistenceContext` match.
- Keep **WAL_GROUP (~64)** batching — no per-block await.
- **D08**: on `WORLD_APPLY_READY`, re-read chunk/block/air/owned before mutate; unloaded waits; mismatch → skip/conflict without rewriting prepare evidence.
- **D10**: `/v1/ack-next` payload is published only after durable COMMIT + metadata (`finishBatchMetadataAndAck`).
- **D11**: `SyncBridge.drainPersistenceForTest` + `McPerfBaseline.driveUntilAck` pump `server.runAllTasks()` so Worker callbacks run under Fast Drain.

## Timing taxonomy (D12)

Worker `PersistenceResult` marks T0 submit / T1 start / T2 disk / T3 callback. `McPerfStats.addPersistenceTiming` exposes:

- `persist_queue_wait_ms` (T1−T0)
- `persist_disk_ms` (T2−T1)
- `persist_callback_ms`
- `persist_e2e_ms` (callback T3−T0)

## Benchmarks (D13)

Existing GameTest harness:

| Env | Role |
| --- | --- |
| `SU2MC_MC_PERF=1` | Enable Fast Drain baseline scenarios (1k-class) |
| `SU2MC_MC_PERF_LARGE=1` | Optional 10k/100k contrast — **not** required on default CI |

Document results under validation notes when re-running large tiers; do not gate merge on 100k.
Default CI stays on smaller Fast Drain scenarios. Product cap for one SketchUp selection is
**1,000,000 contribution cells** (`MAX_CONTRIBUTION_CELLS`); larger models sync in parts.

## Out of scope

- ~~Checkpoint / owned-compact full async~~ → **2.3c.3** / **0.10.10**
- Undo crash window rewrite → **2.3d**
- ~~E4 / C-01~~ decided 2026-12-07: undo corrupt lines skip; C-01 = 1M contribution cells per selection

## Verification

- Core unittest including D06 recovery-required tests
- `mc-mod` build + PanelGameTest / McPerfBaseline with async drain
- Source guards: `ActivePersistenceTask`, `BatchPersistPhase`, D05 early return, Worker future cancel, `drainPersistenceForTest`
