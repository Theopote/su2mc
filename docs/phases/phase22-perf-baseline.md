# Phase 2.2.1 Core performance baseline

Synthetic bind + full ACK drain (batch size 512). Measurement only — no latency SLO.

| N | batches | wall_ms | requeue_ms | requeue_calls | persist_ms | persist_calls | persist_bytes |
|---|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 20 | 964.8 | 57.254 | 21 | 857.09 | 41 | 25,401,500 |
| 100,000 | 196 | 47617.5 | 6158.937 | 197 | 39858.098 | 393 | 2,471,072,557 |

Run with `SU2MC_PERF_LARGE=1` to include 500k/1M single requeue+persist samples.
