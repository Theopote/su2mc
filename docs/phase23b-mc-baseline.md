# Phase 2.3b — Ownership incremental persistence

## Goals

| Metric | Target | Latest PERF |
|--------|--------|-------------|
| Full `owned` snapshots on routine batch boundaries | **0** | see `full_owned_snapshots` in JSON |
| 10k cumulative lean `state_write_bytes` | ≥80% below 25,616,241 | **2,141,905** (~91.6% ↓) |
| Recovery / player protection | No regression | GameTest green |
| Sync disk `force` | Retained | yes |

Phase **2.3b.1** adds `total_persist_bytes` (= state + owned checkpoint + batch WAL + compact + undo log + undo notice). Lean `state_write_bytes` alone cleared the 80% bar vs 2.3a; full-system acceptance uses `total_persist_bytes`.

## Architecture

- Lean `su2mc-state.json`: metadata + `owned_checkpoint_lsn` + optional pending (no full owned on hot path).
- Batch WAL: `batch_begin` → `prepare` → `result` (+ `owned_set` / `owned_remove`) → `batch_commit`.
- Periodic `su2mc-owned.json` (+ `.bak`): every 128 batches or 16 MiB WAL, and on undo / recovery / metadata save.

## Benchmark modes

| Mode | Meaning |
|------|---------|
| `fast_drain` | Tight `applyTick` loop — synthetic throughput |
| `real_tick` | One `applyTick` per client `waitTick` |

Ideal upper bound: WAL_GROUP=64 × 20 TPS ≈ 1280 ops/s. P95/P99 = last ≤1024 samples.

## Latest Fast Drain table

| scene | mode | targets | wall_s | blocks/s | state_writes | state_bytes | tick_max | tick_p95 | tick_p99 | prepare_wal | result_wal | undo_force | chunk_waits |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | fast_drain | 1000 | 0.246 | 4062.773 | 4 | 213375 | 13.415 | 11.084 | 13.415 | 19 | 20 | 18 | 0 |
| S2_10k_loaded | fast_drain | 10000 | 1.227 | 8150.821 | 40 | 2141905 | 7.866 | 6.714 | 7.45 | 211 | 214 | 194 | 0 |
| S5_material_replace | fast_drain | 1000 | 0.127 | 7860.405 | 4 | 214490 | 7.53 | 7.013 | 7.53 | 23 | 23 | 21 | 0 |
| S6_undo_subset | fast_drain | 512 | 0.038 | *(undo)* | 5 | 81745 | — | — | — | 0 | 0 | 8 | 0 |
| S4_nearby_unloaded | fast_drain | 64 | 0.01 | 6210.035 | 2 | 14318 | 7.157 | 7.157 | 7.157 | 2 | 2 | 1 | 0 |

## Old vs new (10k)

| era | full owned embeds / routine | state_write_bytes |
|-----|----------------------------:|------------------:|
| 2.3a | 40 (prepare+clear × batches) | 25,616,241 |
| 2.3b | 0 on routine boundaries | 2,141,905 |

## 100k note (2.3b.2 / T12)

Run GameTest with `SU2MC_MC_PERF_LARGE=1` to emit `S3_100k_loaded` into the phase23a writer. Compare `total_persist_bytes` / `owned_checkpoint_write_bytes` (not disk occupancy) against the 10k lean baseline above. Narrative acceptance stays here; recovery-boundary exit gates are in `phase23b2-recovery.md`.

## Decision

Sync `force` remains on the server thread. Ordered async disk I/O is **Phase 2.3c**.
