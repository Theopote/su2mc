# Phase 2.3d.3 — Large Model Generation Throughput (0.10.22)

Wave A (L01–L05): slow-tick diagnostics, full server MSPT, Undo WORLD_REMOVE time budget, WAL group vs mutation-budget separation, spike attribution.

Production defaults unchanged: `WAL_GROUP=64`, prefetch=2, maxTickets=3, `worldMutateBudgetNanos=2ms`.

## Parameter separation

| Parameter | Role | Default |
| --- | --- | ---: |
| Network Batch | Core communication grouping | unchanged |
| `walGroupSize` | PREPARE/RESULT durable group size | 64 |
| `worldMutateBudgetNanos` | Per-tick world mutation time budget | 2 ms |

Batch `WORLD_APPLY` and Undo `WORLD_REMOVE` advance by time budget only. A durable WAL group may span multiple ticks.

## Instrumentation (L01 / L02)

- Path timers: `apply_tick_ms`, `undo_tick_ms`, `bridge_tick_ms`
- Full server tick: `server_mspt_ms` (START→END_SERVER_TICK wall clock)
- Undo sub-items: `undo_enqueue_ms`, `undo_world_remove_ms`, `undo_result_wal_ms`, `undo_owned_flush_ms`, `undo_notice_ms`, `undo_history_ms`, `undo_drain_meta_ms`
- Slow samples: when path/MSPT ≥ 10 / 50 / 100 ms → `SU2MC.LOGGER` + `slow_ticks` ring in perf JSON (cap 32)

## Prior baselines (0.10.21 matrix — attribution targets)

| Scene | Path tick max | Notes |
| --- | ---: | --- |
| 10k Undo Production Real Tick | 428.6 ms | Primary Undo spike target |
| 10k cold gen Group 64 | 384.1 ms | Primary Batch spike target |
| 100k cold Fast Drain | 214.9 ms | Cold-load pressure |
| 100k loaded Fast Drain | 2.8 ms | Control — disk write similar, no cold wait |

Suspects before remeasure: `enqueueUndoWorkChunkOrdered`, unbounded WORLD_REMOVE (fixed in L03), sync Notice/History/owned flush at drain, cold chunk load.

## Wave A code changes

| ID | Change |
| --- | --- |
| L01 | Sub-item timers + slow-tick samples |
| L02 | `server_mspt_ms` + `bridge_tick_ms`; report template version fix |
| L03 | `applyUndoActiveGroupWorld` respects `worldMutateBudgetNanos`; keeps RESULT evidence |
| L04 | `setWorldMutateBudgetForTest`; Batch WORLD_APPLY uses same budget |
| L05 | Remeasure spike scenes; fill table below from `slow_ticks` / sub-item max |

## Remeasure (fill after PERF GameTest)

| Scene | undo/apply max | dominant sub-item | mspt p95 | notes |
| --- | ---: | --- | ---: | --- |
| S-U2 10k Real Tick Undo | _pending_ | _pending_ | _pending_ | |
| 10k cold gen G64 | _pending_ | _pending_ | _pending_ | |
| 100k cold Fast Drain | _pending_ | _pending_ | _pending_ | |

## Deferred (Wave B)

L06 redundant owned_delta, L07 Notice/History async, L08–L12 repeated Group contrast / 100k Real Tick / 500k / production defaults — only after spike attribution.
