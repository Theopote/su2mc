# Phase 2.3d.1 Wave B — Performance Notes (I09–I12)

Version **0.10.13** wrap-up. Prior 0.10.10 / 0.10.11 numbers are **reference only**.
`chunk_wait_ticks` after I07 is **not comparable** to the historical 2,974 count.

## Reference baselines (not this build)

| Metric | Prior report |
| --- | --- |
| Distant chunk `applyTick` Max | 57.059 ms |
| 100k chunk wait count | 2,974 (old wait-check style) |
| 100k Fast Drain | 19.682 s |
| 1k Real Tick throughput | 277/s |

## Experiment A — preload quantity (WAL Group fixed = 64)

Use `SyncBridge.replaceChunkImportsForTest(new ChunkImportScheduler(maxTickets, prefetch))`.

| ID | Focus | Prefetch | Max tickets |
| --- | --- | --- | --- |
| A0 | 1 | 0 | 1 |
| A1 | 1 | 1 | 2 |
| A2 | 1 | 2 | 3 |
| A3 | 1 | 3 | 4 |

## Experiment B — WAL Group (winning A config)

Use `SyncBridge.setWalGroupForTest(size)`.

| ID | WAL Group |
| --- | --- |
| B0 | 64 |
| B1 | 128 |
| B2 | 256 |

Scenes per cell: loaded Fast Drain 1k under `SU2MC_MC_PERF=1` (`I09_A_prefetch_*`, `I09_B_group_*` in McPerfBaseline). Record wall time, `chunk_wait_ticks` (I07), `chunk_load_latency_ms`, `chunk_ticket_hold_ms`, `chunk_ticket_requests` / `releases`, `chunk_active_tickets_max`, blocks/s.

## How to measure

```text
cd mc-mod
# Java 25
set SU2MC_MC_PERF=1
.\gradlew.bat runPanelGameTest --no-daemon -I ../tools/panel-smoke/smoke.gradle
```

Rows land in `mc-baseline-latest.json` / phase23c3-wrapup-perf writer; copy A/B cells into the table below when refreshing this note.

## I12 default decision (this wrap-up)

No same-environment matrix yet overturned A2. **Production defaults remain**:

| Parameter | Value |
| --- | --- |
| Focus | 1 |
| Prefetch | 2 |
| Max tickets | 3 |
| WAL Group | 64 |

Rationale: A2 matches Wave B ticket budget (1 focus + 2 prefetch); Group 64 is the Wave A production default with no user panel knob. Prefer stability over speculative A3/B2 until Real Tick / unloaded scenes show a clear win.

No user-facing scheduler settings. Do not change Core `_queue_key`.

## Measured results

Harness cells (`I09_A_*` / `I09_B_*`) are emitted when `SU2MC_MC_PERF=1`. Default CI GameTest keeps S1 + PREPARED only (fast gate). Fill numeric cells from a local `SU2MC_MC_PERF=1` run when comparing machines.

| Cell | Wall s | wait_ticks | load_ms | hold_ms | tickets_max | blocks/s | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- |
| A0 | — | — | — | — | ≤1 | — | harness: `I09_A_prefetch_0` |
| A1 | — | — | — | — | ≤2 | — | harness: `I09_A_prefetch_1` |
| A2 | — | — | — | — | ≤3 | — | **default / I12 winner** |
| A3 | — | — | — | — | ≤4 | — | harness: `I09_A_prefetch_3` |
| B0 | — | — | — | — | ≤3 | — | A2 + Group 64 |
| B1 | — | — | — | — | ≤3 | — | A2 + Group 128 |
| B2 | — | — | — | — | ≤3 | — | A2 + Group 256 |

Wrap-up acceptance for I09–I12: hooks + I12 default locked; optional numeric fill is operator-local, not a packaging gate.
