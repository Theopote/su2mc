# Phase 2.3d.2 — Undo Performance Matrix (U12 / 0.10.20)

Defaults: `WAL_GROUP=64`, prefetch=2, maxTickets=3. Production defaults unchanged.

Measured rows are written under `SU2MC_MC_PERF=1` / `SU2MC_MC_PERF_LARGE=1` (+ `SU2MC_MC_PERF_WRITE_DOCS=1` to refresh this file from GameTest).

## Scenarios

| ID | Blocks | Mode | Notes |
| --- | ---: | --- | --- |
| S-U1 | 1k | Real Tick | `McPerfBaseline.runRealTickUndo` |
| S-U2 | 10k | Real Tick / Fast Drain | Real Tick under `SU2MC_MC_PERF_LARGE` |
| S-U3 | 100k | Fast Drain | Large env only |
| S-U4 | 10k | Fast Drain cold | No preload; chunk-major layout |
| S-U5 | 10k | Correctness | Player dirt edits every 17th block preserved |
| S-U6 | 1k | Fault inject | `PersistenceIoFault.delayNextForces` once |

## Metrics recorded

- removed / cleared count, wall seconds, undo blocks/s
- `undo_tick_ms` P95/P99 (and max)
- WAL / Notice / total persist bytes
- `chunk_wait_ticks`, `chunk_active_tickets_max`, residual tickets after drain

## Optional Group contrast

After baseline, Group 128/256 may be compared via existing `setWalGroupForTest` helpers — do not change production default (64).

## Related gates

Local reliability U42–U48, chunk-ordered undo + prefetch (U08), Notice once from RESULT (U09) ship with **0.10.20**. See `docs/phase23d2-undo-crash-safety.md`.
