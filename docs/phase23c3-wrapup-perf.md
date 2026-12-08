# Minecraft client performance baseline (Phase 2.3)

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.238 | 4209.608 | 432570 | 915056 | 3.389 | 3.024 | 0.0 | 428595 | 0 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 1.075 | 9302.755 | 4340472 | 9215648 | 3.085 | 2.042 | 0.0 | 4329554 | 0 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.098 | 10213.274 | 445702 | 959305 | 2.543 | 1.837 | 0.0 | 458734 | 0 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.044 | 11636.364 | 54412 | 147210 | 0.0 | 0.0 | 11.799 | 43959 | 2 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.014 | 4557.853 | 28887 | 59831 | 2.271 | 2.271 | 0.0 | 27466 | 0 | 0 |
| E12_group_32 | fast_drain | 1000 | 0.237 | 4216.785 | 432574 | 917064 | 14.21 | 0.553 | 0.0 | 430599 | 0 | 0 |
| E12_group_64 | fast_drain | 1000 | 0.098 | 10237.091 | 432574 | 917064 | 2.471 | 2.097 | 0.0 | 430599 | 0 | 0 |
| E12_group_128 | fast_drain | 1000 | 0.063 | 15805.654 | 434584 | 924078 | 2.479 | 2.479 | 0.0 | 434603 | 0 | 0 |
| E12_group_256 | fast_drain | 1000 | 0.05 | 19891.868 | 434584 | 924078 | 2.652 | 2.652 | 0.0 | 434603 | 0 | 0 |
| RT_1k_real_tick | real_tick | 1000 | 3.609 | 277.101 | 432570 | 915056 | 5.921 | 3.167 | 0.0 | 428595 | 0 | 0 |
| RT_group_64 | real_tick | 256 | 0.483 | 529.605 | 111962 | 236016 | 3.014 | 3.014 | 0.0 | 109952 | 0 | 0 |
| RT_group_128 | real_tick | 256 | 0.279 | 919.131 | 111962 | 236016 | 2.091 | 2.091 | 0.0 | 109952 | 0 | 0 |
| RT_group_256 | real_tick | 256 | 0.192 | 1335.026 | 111962 | 236016 | 3.322 | 3.322 | 0.0 | 109952 | 0 | 0 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.

## E12 WAL group contrast

Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.


## Notes

Fast Drain ≠ in-game 20 TPS generation speed or full server MSPT. `RT_*` rows (when present) are Real Tick samples under `SU2MC_MC_PERF=1`.

## Decision

Phase **2.3c wrap-up** / **0.10.11**: FORCE_RETRY_PENDING, gate terminated-only, reconnect disk handoff, task LSN ranges, Checkpoint/Compact/BEGIN without hot-path join. Undo crash window remains **2.3d**.
