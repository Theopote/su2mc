# Phase 2.2.3c WAL performance baseline

Synthetic bind + scene checkpoint + full ACK drain. `persist_bytes` = snapshot+backup+wal. Hot-path `wal_scan_calls` must stay 0 during drain.

| N | batches | wall_ms | snapshot_calls | wal_calls | wal_scan_calls | wal_fsync_ms | wal_encode_ms | wal_write_ms | compact_ms | persist_ms | persist_bytes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 20 | 324.4 | 0 | 40 | 0 | 82.729 | 55.738 | 4.142 | 0.0 | 197.733 | 720,332 |
| 100,000 | 196 | 5603.7 | 3 | 392 | 0 | 811.069 | 232.793 | 43.078 | 2376.473 | 1931.152 | 44,774,910 |

Default unittest writes `.su2mc/perf-baseline-latest.json` only. Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this document. `SU2MC_PERF_LARGE=1` adds a 500k full ACK drain.
