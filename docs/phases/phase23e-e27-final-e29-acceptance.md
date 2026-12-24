# Phase 2.3e — E27 Final Closeout & E29 Baseline (0.10.33)

## Scope delivered

- **E27-R06**: SketchUp scene upload recovery — `SCENE_STAGING_CORRUPT` cancel + remint; `SCENE_WRITE_FAILED` same-identity retry; recovery budget **3**; 「立即同步」resets both counters (`scene_upload_recovery.rb` + Ruby sequence harness).
- **E27-R07**: Scene commit receipt — COMPLETE replay requires `parts == len(hashes)`; same-identity mid-compute returns job status (not expired).
- **E27-R08**: GameTest asserts tightened (E27-05/06/08/09/10); pairing isolation via `SU2MC_PAIRING_HOME` / `su2mc.pairing.home` (no real `~/.su2mc/connection.json` clobber).
- **E29**: First-batch performance baseline doc — methodology + matrix; measured rows **NOT RUN** this ship; historical L32 Real Tick anchor **234.1** mutations/s retained for compare (`docs/phase23e-e29-performance-baseline.md`).
- **E28**: Checklist expanded (long-idle continue sync, upload-fail recovery, rapid edits, large local update) — all **NOT RUN**.

## Freeze (unchanged)

G64 / prefetch 2 / maxTickets 3 / mutate 2 ms; no SyncBridge split; no setBlockState flags / ChunkSection; non-destructive + undo stamp unchanged; no perf-knob tuning before measured data.

## Version

Seven-pin lockstep **0.10.33**.

## Verification

| Check | Result |
| --- | --- |
| Core unittest | **256 OK** (skip 3) |
| Ruby `tools/ruby_scene_upload_recovery_test.rb` | **ok** |
| Fabric `runPanelGameTest` (default, no PERF) | **BUILD SUCCESSFUL**; result JSON includes `phase23e E27 real Core HTTP` / `phase23e E27 production tick closeout` |
| `tools/package.py` / `check_package.py` | **ok** — `su2mc-0.10.33.jar` / `.rbz` / `su2mc-core-0.10.33.zip` |

## Out of scope

E29-06..10 (500k/1M), SyncBridge split, WAL/group retune, SketchUp live marking as passed, StagingFile redesign.
