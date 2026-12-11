# Phase 2.3d.2 — Undo Performance Matrix (U12 / 0.10.22)

Defaults: `WAL_GROUP=64`, prefetch=2, maxTickets=3, mutate budget 2 ms. Production defaults unchanged.

Modes: `fast_drain` = tick + Worker drain; `production_real_tick` = one undoTick per client waitTick without per-tick drain; `fast_drain_cold` = unload targets before undo.

Measured under `SU2MC_MC_PERF=1` (+ `SU2MC_MC_PERF_LARGE=1` for 100k / Real Tick 10k).

| scene | mode | targets | wall_s | mut/s | world_mutations | recovered_air | owned_cleared | remaining | notice_pos | tick_p95 | tick_p99 | tick_max | mspt_p95 | bridge_p95 | notice_bytes | wal_bytes | total_persist | chunk_waits | residual_tickets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S6_undo_subset | fast_drain | 512 | 0.048 | 10666.667 | 512 | 0 | 512 | 0 | 512 | 1.657 | 1.657 | 1.657 | N/A | N/A | 5288 | 211808 | 292247 | 0 | 0 |
| S6_undo_large | fast_drain | 2048 | 0.144 | 14222.222 | 2048 | 0 | 2048 | 0 | 2048 | 0.626 | 1.908 | 1.908 | N/A | N/A | 21704 | 848288 | 1169498 | 0 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 1.071 | 9337.068 | 10000 | 0 | 10000 | 0 | 10000 | 4.58 | 6.594 | 44.967 | N/A | N/A | 129016 | 4208050 | 5865046 | 1 | 0 |
| S-U3_100k_fast | fast_drain | 100000 | 9.438 | 10595.465 | 100000 | 0 | 100000 | 0 | 100000 | 4.055 | 4.946 | 56.981 | N/A | N/A | 1401416 | 42502852 | 63759855 | 1 | 0 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 1.282 | 7800.312 | 10000 | 0 | 10000 | 0 | 10000 | 4.381 | 7.931 | 23.365 | N/A | N/A | 140136 | 4230290 | 5931772 | 1 | 0 |
| S-U5_player_edit | correctness | 10000 | 0.644 | 14613.354 | 9411 | 0 | 9411 | 0 | 9411 | 0.638 | 2.521 | 5.966 | N/A | N/A | 130835 | 4216270 | 5861566 | 0 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.152 | 6578.947 | 1000 | 0 | 1000 | 0 | 1000 | 3.173 | 4.724 | 4.724 | N/A | N/A | 13816 | 420648 | 590842 | 1 | 0 |
| S-U1 | production_real_tick | 1000 | 4.024 | 248.509 | 1000 | 0 | 1000 | 0 | 1000 | 2.483 | 6.542 | 6.542 | 1.041 | N/A | 13816 | 420648 | 590842 | 1 | 0 |
| S-U2 | production_real_tick | 10000 | 20.916 | 478.103 | 10000 | 0 | 10000 | 0 | 10000 | 4.411 | 6.074 | 7.726 | 2.184 | N/A | 139016 | 4228050 | 5925049 | 1 | 0 |
| L23_100k_RT_undo | production_real_tick | 100000 | 860.197 | 116.252 | 100000 | 0 | 100000 | 0 | 100000 | 3.56 | 7.021 | 60.547 | 3.33 | N/A | 1464936 | 42629892 | 64195378 | 1 | 0 |

`world_mutations` = successful setBlockState; `recovered_air` = already-air ownership recoveries; `owned_cleared` / `remaining` are ownership outcomes. `mutations_per_s` uses world_mutations only (no owned_cleared fallback). Missing MSPT/bridge metrics render as `N/A`.
