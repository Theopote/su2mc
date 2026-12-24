# Phase 2.3e — E29 Optimization Wave (0.10.35)

## Scope delivered

- **R9-01..04**: Cancel resets SketchUp incremental baseline; cancel accepted vs compute exited; compute stall on elapsed wall time; restart `pause_auto` without auto remint timer; same-session bind height reclip.
- **E29-P00**: Incremental measurement corrections (`changed_cells` by position, full drain, material test split, git SHA in JSON).
- **E29-P02**: Scene storage encode/write/bak perf slices; skip full durable snapshot on true no-op scenes (no blocked/conflicts).
- **E29-P03**: Instance unit-map cache aligned with contribution reuse; sorted merge into dispatch with stable unit ranks.
- **E29-P01**: `SU2MC_MC_PERF_RT_ONLY=1` isolation path; `idle_ticks` / `productive_ticks`; compare protocol documented (3-run median). **Does not retune** G64 / prefetch / tickets / 2 ms.

## Freeze (unchanged)

G64 / prefetch 2 / maxTickets 3 / mutate 2 ms; no SyncBridge split; no setBlockState flags / ChunkSection; non-destructive + undo stamp unchanged.

## Version

Seven-pin lockstep **0.10.35**.

## Verification

| Check | Result |
| --- | --- |
| Core unittest (engine / uploads / persistence / E29 cell helpers) | **OK** (local) |
| Ruby `tools/ruby_scene_upload_recovery_test.rb` | Update assertions for R9 helpers (run in CI) |
| Default `runPanelGameTest` | lean E27 gate (unchanged) |
| Real Tick restore vs 0.10.22 | **NOT RUN this ship** — use `SU2MC_MC_PERF_RT_ONLY=1` protocol |
| E28 SketchUp live | **NOT RUN** |

## Out of scope

500k/1M extreme scale; production knob retune before measured restore; global building connectivity; SketchUp live pass marks.
