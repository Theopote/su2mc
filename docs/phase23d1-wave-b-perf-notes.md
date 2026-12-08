# Phase 2.3d.1 Wave B — Performance Notes (H04/H05)

Version **0.10.13**. These are measurement instructions and targets for Wave B.
Prior 0.10.10 / 0.10.11 numbers are **reference only** — not claimed as 0.10.13 results.

## Reference baselines (not this build)

| Metric | Prior report |
| --- | --- |
| Distant chunk `applyTick` Max | 57.059 ms |
| 100k chunk wait count | 2,974 |
| 100k Fast Drain | 19.682 s |
| 1k Real Tick throughput | 277/s |

## Wave B targets

| Metric | Target |
| --- | --- |
| Chunk wait time | ≥30% lower vs same-condition baseline |
| Duplicate ticket requests | Clearly reduced |
| Distant Max | Below prior baseline |
| 10k Real Tick | Measure Group **64 / 128 / 256** (default stays 64) |
| Active import tickets | ≤ 3 |
| Tickets after world exit | 0 |
| Ownership consistency | No regression |

## How to measure

```text
# Panel / McPerfBaseline scenes (from mc-mod with Java 25):
.\gradlew.bat runPanelGameTest --no-daemon -I ../tools/panel-smoke/smoke.gradle

# Optional env for Minecraft-side histograms:
set SU2MC_MC_PERF=1
```

Record from `McPerfStats.snapshot()` / baseline report columns:

- `chunk_wait_ticks`, `chunk_wait_checks`
- `chunk_ticket_requests`, `chunk_ticket_releases`, `chunk_reload_count`
- `chunk_prefetch_hits`, `chunk_active_tickets_max`, `chunk_load_latency_ms`
- Real Tick throughput for Group 64/128/256 on the same model

## Status

Implementation landed in `0.10.13` (scheduler window + counters). Fill measured tables here after a same-environment Real Tick / 100k run; do not copy Wave A packaging CI timings as performance proof.
