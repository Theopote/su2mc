# Phase 2.3c.1 — 异步持久化基础

Version **0.10.8**. Closes Round-23 P1-01 / P1-02 / P2-01 and lands the persistence worker foundation. Batch hot-path async (PREPARE/RESULT/COMMIT) is delivered in **2.3c.2** / **0.10.9** — see [`phase23c2-batch-async.md`](phase23c2-batch-async.md). Checkpoint async + 100k contrast remains **2.3c.3**.

## What shipped

| ID | Change |
|----|--------|
| C01 | `isAckWaitingBatch` only for `DURABLE` / lean `commit_durable`. `APPENDED` reconnect forces or keeps unfinished. |
| C02 | `UndoPersistPhase`: `OWNED_WAL_PENDING → HISTORY_PENDING → NOTICE_PENDING → READY_TO_SEND`. `/v1/undo` gated on ready. |
| C03 | `compactWalThrough` keeps rows by identity in **original WAL order** (no production `sortRowsByLsnStable`). |
| C04–C09 | `com.su2mc.persistence`: context/task/result/worker (queue cap 4), generation isolation, graceful shutdown, `PersistenceIoFault`. |
| C10 | `McPerfStats`: `batch_wal_force_calls` / `batch_wal_force_ms` (+ optional `persist_queue_wait_ms`) on real `FileChannel.force`. |
| C12 | GameTest + Core source guards for order, generation discard, fault injection, C01–C03. |

## Worker wiring (this round)

- Server thread builds immutable `PersistenceTask` (bytes/paths already serialized).
- `PersistenceWorker` single thread, bounded queue **4**; full queue → reject → backpressure (`persistBackpressured` / busy).
- Apply / PREPARE / COMMIT / connect APPENDED use **`forceBatchWal()` → `doForceBatchWal()`** synchronously (Fast Drain and applyTick must not wait on `server.execute` callbacks).
- Non-hot-path bridge: idle `tick()` may `scheduleForceBatchWalAsync()` (`submit(FORCE)` + `whenCompleteAsync`, no `Future.get()`). `forceInFlight` skips apply until the callback runs.
- `appendBatchWalGroup` production path stays **synchronous** (2.3c.2 migrates it).

## Baseline before full async (C11)

Before 2.3c.2/2.3c.3, capture sync baselines with existing hooks (CI does **not** require 100k this round):

```bash
# 1k / light
SU2MC_MC_PERF=1   # panel GameTest McPerfBaseline + real-tick sample

# 10k / large optional
SU2MC_MC_PERF_LARGE=1

# Core scene counts (see test_scene_performance / SU2MC_PERF_LARGE)
```

Record `batch_wal_force_calls`, `batch_wal_force_ms`, apply/prepare/result WAL timings from `McPerfStats.snapshot()`.

## Isolation & shutdown

- Callbacks must match `PersistenceContext` (`worldId`, `sessionId`, `generation`, `stateFile`). Mismatch → discard memory side effects; in-flight disk work may finish.
- `SyncBridge.stop` / world leave: `generation++`, `shutdownGracefully`, new worker instance — never reuse mutable `owned`/channels on the background thread.
