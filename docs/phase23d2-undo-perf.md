# Phase 2.3d.2 — Undo Performance Matrix (U12 / 0.10.21)

Defaults: `WAL_GROUP=64`, prefetch=2, maxTickets=3. Production defaults unchanged.

Modes: `fast_drain` = tick + Worker drain; `production_real_tick` = one undoTick per client waitTick without per-tick drain; `fast_drain_cold` = unload targets before undo.

Measured under `SU2MC_MC_PERF=1` + `SU2MC_MC_PERF_LARGE=1` + `SU2MC_MC_PERF_WRITE_DOCS=1` (2026-12-09).

| scene | mode | targets | wall_s | removed/s | undo_removed | undo_preserved | owned_cleared | remaining | notice_pos | tick_p95 | tick_p99 | tick_max | notice_bytes | wal_bytes | total_persist | chunk_waits | residual_tickets |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S-U1 | production_real_tick | 1000 | 3.348 | 298.686 | 1000 | 0 | 1000 | 0 | 1000 | 4.757 | 6.203 | 6.203 | 13816 | 509328 | 679522 | 1 | 0 |
| S-U2 | production_real_tick | 10000 | 30.46 | 328.299 | 10000 | 0 | 10000 | 0 | 10000 | 4.206 | 6.058 | 428.598 | 139016 | 5126930 | 6823929 | 1 | 0 |
| S-U2_10k_fast | fast_drain | 10000 | 0.927 | 10787.487 | 10000 | 0 | 10000 | 0 | 10000 | 4.829 | 7.538 | 24.708 | 129016 | 5096930 | 6753926 | 1 | 0 |
| S-U3_100k_fast | fast_drain | 100000 | 8.596 | 11633.318 | 100000 | 0 | 100000 | 0 | 100000 | 4.53 | 6.091 | 53.947 | 1401416 | 51604132 | 72861135 | 1 | 0 |
| S-U4_10k_cold | fast_drain_cold | 10000 | 0.881 | 11350.738 | 10000 | 0 | 10000 | 0 | 10000 | 4.548 | 5.972 | 32.222 | 140136 | 5130290 | 6831772 | 1 | 0 |
| S-U5_player_edit | correctness | 10000 | 0.7 | 13444.286 | 9411 | 589 | 9411 | 0 | 9411 | 0.661 | 3.118 | 6.162 | 130835 | 5062205 | 6707501 | 0 | 0 |
| S-U6_1k_slow_disk | fault_inject | 1000 | 0.148 | 6756.757 | 1000 | 0 | 1000 | 0 | 1000 | 5.856 | 7.301 | 7.301 | 13816 | 509328 | 679522 | 1 | 0 |

`undo_removed` / `undo_preserved` come from SyncBridge counters; `owned_cleared` / `remaining` are ownership outcomes; `notice_pos` is the final Notice position count. These are not interchangeable.

## Related gates

Local reliability U42–U54, chunk-ordered undo + prefetch (U08), Notice once from RESULT (U09) ship with **0.10.21**. See `docs/phase23d2-undo-crash-safety.md`.
