# Phase 2.3d.2 — Undo Performance Matrix (U12 / 0.10.22)

Defaults: `WAL_GROUP=64`, prefetch=2, maxTickets=3, mutate budget 2 ms. Production defaults unchanged.

Modes: `fast_drain` = tick + Worker drain; `production_real_tick` = one undoTick per client waitTick without per-tick drain; `fast_drain_cold` = unload targets before undo.

Measured under `SU2MC_MC_PERF=1` (+ `SU2MC_MC_PERF_LARGE=1` for 100k / Real Tick 10k).

| scene | mode | targets | wall_s | mut/s | world_mutations | recovered_air | owned_cleared | remaining | notice_pos | tick_p95 | tick_p99 | tick_max | mspt_p95 | bridge_p95 | notice_bytes | wal_bytes | total_persist | chunk_waits | residual_tickets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S6_undo_subset | fast_drain | 512 | 0.05 | 10240.0 | 512 | 0 | 512 | 0 | 512 | 1.07 | 1.07 | 1.07 | 0.0 | 0.0 | 5288 | 255360 | 335799 | 0 | 0 |
| S6_undo_large | fast_drain | 2048 | 0.151 | 13562.914 | 2048 | 0 | 2048 | 0 | 2048 | 0.627 | 1.667 | 1.667 | 0.0 | 0.0 | 21704 | 1023707 | 1344919 | 0 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 1.256 | 7961.783 | 10000 | 0 | 10000 | 0 | 10000 | 4.469 | 6.077 | 180.572 | 0.0 | 0.0 | 129016 | 5096930 | 6753926 | 1 | 0 |
| S-U3_100k_fast | fast_drain | 100000 | 9.411 | 10625.863 | 100000 | 0 | 100000 | 0 | 100000 | 4.054 | 5.123 | 52.593 | 0.0 | 0.0 | 1401416 | 51604132 | 72861135 | 1 | 0 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 0.958 | 10438.413 | 10000 | 0 | 10000 | 0 | 10000 | 4.126 | 6.229 | 37.854 | 0.0 | 0.0 | 140136 | 5130290 | 6831772 | 1 | 0 |
| S-U5_player_edit | correctness | 10000 | 0.659 | 14280.728 | 9411 | 0 | 9411 | 0 | 9411 | 0.576 | 3.067 | 6.091 | 0.0 | 0.0 | 130835 | 5062205 | 6707501 | 0 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.222 | 4504.505 | 1000 | 0 | 1000 | 0 | 1000 | 3.833 | 72.269 | 72.269 | 0.0 | 0.0 | 13816 | 509328 | 679522 | 1 | 0 |
| S-U1 | production_real_tick | 1000 | 4.79 | 208.768 | 1000 | 0 | 1000 | 0 | 1000 | 3.721 | 6.496 | 6.496 | 0.0 | 0.0 | 13816 | 509328 | 679522 | 1 | 0 |
| S-U2 | production_real_tick | 10000 | 20.766 | 481.556 | 10000 | 0 | 10000 | 0 | 10000 | 5.595 | 7.29 | 44.623 | 0.0 | 0.0 | 139016 | 5126930 | 6823929 | 1 | 0 |

`world_mutations` = successful setBlockState; `recovered_air` = already-air ownership recoveries; `owned_cleared` / `remaining` are ownership outcomes. Throughput uses world_mutations when > 0.
