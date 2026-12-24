# Phase 2.2.2 incremental queue baseline

Synthetic bind + full ACK drain after incremental dispatch queue. Frozen Phase 2.2.1 numbers remain in `phase22-perf-baseline.md`.

## Before / after (100k blocks)

| Metric | Phase 2.2.1 (full requeue each ACK) | Phase 2.2.2 (local update) |
|---|---:|---:|
| Full queue rebuilds during drain | 197 | 0 |
| Local queue updates during drain | n/a | 196 |
| Queue compute time | 6,158.9 ms | 44.2 ms |
| Persist time | 39,858.1 ms | 46,510.1 ms |
| Wall time | 47,617.5 ms | 48,581.8 ms |

Persist still dominates wall time; this phase only removes ACK full-scans. Persistence architecture is Phase 2.2.3.

## Latest capture

| N | batches | wall_ms | requeue_ms | requeue_calls | queue_update_ms | queue_update_calls | persist_ms | persist_calls | persist_bytes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 20 | 743.2 | 0.0 | 0 | 3.03 | 20 | 690.459 | 40 | 25,403,534 |
| 100,000 | 196 | 48581.8 | 0.0 | 0 | 44.228 | 196 | 46510.069 | 392 | 2,471,099,895 |

Default unittest writes `.su2mc/perf-baseline-latest.json` only and does not rewrite `phase22-perf-baseline.md`. Set `SU2MC_PERF_WRITE_DOCS=1` to refresh this comparison document.
