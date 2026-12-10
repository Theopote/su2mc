# Minecraft client performance baseline (Phase 2.3)

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.24 | 4172.268 | 431690 | 912865 | 12.546 | 2.729 | 0.0 | 427721 | 0 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 0.908 | 11018.417 | 4338612 | 9211088 | 3.071 | 1.767 | 0.0 | 4327754 | 0 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.087 | 11452.996 | 444822 | 957114 | 2.266 | 1.755 | 0.0 | 457860 | 0 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.05 | 10240.0 | 53592 | 335799 | 0.0 | 0.0 | 1.07 | 255360 | 23 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.012 | 5269.875 | 28887 | 59831 | 1.531 | 1.531 | 0.0 | 27466 | 0 | 0 |
| E12_group_32 | fast_drain | 1000 | 0.144 | 6950.27 | 431694 | 914873 | 2.464 | 0.209 | 0.0 | 429725 | 0 | 0 |
| E12_group_64 | fast_drain | 1000 | 0.087 | 11501.008 | 431694 | 914873 | 2.395 | 1.882 | 0.0 | 429725 | 0 | 0 |
| E12_group_128 | fast_drain | 1000 | 0.054 | 18599.184 | 433704 | 921887 | 2.406 | 2.406 | 0.0 | 433729 | 0 | 0 |
| E12_group_256 | fast_drain | 1000 | 0.042 | 23879.114 | 433704 | 921887 | 2.485 | 2.485 | 0.0 | 433729 | 0 | 0 |
| J08_A_prefetch_0 | fast_drain | 10000 | 2.72 | 3677.136 | 4369392 | 9287768 | 150.654 | 13.456 | 0.0 | 4358354 | 0 | 29 |
| J08_A_prefetch_1 | fast_drain | 10000 | 2.936 | 3405.937 | 4369392 | 9287768 | 183.296 | 17.552 | 0.0 | 4358354 | 0 | 20 |
| J08_A_prefetch_2 | fast_drain | 10000 | 3.098 | 3227.659 | 4389452 | 9337828 | 237.744 | 18.94 | 0.0 | 4378354 | 0 | 20 |
| J08_A_prefetch_3 | fast_drain | 10000 | 2.955 | 3384.657 | 4389452 | 9337828 | 343.504 | 19.399 | 0.0 | 4378354 | 0 | 20 |
| J09_B_fastdrain_group_64 | fast_drain | 10000 | 2.927 | 3416.877 | 4389572 | 9398068 | 168.515 | 18.392 | 0.0 | 4438474 | 0 | 20 |
| J09_B_fastdrain_group_128 | fast_drain | 10000 | 2.266 | 4413.863 | 4389612 | 9418148 | 90.72 | 19.703 | 0.0 | 4458514 | 0 | 20 |
| J09_B_fastdrain_group_256 | fast_drain | 10000 | 2.471 | 4046.704 | 4389612 | 9418148 | 215.84 | 21.704 | 0.0 | 4458514 | 0 | 20 |
| J10_D_100k | fast_drain | 100000 | 28.545 | 3503.183 | 43894097 | 107414734 | 148.202 | 22.751 | 0.0 | 44775251 | 13045364 | 196 |
| S3_100k_loaded | fast_drain | 100000 | 11.404 | 8768.662 | 43605315 | 106039730 | 17.285 | 1.748 | 0.0 | 43888851 | 12988154 | 814 |
| S4_distant_chunks | fast_drain | 2048 | 0.47 | 4356.777 | 894620 | 1896983 | 25.013 | 16.967 | 0.0 | 887653 | 0 | 15 |
| S6_undo_large | fast_drain | 2048 | 0.151 | 13562.914 | 212380 | 1344919 | 0.0 | 0.0 | 1.667 | 1023707 | 24 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 1.256 | 7961.783 | 1079076 | 6753926 | 0.0 | 0.0 | 180.572 | 5096930 | 24 | 1 |
| S-U3_100k_fast | fast_drain | 100000 | 9.411 | 10625.863 | 11003890 | 72861135 | 0.0 | 0.0 | 52.593 | 51604132 | 4250417 | 1 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 0.958 | 10438.413 | 1101322 | 6831772 | 0.0 | 0.0 | 37.854 | 5130290 | 24 | 1 |
| S-U5_player_edit | correctness | 10000 | 0.659 | 14280.728 | 1034419 | 6707501 | 0.0 | 0.0 | 6.091 | 5062205 | 33531 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.222 | 4504.505 | 110675 | 679522 | 0.0 | 0.0 | 72.269 | 509328 | 23 | 1 |
| RT_1k_real_tick | real_tick | 1000 | 3.812 | 262.335 | 431546 | 912505 | 4.596 | 3.108 | 0.0 | 427577 | 0 | 0 |
| J09_B_group_64 | real_tick | 10000 | 36.208 | 276.179 | 4368648 | 9285908 | 277.324 | 6.174 | 0.0 | 4357610 | 0 | 20 |
| J09_B_group_128 | real_tick | 10000 | 28.568 | 350.037 | 4409512 | 9387888 | 445.692 | 11.992 | 0.0 | 4398354 | 0 | 20 |
| J09_B_group_256 | real_tick | 10000 | 22.719 | 440.151 | 4429572 | 9437948 | 317.307 | 16.406 | 0.0 | 4418354 | 0 | 20 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.

## E12 WAL group contrast

Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.


## Notes

Fast Drain ≠ in-game 20 TPS generation speed or full server MSPT. `RT_*` rows (when present) are Real Tick samples under `SU2MC_MC_PERF=1`.

## Decision

Phase **2.3d.3** / **0.10.22**: large-model throughput — slow-tick diagnostics, server MSPT, WAL group vs world-mutation budget separation. Production defaults remain Group 64 / prefetch 2.
