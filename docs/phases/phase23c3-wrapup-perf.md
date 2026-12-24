# Minecraft client performance baseline (Phase 2.3)

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.231 | 4324.395 | 431748 | 913010 | 2.739 | 2.321 | 0.0 | 427779 | 0 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 0.909 | 11003.721 | 4338212 | 9210088 | 2.776 | 1.79 | 0.0 | 4327354 | 0 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.09 | 11128.794 | 444880 | 957259 | 2.145 | 1.732 | 0.0 | 457918 | 0 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.048 | 10666.667 | 53592 | 292247 | 0.0 | 0.0 | 1.657 | 211808 | 23 | 0 |
| L21_solid | fast_drain | 64 | 0.06 | 1070.621 | 29028 | 60814 | 23.46 | 23.46 | 0.0 | 28244 | 0 | 0 |
| L21_glass | fast_drain | 64 | 0.053 | 1217.186 | 27876 | 57934 | 10.792 | 10.792 | 0.0 | 27092 | 0 | 0 |
| L21_wool | fast_drain | 64 | 0.075 | 855.277 | 28514 | 59402 | 21.271 | 21.271 | 0.0 | 27602 | 0 | 0 |
| L21_terracotta | fast_drain | 64 | 0.046 | 1380.414 | 29294 | 62114 | 10.825 | 10.825 | 0.0 | 29150 | 0 | 0 |
| L21_glazed | fast_drain | 64 | 0.044 | 1468.321 | 30182 | 63826 | 7.985 | 7.985 | 0.0 | 29526 | 0 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.018 | 3613.471 | 28887 | 59831 | 1.654 | 1.654 | 0.0 | 27466 | 0 | 0 |
| E12_group_32 | fast_drain | 1000 | 0.149 | 6697.654 | 431752 | 915018 | 2.482 | 0.249 | 0.0 | 429783 | 0 | 0 |
| E12_group_64 | fast_drain | 1000 | 0.088 | 11333.898 | 431752 | 915018 | 2.496 | 1.855 | 0.0 | 429783 | 0 | 0 |
| E12_group_128 | fast_drain | 1000 | 0.067 | 15033.999 | 433762 | 922032 | 4.746 | 4.746 | 0.0 | 433787 | 0 | 0 |
| E12_group_256 | fast_drain | 1000 | 0.048 | 20957.726 | 433762 | 922032 | 2.789 | 2.789 | 0.0 | 433787 | 0 | 0 |
| J08_A_prefetch_0 | fast_drain | 10000 | 2.669 | 3746.665 | 4369392 | 9287768 | 142.661 | 13.787 | 0.0 | 4358354 | 0 | 29 |
| J08_A_prefetch_1 | fast_drain | 10000 | 2.991 | 3343.268 | 4369392 | 9287768 | 190.578 | 14.511 | 0.0 | 4358354 | 0 | 20 |
| J08_A_prefetch_2 | fast_drain | 10000 | 3.088 | 3237.895 | 4389452 | 9337828 | 297.269 | 19.332 | 0.0 | 4378354 | 0 | 20 |
| J08_A_prefetch_3 | fast_drain | 10000 | 3.092 | 3234.235 | 4389452 | 9337828 | 248.243 | 17.633 | 0.0 | 4378354 | 0 | 20 |
| J09_B_fastdrain_group_64 | fast_drain | 10000 | 2.966 | 3371.499 | 4389572 | 9398068 | 179.602 | 17.216 | 0.0 | 4438474 | 0 | 20 |
| J09_B_fastdrain_group_128 | fast_drain | 10000 | 2.272 | 4401.234 | 4389612 | 9418148 | 39.464 | 21.065 | 0.0 | 4458514 | 0 | 20 |
| J09_B_fastdrain_group_256 | fast_drain | 10000 | 2.352 | 4252.138 | 4389612 | 9418148 | 255.209 | 20.571 | 0.0 | 4458514 | 0 | 20 |
| J10_D_100k | fast_drain | 100000 | 29.263 | 3417.285 | 43894097 | 107414734 | 186.948 | 22.004 | 0.0 | 44775251 | 13045364 | 196 |
| S3_100k_loaded | fast_drain | 100000 | 10.359 | 9652.983 | 43604047 | 106036260 | 31.592 | 1.759 | 0.0 | 43887583 | 12987854 | 822 |
| S4_distant_chunks | fast_drain | 2048 | 0.521 | 3928.495 | 894620 | 1896983 | 36.281 | 5.854 | 0.0 | 887653 | 0 | 14 |
| S6_undo_large | fast_drain | 2048 | 0.144 | 14222.222 | 212379 | 1169498 | 0.0 | 0.0 | 1.908 | 848288 | 23 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 1.071 | 9337.068 | 1079076 | 5865046 | 0.0 | 0.0 | 44.967 | 4208050 | 24 | 1 |
| S-U3_100k_fast | fast_drain | 100000 | 9.438 | 10595.465 | 11003890 | 63759855 | 0.0 | 0.0 | 56.981 | 42502852 | 4250417 | 1 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 1.282 | 7800.312 | 1101322 | 5931772 | 0.0 | 0.0 | 23.365 | 4230290 | 24 | 1 |
| S-U5_player_edit | correctness | 10000 | 0.644 | 14613.354 | 1034419 | 5861566 | 0.0 | 0.0 | 5.966 | 4216270 | 33531 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.152 | 6578.947 | 110675 | 590842 | 0.0 | 0.0 | 4.724 | 420648 | 23 | 1 |
| RT_1k_real_tick | real_tick | 1000 | 3.577 | 279.556 | 431546 | 912505 | 5.229 | 2.946 | 0.0 | 427577 | 0 | 0 |
| J09_B_group_64_r1 | real_tick | 10000 | 19.53 | 512.032 | 4368648 | 9285908 | 16.195 | 7.306 | 0.0 | 4357610 | 0 | 20 |
| J09_B_group_64_r2 | real_tick | 10000 | 39.114 | 255.665 | 4389452 | 9337828 | 388.808 | 9.827 | 0.0 | 4378354 | 0 | 20 |
| J09_B_group_64_r3 | real_tick | 10000 | 43.306 | 230.913 | 4389452 | 9337828 | 708.659 | 10.437 | 0.0 | 4378354 | 0 | 20 |
| J09_B_group_64_summary | fast_drain | 0 | 0.0 | 0.0 | 0 | 0 | 0.0 | 0.0 | 0.0 | 0 | 0 | 0 |
| J09_B_group_64 | real_tick | 10000 | 43.306 | 230.913 | 4389452 | 9337828 | 708.659 | 10.437 | 0.0 | 4378354 | 0 | 20 |
| J09_B_group_128 | real_tick | 10000 | 30.127 | 331.923 | 4409512 | 9387888 | 542.655 | 12.78 | 0.0 | 4398354 | 0 | 20 |
| J09_B_group_256 | real_tick | 10000 | 14.638 | 683.177 | 4429572 | 9437948 | 662.359 | 20.6 | 0.0 | 4418354 | 0 | 20 |
| S-U1 | production_real_tick | 1000 | 4.024 | 248.509 | 110675 | 590842 | 0.0 | 0.0 | 6.542 | 420648 | 23 | 1 |
| S-U2 | production_real_tick | 10000 | 20.916 | 478.103 | 1099079 | 5925049 | 0.0 | 0.0 | 7.726 | 4228050 | 24 | 1 |
| L23_100k_RT_gen | real_tick | 100000 | 587.023 | 170.351 | 44021915 | 107390048 | 321.419 | 10.002 | 0.0 | 44303675 | 13299636 | 196 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.

## E12 WAL group contrast

Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.


## Notes

Fast Drain ≠ in-game 20 TPS generation speed or full server MSPT. `RT_*` rows (when present) are Real Tick samples under `SU2MC_MC_PERF=1`.

## Decision

Phase **2.3d.3** / **0.10.22**: large-model throughput — slow-tick diagnostics, server MSPT, WAL group vs world-mutation budget separation. Production defaults remain Group 64 / prefetch 2.
