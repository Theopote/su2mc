# Phase 2.3a Minecraft client performance baseline

Synthetic batches through production `SyncBridge.acceptBatch` / `applyTick`.

| scene | targets | wall_s | blocks/s | state_writes | state_bytes | tick_max_ms | tick_p95 | owned_encode_sum | prepare_wal_calls | chunk_waits |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| S1_1k_loaded | 1000 | 0.242 | 4136.604 | 4 | 443016 | 12.536 | 11.241 | 0.835 | 20 | 0 |
| S2_10k_loaded | 10000 | 1.481 | 6752.277 | 40 | 25616241 | 20.161 | 11.58 | 25.884 | 193 | 0 |
| S5_material_replace | 1000 | 0.248 | 8049.722 | 8 | 1003737 | 7.274 | 6.453 | 0.41 | 44 | 0 |
| S6_undo_subset | 512 | 0.061 | 8431.884 | 2 | 166732 | 5.326 | 5.326 | 0.037 | 10 | 0 |
| S4_nearby_unloaded | 256 | 0.279 | 916.691 | 2 | 85209 | 9.472 | 9.472 | 0.011 | 7 | 5 |

## Decision (T12)

Measured `apply_tick_ms` max exceeds the nominal 2 ms budget; WAL/undo/state disk work is not interruptible. Phase **2.3b** should implement ownership incremental persistence (eliminate full `ownedJson` on every batch boundary). Ordered async disk I/O remains Phase **2.3c**.

Default CI runs S1 (~1k) + PREPARED chunk recheck. `SU2MC_MC_PERF=1` adds 10k / material replace / undo subset / nearby unloaded (`chunk_wait_ticks`); `SU2MC_MC_PERF_LARGE=1` adds 100k / far distant.
