# Phase 2.3d.1 Wave B — Performance Notes (J08–J10)

Version **0.10.14**. Prior 0.10.10 / 0.10.11 / 0.10.13 numbers are **reference only**.
`chunk_wait_ticks` after J07 is **not comparable** to the historical 2,974 count (deduped by SyncBridge tick seq).
`chunk_load_latency_ms` = first observed loaded time (not Future completion).

## Reference baselines (not this build)

| Metric | Prior report |
| --- | --- |
| Distant chunk `applyTick` Max | 57.059 ms |
| 100k chunk wait count | 2,974 (old wait-check style) |
| 100k Fast Drain | 19.682 s |
| 1k Real Tick throughput | 277/s |

## Experiment matrix (harness)

| ID | Scene | Mode | Gate |
| --- | --- | --- | --- |
| J08 A0–A3 | 10k continuous **cold** (`preload=false`), Group 64 | Fast Drain + scheduler | `SU2MC_MC_PERF=1` |
| J09 B | Cold Real Tick, prefetch=2 / max=3 | Group 64/128/256 | PERF → 1k; `SU2MC_MC_PERF_LARGE=1` → 10k |
| J10 D | 100k cold-ish, A2 / Group 64 | Fast Drain | `SU2MC_MC_PERF_LARGE=1` |

Fast Drain force-loads ticketed chunks in the test pump, so **prefetch wall-time gains are muted** there; `chunk_active_tickets_max` still proves the window size. Prefer Real Tick / LARGE for scheduling benefit.

## How to measure

```text
cd mc-mod
set SU2MC_MC_PERF=1
.\gradlew.bat runPanelGameTest --no-daemon -I ../tools/panel-smoke/smoke.gradle
set SU2MC_MC_PERF_LARGE=1
```

## I12 / J10 default decision — provisional

Cold Fast Drain A cells do **not** show a clear stable win for A3 over A2 (A0 can look “faster” under force-load). Real Tick 1k Group contrast favors 128 in one run but is noisy. **Provisional production defaults** (not labeled “winner”):

| Parameter | Value |
| --- | --- |
| Focus | 1 |
| Prefetch | 2 |
| Max tickets | 3 |
| WAL Group | 64 |

## Measured results (local `SU2MC_MC_PERF=1`, 2026-12-09)

| Cell | Wall s | wait_ticks | load_ms | hold_ms | tickets_max | blocks/s | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| A0 | 2.119 | 1 | 0.002 | 3.8 | **1** | 4719 | cold 10k FD — J01 window size OK |
| A1 | 2.710 | 1 | 0.0 | 8.9 | **2** | 3690 | cold 10k FD |
| A2 | 2.516 | 1 | 0.0 | 10.8 | **3** | 3975 | **provisional default** |
| A3 | 2.292 | 1 | 0.0 | 13.1 | **4** | 4362 | cold 10k FD |
| B0 RT | 2.937 | 1 | 0.0 | 423 | 3 | 341 | cold RT 1k Group 64 |
| B1 RT | 1.879 | 1 | 0.0 | 334 | 3 | 532 | cold RT 1k Group 128 |
| B2 RT | 2.446 | 1 | 0.056 | 333 | 3 | 409 | cold RT 1k Group 256 |
| D | — | — | — | — | — | — | requires `SU2MC_MC_PERF_LARGE=1` |

J01 confirmation: A0–A3 `chunk_active_tickets_max` matches 1/2/3/4 (prefetch candidates are no longer fully filtered).
