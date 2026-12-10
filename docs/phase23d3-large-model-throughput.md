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

## Wave A code changes

| ID | Change |
| --- | --- |
| L01 | Sub-item timers + slow-tick samples |
| L02 | `server_mspt_ms` + `bridge_tick_ms`; report template version fix |
| L03 | `applyUndoActiveGroupWorld` respects `worldMutateBudgetNanos`; keeps RESULT evidence |
| L04 | `setWorldMutateBudgetForTest`; Batch WORLD_APPLY uses same budget |
| L05 | Remeasure spike scenes; attribution below |

## Remeasure (2026-12-10, `SU2MC_MC_PERF` + `_LARGE` + `WRITE_DOCS`)

### Undo — before vs after WORLD_REMOVE budget

| Scene | 0.10.21 tick_max | 0.10.22 tick_max | Dominant sub-item (max) |
| --- | ---: | ---: | --- |
| S-U2 10k Production Real Tick | **428.6 ms** | **44.6 ms** | `undo_world_remove_ms` 44.5; drain_meta 21.6 |
| S-U2 10k Fast Drain | — | 180.6 ms | `undo_world_remove_ms` 180.4 (single `setBlockState` can exceed budget) |
| S-U3 100k Fast Drain | — | 52.6 ms path / **152.6 ms** drain (pre-L06) | pre-L06: owned_flush 85.6; history 47.9 → post-L06 drain **66.0** |
| S-U4 10k cold Fast Drain | — | 37.9 ms | `undo_world_remove_ms` 37.7 |
| S-U1 1k Real Tick | — | 6.5 ms | within budget |

S-U2 Real Tick throughput rose ~328 → **482 blocks/s** after the budget split (same Group 64).

### Generation — cold Real Tick Group contrast (J09_B)

| Scene | wall_s | ops/s | apply tick_max | Dominant sub-item |
| --- | ---: | ---: | ---: | --- |
| J09_B G64 Real Tick 10k | 36.2 | 276 | **277 ms** | `block_apply_ms` 277 |
| J09_B G128 Real Tick 10k | 28.6 | 350 | **446 ms** | `block_apply_ms` 446 |
| J09_B G256 Real Tick 10k | 22.7 | 440 | **317 ms** | `prepare_scan_ms` 317 |
| S3 100k loaded Fast Drain | 11.4 | 8769 | 17.3 ms | low — control |

### Attribution conclusions

1. **Undo 428 ms spike**: largely removed by L03 time-budgeted WORLD_REMOVE. Remaining Real Tick spikes ~45 ms are still mostly `undo_world_remove` (neighbor/`setBlockState` cost of one or few blocks can exceed 2 ms).
2. **100k Undo completion**: pre-L06 drain ~150 ms was mostly redundant `owned_delta` flush; post-L06 ~66 ms (history+notice). L07: no async.
3. **Generation 200–400 ms**: still inside `block_apply` / `prepare_scan` on cold Real Tick; budget limits group drain but a single `setBlockState` (or cold chunk work in prepare scan) can still spike. Wave B should keep measuring with L01 samples rather than raising Group by default.
4. **Enqueue sort** (`undo_enqueue_ms` max 23 ms at 100k) is secondary vs drain/meta and world mutate.
5. GameTest Real Tick that calls `undoTick`/`applyTick` directly may leave `server_mspt_ms` / `bridge_tick_ms` at 0 in scene snapshots; MSPT is populated on live `END_SERVER_TICK` paths.

## Wave B

| ID | Focus | Status |
| --- | --- | --- |
| L06 | Prove RESULT ownership recovery, then trim redundant `owned_delta` | **Done** |
| L07 | Measure then maybe async final Notice/History | **Done (no async)** — remasure below |
| L08–L11 | Repeat Group / Undo RT / 100k cold; keep production defaults | **Done** — remasure confirms G64 / prefetch 2 |
| L12 | 500k scene | Deferred (not in harness) |

### L06 notes

- `undo_result.owned_remove` is the sole new ownership-remove evidence on the hot path.
- `collectOwnedDeltasInWalOrder` still accepts legacy `owned_delta` (upgrade / old journals).
- `flushPendingUndoOwnedWal` / T05 gate remain; empty queue is the common case after L06.
- GameTest: live undo WAL has no `owned_delta`; RESULT-only reload wins over bak ownership.

### L07 remasure (post-L06, `SU2MC_MC_PERF` + `_LARGE`)

| Scene | Before L06 | After L06 | Notes |
| --- | ---: | ---: | --- |
| S-U3 100k Fast Drain `undo_drain_meta_ms` | **152.6** | **66.0** | `undo_owned_flush_ms` 85.6 → **0.001** |
| S-U3 `undo_history_ms` / `undo_notice_ms` | 47.9 / — | 45.6 / 20.2 | Remaining drain cost |
| S-U2 10k Fast Drain tick_max | 180.6 | 20.8 | |
| S-U2 10k Real Tick tick_max / p99 | 44.6 / — | 576 / **6.1** | Single `setBlockState` outlier; p99 still budget-like |

**Decision:** do **not** async Notice/History yet. After L06, 100k completion drain is ~66 ms one-shot (history+notice); async would add crash-gate complexity without a per-tick smoothness win.

### L08–L11 remasure (production defaults)

| Scene | apply/undo tick_max | Dominant |
| --- | ---: | --- |
| J09_B G64 Real Tick 10k | 293 ms | `block_apply_ms` |
| J09_B G128 Real Tick 10k | 41 ms | `prepare_scan` / `block_apply` |
| J09_B G256 Real Tick 10k | 189 ms | `block_apply_ms` |
| S-U1 1k Real Tick | 9.8 ms | within budget |

Raising Group above 64 still does not reliably reduce Real Tick spikes (cold `setBlockState` / prepare). **Keep production `WAL_GROUP=64`, prefetch=2, `worldMutateBudgetNanos=2ms`.**

## Wave C — Spike attribution harness (L13–L24)

| ID | Focus | Status |
| --- | --- | --- |
| L13 | Full MSPT into perf probe bridges | **Done** — `SyncBridge.setPerfProbe` + `END_SERVER_TICK` dual record |
| L14 | Split `block_set` / chunk / world_read / result_build | **Done** |
| L15 | Slow-tick Batch/Chunk/Tick context | **Done** |
| L16 | GC pause delta on slow samples | **Done** |
| L17 | FIFO 32 + `slow_ticks_top` (10) | **Done** |
| L18 | Generate-path `worldMutations` | **Done** |
| L19 | N/A for missing MSPT/bridge; separate ops/mut/ownership rates | **Done** |
| L20 | Undo unique-chunk load checks + budget at entry | **Done** |
| L21 | Block-type mutate cost scene (`L21_*`) | **Done** (allowlist full blocks) |
| L22 | Triple-run G64 cold Real Tick (median + max) | **Done** (PERF 1k; LARGE uses 10k) |
| L23 | 100k Real Tick gen+undo | Harness via `SU2MC_MC_PERF_XLARGE=1` |
| L24 | 500k stress | **Deferred** |

### Wave C remasure notes (PERF, 2026-12-10)

- Real Tick rows now show non-empty `server_mspt_ms` (e.g. S-U1 / RT_1k / J09_B G64). `bridge_tick_ms` remains **N/A** when scenes call `applyTick`/`undoTick` directly (by design).
- `block_set_max_ms` observed up to ~20 ms on Undo Fast Drain — supports soft-budget spikes without claiming every 500 ms+ outlier is a single `setBlockState`.
- Attribute large spikes as **world mutate / prepare-scan phase** until a sample’s `block_set_max_ms` ≈ path max.
- Production defaults unchanged: Group **64**, prefetch **2**, mutate budget **2 ms**, maxTickets **3**.
