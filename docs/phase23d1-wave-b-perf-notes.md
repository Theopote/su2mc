# Minecraft client performance baseline (Phase 2.3)

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.214 | 4665.4 | 431750 | 913024 | 3.969 | 2.272 | 0.0 | 427787 | 0 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 0.916 | 10917.989 | 4338952 | 9212028 | 2.924 | 1.832 | 0.0 | 4328154 | 0 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.093 | 10776.152 | 444882 | 957273 | 2.203 | 1.836 | 0.0 | 457926 | 0 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.05 | 10240.0 | 53589 | 335796 | 0.0 | 0.0 | 2.493 | 255360 | 23 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.014 | 4695.456 | 28887 | 59831 | 1.911 | 1.911 | 0.0 | 27466 | 0 | 0 |
| E12_group_32 | fast_drain | 1000 | 0.151 | 6635.823 | 431754 | 915032 | 2.613 | 0.348 | 0.0 | 429791 | 0 | 0 |
| E12_group_64 | fast_drain | 1000 | 0.085 | 11712.112 | 431754 | 915032 | 2.618 | 1.762 | 0.0 | 429791 | 0 | 0 |
| E12_group_128 | fast_drain | 1000 | 0.059 | 16815.54 | 433764 | 922046 | 2.589 | 2.589 | 0.0 | 433795 | 0 | 0 |
| E12_group_256 | fast_drain | 1000 | 0.043 | 23203.794 | 433764 | 922046 | 2.515 | 2.515 | 0.0 | 433795 | 0 | 0 |
| J08_A_prefetch_0 | fast_drain | 10000 | 2.918 | 3426.775 | 4369392 | 9287768 | 200.809 | 16.274 | 0.0 | 4358354 | 0 | 29 |
| J08_A_prefetch_1 | fast_drain | 10000 | 2.892 | 3457.831 | 4369392 | 9287768 | 204.757 | 15.944 | 0.0 | 4358354 | 0 | 20 |
| J08_A_prefetch_2 | fast_drain | 10000 | 2.835 | 3527.388 | 4389452 | 9337828 | 212.467 | 18.691 | 0.0 | 4378354 | 0 | 20 |
| J08_A_prefetch_3 | fast_drain | 10000 | 2.972 | 3365.153 | 4389452 | 9337828 | 239.104 | 19.873 | 0.0 | 4378354 | 0 | 20 |
| J09_B_fastdrain_group_64 | fast_drain | 10000 | 2.971 | 3365.526 | 4389572 | 9398068 | 208.744 | 18.292 | 0.0 | 4438474 | 0 | 20 |
| J09_B_fastdrain_group_128 | fast_drain | 10000 | 2.199 | 4548.298 | 4389612 | 9418148 | 40.089 | 19.765 | 0.0 | 4458514 | 0 | 20 |
| J09_B_fastdrain_group_256 | fast_drain | 10000 | 2.163 | 4623.073 | 4389612 | 9418148 | 193.444 | 19.948 | 0.0 | 4458514 | 0 | 20 |
| J10_D_100k | fast_drain | 100000 | 27.827 | 3593.664 | 43894097 | 107414734 | 214.933 | 21.645 | 0.0 | 44775251 | 13045364 | 196 |
| S3_100k_loaded | fast_drain | 100000 | 10.182 | 9821.208 | 43605992 | 106044945 | 2.806 | 1.765 | 0.0 | 43890119 | 12990790 | 813 |
| S4_distant_chunks | fast_drain | 2048 | 0.498 | 4116.409 | 894620 | 1896983 | 35.527 | 16.728 | 0.0 | 887653 | 0 | 6 |
| S6_undo_large | fast_drain | 2048 | 0.145 | 14124.138 | 212377 | 1344916 | 0.0 | 0.0 | 1.829 | 1023707 | 24 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 0.927 | 10787.487 | 1079076 | 6753926 | 0.0 | 0.0 | 24.708 | 5096930 | 24 | 1 |
| S-U3_100k_fast | fast_drain | 100000 | 8.596 | 11633.318 | 11003890 | 72861135 | 0.0 | 0.0 | 53.947 | 51604132 | 4250417 | 1 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 0.881 | 11350.738 | 1101322 | 6831772 | 0.0 | 0.0 | 32.222 | 5130290 | 24 | 1 |
| S-U5_player_edit | correctness | 10000 | 0.7 | 13444.286 | 1034419 | 6707501 | 0.0 | 0.0 | 6.162 | 5062205 | 33531 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.148 | 6756.757 | 110675 | 679522 | 0.0 | 0.0 | 7.301 | 509328 | 23 | 1 |
| RT_1k_real_tick | real_tick | 1000 | 3.733 | 267.872 | 431540 | 912499 | 4.556 | 3.785 | 0.0 | 427577 | 0 | 0 |
| J09_B_group_64 | real_tick | 10000 | 29.477 | 339.249 | 4368588 | 9285848 | 384.064 | 4.985 | 0.0 | 4357610 | 0 | 20 |
| J09_B_group_128 | real_tick | 10000 | 27.2 | 367.647 | 4409512 | 9387888 | 36.785 | 7.313 | 0.0 | 4398354 | 0 | 20 |
| J09_B_group_256 | real_tick | 10000 | 18.793 | 532.11 | 4429572 | 9437948 | 53.487 | 10.333 | 0.0 | 4418354 | 0 | 20 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.

## E12 WAL group contrast

Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.


## Notes

Fast Drain ≠ in-game 20 TPS generation speed or full server MSPT. `RT_*` rows (when present) are Real Tick samples under `SU2MC_MC_PERF=1`.

## Decision

Phase **2.3c wrap-up** / **0.10.11**: FORCE_RETRY_PENDING, gate terminated-only, reconnect disk handoff, task LSN ranges, Checkpoint/Compact/BEGIN without hot-path join. Undo crash window remains **2.3d**.
