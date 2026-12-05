# Minecraft client performance baseline (Phase 2.3)

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_writes | state_bytes | tick_max | tick_p95 | tick_p99 | prepare_wal | result_wal | undo_force | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.246 | 4062.773 | 4 | 213375 | 13.415 | 11.084 | 13.415 | 19 | 20 | 18 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 1.227 | 8150.821 | 40 | 2141905 | 7.866 | 6.714 | 7.45 | 211 | 214 | 194 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.127 | 7860.405 | 4 | 214490 | 7.53 | 7.013 | 7.53 | 23 | 23 | 21 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.038 | 0.0 | 5 | 81745 | 0.0 | 0.0 | 0.0 | 0 | 0 | 8 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.01 | 6210.035 | 2 | 14318 | 7.157 | 7.157 | 7.157 | 2 | 2 | 1 | 0 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

## Decision

Phase **2.3b**: ownership incremental persistence (0 full owned snapshots on routine batch boundaries). Sync disk `force` retained; ordered async I/O → **2.3c**.
