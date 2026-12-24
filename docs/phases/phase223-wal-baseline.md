# Phase 2.2.3c WAL performance baseline

Synthetic bind + scene checkpoint + full ACK drain. `persist_bytes` = snapshot+backup+wal. `storage_ms`/`storage_bytes` = persist + compact. Hot-path `wal_scan_calls` must stay 0 during drain.

| N | batches | wall_ms | snapshot_calls | wal_calls | wal_scan_calls | wal_fsync_ms | wal_encode_ms | wal_write_ms | compact_ms | persist_ms | storage_ms | persist_bytes | storage_bytes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 20 | 204.0 | 0 | 40 | 0 | 76.035 | 19.92 | 2.746 | 0.0 | 130.645 | 130.645 | 720,332 | 720,332 |
| 100,000 | 196 | 3180.0 | 3 | 392 | 0 | 663.134 | 198.836 | 34.612 | 534.48 | 1582.68 | 2117.16 | 44,775,199 | 51,952,737 |
| 500,000 | 977 | 34448.8 | 15 | 1954 | 0 | 3464.311 | 1058.929 | 178.431 | 2959.261 | 14670.048 | 17629.309 | 992,682,957 | 1,029,008,392 |

Default unittest writes `.su2mc/perf-baseline-latest.json` only. Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this document. `SU2MC_PERF_LARGE=1` adds a 500k full ACK drain.
