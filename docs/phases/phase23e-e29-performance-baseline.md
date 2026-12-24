# Phase 2.3e E29 — Performance baseline & 0.10.35 optimization wave

Ship: **0.10.35** (measurement rows below retain the **0.10.34** first-batch numbers unless re-run). Architecture freeze unchanged: Group **64** / prefetch **2** / maxTickets **3** / mutate budget **2 ms**. No SyncBridge split; no `setBlockState` flags / ChunkSection bypass; non-destructive + undo stamp unchanged. **Do not** retune production knobs from this doc.

## How to measure

| Env | What runs |
| --- | --- |
| (default CI) | Fast Drain S1 ~1k + PREPARED recheck only |
| `SU2MC_MC_PERF=1` | + S2 10k loaded, S5 material, S6 undo subset, E12/J08/J09, Real Tick samples |
| `SU2MC_MC_PERF_LARGE=1` | + S3 100k loaded, `J10_D_100k` cold, S-U3 100k undo |
| `SU2MC_MC_PERF_XLARGE=1` | + L23 100k Real Tick gen/undo (long; local only) |
| `SU2MC_MC_PERF_RT_ONLY=1` | **E29-P01**: L23 100k Real Tick gen+undo only (skips Ea–E26 / E27 / Fast Drain) |
| `SU2MC_MC_PERF_WRITE_DOCS=1` | Merge markdown under `docs/` (optional) |
| `SU2MC_TRANSFER_STRESS=1` | Core **in-process** PayloadUploads staging/parse capacity stress (`test_transfer_stress.py`) — **not** real HTTP |
| `SU2MC_E29_HTTP=1` | Real HTTP transfer timing (`test_e29_http_transfer.py`) — unique-coordinate payloads |
| `SU2MC_E29_INCR=1` | Core 100k-class incremental scene metrics (`test_e29_incremental.py`) |

Harness: [`McPerfBaseline.java`](../tools/panel-smoke/src/com/su2mc/smoke/McPerfBaseline.java) / PanelGameTest PERF paths. Fast Drain = tight `applyTick` loop (**not** in-game generation speed). Real Tick = one `applyTick` per client `waitTick`.

**Do not** invent duplicate-owned filler JSON as scale proof. **Do not** linearly extrapolate missing sizes from smaller rows. **Do not** equate Fast Drain blocks/s with Real Tick mutations/s.

### Local E29-A command (PowerShell)

```powershell
$jdk25 = "C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot"
$env:JAVA_HOME = $jdk25
$env:PATH = "$jdk25\bin;$env:PATH"
$env:SU2MC_MC_PERF = "1"
$env:SU2MC_MC_PERF_LARGE = "1"
$env:SU2MC_MC_PERF_XLARGE = "1"
$env:SU2MC_MC_PERF_WRITE_DOCS = "1"
cd mc-mod
.\gradlew.bat runPanelGameTest "-Dorg.gradle.java.home=$jdk25" -I ../tools/panel-smoke/smoke.gradle
```

Raw JSON: `.su2mc/mc-baseline-latest.json`.

## Test environment

| Field | Value |
| --- | --- |
| Machine | Theopote |
| OS | Windows 11 (10.0.26300) |
| Java | Temurin 25.0.4.1 (`-Dorg.gradle.java.home` override; user `~/.gradle/gradle.properties` still pins jdk-22) |
| Python | 3.13 |
| Gradle | 9.9.3 / Fabric Loom 1.18 |
| Runs | 1 (single local remasure) |
| Commands | E29-A as above; `SU2MC_E29_INCR=1` / `SU2MC_E29_HTTP=1` / `SU2MC_TRANSFER_STRESS=1` unittest discover |
| Raw artifacts | `.su2mc/mc-baseline-latest.json`, `.su2mc/e29-incremental-latest.json`, `.su2mc/e29-http-transfer-latest.json` |

## E29 matrix (this ship)

| ID | Fixture | Size / mode | 0.10.34 result |
| --- | --- | ---: | --- |
| E29-01 | `S2_10k_loaded` | 10k Fast Drain loaded | **11003.7 blk/s**, wall **0.909 s** |
| E29-02 | `S3_100k_loaded` | 100k Fast Drain loaded | **9653.0 blk/s**, wall **10.359 s** |
| E29-03 | `J10_D_100k` | 100k Fast Drain cold (G64 / tickets 3 / prefetch 2) | **3417.3 blk/s**, wall **29.263 s** |
| E29-04 | `S-U3_100k_fast` | 100k Fast Drain undo | **10595.5 undo blk/s**, wall **9.438 s** |
| E29-05 | `S5_material_replace` | ~1k material delta | **11128.8 blk/s**, wall **0.090 s** |
| E29-A-RT-gen | `L23_100k_RT_gen` | 100k Real Tick generation (preloaded) | **170.4 mut/s**, wall **587.0 s** |
| E29-A-RT-undo | `L23_100k_RT_undo` | 100k Real Tick undo | **116.3 mut/s**, wall **860.2 s** |
| E29-B | Core incremental 100k-class | noop / edit 10–10k / move / material | **measured** (see below) |
| E29-C | Real HTTP transfer | Scene / Owned Bind / Undo Notice | **measured** (see below) |
| E29-09 | Core transfer stress | in-process staging capacity (duplicate filler) | **measured** (capacity only) |
| SketchUp export / UI | live SketchUp | — | **NOT RUN** (E28) |

E29-06..10 (500k / 1M) remain **out of scope**.

GameTest note: full `PERF+LARGE+XLARGE` session ended **BUILD FAILED** on E27-10 world-material assert after Real Tick completed (polluted world / overlap under load). **E29-A rows above were written before that failure.** Lean CI (no PERF) remains the E27 gate. Real Tick now runs before E27 in PanelGameTest so measurement is not erased by a late E27 flake.

## Measured results — E29-A (Minecraft GameTest)

| Scene | mode | wall_s | mutations_or_blocks_per_s | tick_p95_ms | chunk_wait_ticks | persist_bytes |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| `S2_10k_loaded` | Fast Drain | 0.909 | 11003.7 | 1.79 | 0 | 9.2 MiB |
| `S3_100k_loaded` | Fast Drain | 10.359 | 9653.0 | 1.76 | 822 | 101.1 MiB |
| `J10_D_100k` | Fast Drain cold | 29.263 | 3417.3 | 22.00 | 196 | 102.4 MiB |
| `S-U3_100k_fast` | Fast Drain undo | 9.438 | 10595.5 | — | 1 | 60.8 MiB |
| `S5_material_replace` | Fast Drain | 0.090 | 11128.8 | 1.73 | 0 | 0.9 MiB |
| `L23_100k_RT_gen` | Real Tick | 587.023 | **170.4** | 10.00 | 196 | 102.4 MiB |
| `L23_100k_RT_undo` | Real Tick | 860.197 | **116.3** | — | 1 | 61.2 MiB |

### vs historical 0.10.22 Real Tick (same freeze)

| Scene | 0.10.22 | 0.10.34 | delta |
| --- | ---: | ---: | --- |
| `L23_100k_RT_gen` | 427.1 s / **234.1** mut/s | 587.0 s / **170.4** mut/s | slower (~27% lower throughput) |
| `L23_100k_RT_undo` | 517.6 s / **193.2** mut/s | 860.2 s / **116.3** mut/s | slower (~40% lower throughput) |

Bottleneck signals (this machine, one run): Real Tick generation still spends material time in `apply_tick` / chunk waits under freeze; Fast Drain 100k loaded remains ~9.6k blk/s while cold `J10_D_100k` drops to ~3.4k (chunk load / world-read dominated). **No production knob changes in this ship** — numbers are evidence for a later optimization wave.

## Measured results — E29-B (Core incremental)

Fixture `E29_100k` campus → **137396** target blocks. Artifact: `.su2mc/e29-incremental-latest.json`.

| op | wall_ms | recomputed | changed_cells | voxelize_ms | batch_ops_sample |
| --- | ---: | ---: | ---: | ---: | ---: |
| first_generate | 9495.6 | 9359 | — | 8888.0 | 512 |
| noop_repeat | 894.3 | **0** | 0 | 0.0 | 0 |
| move_one_instance | 887.5 | **1** | 12 | 5.7 | 12 |
| local_material_windows | 998.6 | 0 | 156432 | 0.0 | 512 |
| add_one_component | 922.7 | 1 | 156433 | 0.2 | 512 |
| edit_add_10 | 938.7 | 10 | 10 | 1.4 | 11 |
| edit_add_100 | 997.1 | 100 | 90 | 13.7 | 90 |
| edit_add_1000 | 1011.6 | 1000 | 900 | 140.0 | 512 |
| edit_add_10000 | 2395.9 | 10000 | 9000 | 1415.2 | 512 |

Findings: noop / move keep recomputed instances near-zero/one, but `scene_storage_ms` (~0.8–0.9 s) still dominates wall on small edits. Adding N unique cubes scales voxelize roughly with N; material-only window recolor changes many desired cells without recomputing instances. SketchUp mesh-cache / export scan counts remain **NOT RUN** (need live SketchUp).

## Measured results — E29-C (real HTTP)

Artifact: `.su2mc/e29-http-transfer-latest.json`. Unique coordinates (not duplicate filler).

| label | bytes | parts | serialize_s | part_s | commit_s | total_s | notes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| scene (2k instances) | 158363 | 1 | 0.0017 | 0.0307 | 0.0062 | 0.0386 | targets=2000 after compute |
| owned_bind (20k) | 1108891 | 5 | 0.0067 | 0.0343 | 0.1016 | 0.1426 | ack=20000 |
| undo_notice (20k) | 248891 | 1 | 0.0029 | 0.0080 | 0.0978 | 0.1087 | processed |

## E29-09 — in-process staging capacity (not HTTP)

`SU2MC_TRANSFER_STRESS=1` (duplicate-owned filler):

| bytes | parts | serialize_s | part_s | commit_s |
| ---: | ---: | ---: | ---: | ---: |
| ~1 MiB | 2 | 0.002 | 0.017 | 0.054 |
| ~4 MiB | 8 | 0.005 | 0.016 | 0.143 |
| ~16 MiB | 32 | 0.021 | 0.033 | 0.483 |
| ~32 MiB | 64 | 0.052 | 0.066 | 1.067 |
| ~60 MiB | 120 | 0.112 | 0.117 | 2.259 |

## Historical anchor (0.10.22 / L23)

From [`phase23d3-large-model-throughput.md`](phase23d3-large-model-throughput.md):

| Scene | wall_s | mutations_per_s | world_mutations | notes |
| --- | ---: | ---: | ---: | --- |
| `L23_100k_RT_gen` | 427.1 | **234.1** | 100000 | Real Tick, preloaded chunks; ACK complete |
| `L23_100k_RT_undo` | 517.6 | 193.2 | 100000 | READY_TO_SEND / COMMIT durable |

## Transfer stress clarification

`SU2MC_TRANSFER_STRESS=1` / `test_transfer_stress.py` calls `PayloadUploads.part` / `commit_bind` **in-process** on `Engine`. It pads with **repeated** owned JSON entries. Treat it as **Core staging + parse capacity**, not “HTTP segment stress” and not unique-block construction proof. Real HTTP timings live under E29-C.

## 0.10.35 optimization wave (before/after)

Code changes land in this ship; **repeat local measurement** before claiming restored Real Tick throughput.

| Work item | Change | Safety |
| --- | --- | --- |
| R9-01..04 | Cancel resets SU incremental hashes/`replace`; cancel wait vs exited; compute stall uses elapsed wall time (not HTTP heartbeat); restart `pause_auto` skips auto timer | Does not clear MC owned/undo/WAL |
| E29-P00 | `changed_cells` by unique position (+ added/removed/recolored); full batch drain; split fixed-mode material vs global color switch; JSON includes git SHA | Measurement only |
| E29-P02 | `scene_storage_*` encode/write/bak slices; **skip durable snapshot** when desired/units/contributions/settings/instances unchanged and no blocked/conflicts retry | Still checkpoints on real edits / retry-needed scenes |
| E29-P03 | Per-instance unit-map cache (with contribution reuse); `_merge_into_dispatch` merges sorted lists with stable unit ranks | Instance connectivity only (not whole-building) |
| E29-P01 | `SU2MC_MC_PERF_RT_ONLY=1`; `idle_ticks` / `productive_ticks` on Real Tick samples; L23 JSON keeps persist/WAL/chunk/MSPT fields | No G64/tickets/prefetch/2ms retune |

### Real Tick compare protocol (E29-P01)

1. Same machine / JDK / freeze knobs; clean world each run.
2. `SU2MC_MC_PERF_RT_ONLY=1` → `runPanelGameTest` (after UI smoke prefix).
3. Record `.su2mc/mc-baseline-latest.json` keys `L23_100k_RT_gen` / `L23_100k_RT_undo` including `idle_ticks`, `mutations_per_s`, persist/WAL/chunk fields, MSPT percentiles when present.
4. Repeat **≥3** times per git SHA (`0.10.22` / `0.10.33` / `0.10.34` / `0.10.35` / `0.10.36` / `0.10.37`); report median / min / max. Keep each run’s `mc-rt-<sha>-<runId>-*.json` (do not treat `latest` alone as cross-version evidence). Treat mixed-SHA series as **exploratory** only; strict tables require one git SHA (record `git_dirty` when the worktree is dirty).
5. Phase-1 restore targets (do not weaken WAL/undo/player protect): gen **≥ 234.1** mut/s, undo **≥ 193.2** mut/s.

### Core incremental research targets (E29-P02)

After re-running `SU2MC_E29_INCR=1` on 0.10.35, compare noop / move-one `wall_ms` and `scene_storage_ms` vs the 0.10.34 table above. Suggested (not gate): noop ≤200 ms; move-one / add-one ≤300 ms; add-100 ≤500 ms.

## Acceptance notes

- Default CI stays lean (no PERF / LARGE / XLARGE / RT_ONLY / TRANSFER_STRESS / E29_HTTP / E29_INCR).
- Large runs are env-gated / local.
- 0.10.34 recorded real E29-A/B/C numbers; 0.10.35 ships harness + Core/Ruby fixes — **re-measure before declaring Real Tick restored**.
- SketchUp live remains **NOT RUN** (E28).
