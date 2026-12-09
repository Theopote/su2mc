# Phase 2.3d.1 Wave B — Performance Notes (through K06 / 0.10.15)

Version **0.10.15**. `chunk_wait_ticks` uses SyncBridge `notePerfTick` / tick seq (K04). Primary A/B/D layouts are **chunk-major** (K05); S4 nearby remains row-major thrash.

## Defaults (provisional)

| Parameter | Value |
| --- | --- |
| Focus | 1 |
| Prefetch | 2 |
| Max tickets | 3 |
| WAL Group | 64 (128 remains validation candidate) |

## Harness

| ID | Gate | Notes |
| --- | --- | --- |
| J08 A0–A3 | `SU2MC_MC_PERF=1` | cold 10k FD chunk-major |
| J09 B | PERF → RT 1k; `SU2MC_MC_PERF_LARGE=1` → RT 10k | Group 64/128/256 |
| J10 D | LARGE | 100k cold A2 |

Fast Drain force-loads tickets in the pump — use Real Tick / LARGE for prefetch wall-time claims. Ticket peaks on A0–A3 still prove the window size.
