# Minecraft client performance baseline (Phase 2.3)

> Latest 2.3c.3 / 0.10.10 Fast Drain + E12 group contrast: [`phase23c3-checkpoint-async-perf.md`](phase23c3-checkpoint-async-perf.md). Narrative comparison remains in [`phase23b-mc-baseline.md`](phase23b-mc-baseline.md).

Fast Drain = tight `applyTick` loop (not in-game blocks/s). Real Tick = one `applyTick` per client `waitTick`. P95/P99 use the last ≤1024 samples; avg/max cover the full scene.

| scene | mode | targets | wall_s | blocks/s | state_bytes | total_persist | tick_max | tick_p95 | undo_tick_max | wal_bytes | cp_bytes | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.235 | 4250.031 | 431748 | 913010 | 2.998 | 2.677 | 0.0 | 427779 | 0 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 0.99 | 10103.308 | 4338212 | 9210088 | 2.869 | 1.935 | 0.0 | 4327354 | 0 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.092 | 10845.822 | 444880 | 957259 | 2.343 | 1.813 | 0.0 | 457918 | 0 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.042 | 12190.476 | 53731 | 143596 | 0.0 | 0.0 | 11.214 | 43620 | 2 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.013 | 4907.599 | 28887 | 59831 | 2.267 | 2.267 | 0.0 | 27466 | 0 | 0 |
| E12_group_32 | fast_drain | 1000 | 0.163 | 6145.273 | 431752 | 915018 | 2.846 | 0.435 | 0.0 | 429783 | 0 | 0 |
| E12_group_64 | fast_drain | 1000 | 0.098 | 10179.319 | 431752 | 915018 | 2.254 | 2.172 | 0.0 | 429783 | 0 | 0 |
| E12_group_128 | fast_drain | 1000 | 0.065 | 15493.475 | 433762 | 922032 | 2.203 | 2.203 | 0.0 | 433787 | 0 | 0 |
| E12_group_256 | fast_drain | 1000 | 0.045 | 22438.177 | 433762 | 922032 | 2.624 | 2.624 | 0.0 | 433787 | 0 | 0 |
| S3_100k_loaded | fast_drain | 100000 | 19.682 | 5080.881 | 43604047 | 101689567 | 12.305 | 0.25 | 0.0 | 43887583 | 8641161 | 2974 |
| S4_distant_chunks | fast_drain | 2048 | 1.336 | 1532.502 | 894620 | 1896983 | 57.059 | 3.294 | 0.0 | 887653 | 0 | 181 |
| S6_undo_large | fast_drain | 2048 | 0.148 | 13837.838 | 213492 | 852560 | 0.0 | 0.0 | 13.521 | 175723 | 2 | 0 |

Ideal scheduling upper bound (WAL_GROUP=64 × 20 TPS) ≈ 1280 ops/s if every tick completes a full group.

`total_persist_bytes` = state + owned checkpoint + batch WAL (+compact) + undo log + undo notice.

## E12 WAL group contrast

Rows `E12_group_*` (when `SU2MC_MC_PERF=1`) compare Fast Drain 1k at groups 32/64/128/256 via `SyncBridge.setWalGroupForTest`.

## Decision

Phase **2.3c.3** / **0.10.10**: WAL outcome hardening, archive gate, durable LSN, checkpoint/compact Worker. Undo crash window remains **2.3d**.
