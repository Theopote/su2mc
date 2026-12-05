# Phase 2.2.3b Batch/ACK WAL baseline

Synthetic bind + full ACK drain with production `batch_issued` / `batch_ack` WAL. `persist_bytes` here is snapshot+backup+wal (not apples-to-apples with Phase 2.2.1 full-snapshot-only `persist_bytes`). Prefer `snapshot_bytes` / `wal_bytes` deltas.

| N | batches | wall_ms | requeue_ms | queue_update_ms | snapshot_calls | snapshot_bytes | wal_calls | wal_bytes | persist_ms | persist_bytes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 20 | 1219.9 | 0.0 | 6.08 | 0 | 0 | 40 | 720,332 | 1136.073 | 720,332 |
| 100,000 | 196 | 39659.5 | 0.0 | 59.916 | 3 | 20,794,585 | 392 | 7,301,962 | 37453.021 | 40,584,414 |

Default unittest writes `.su2mc/perf-baseline-latest.json` only. Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this comparison document.
