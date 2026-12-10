# Phase 2.3e Wave E-A — Basic Generation & Incremental Sync (0.10.23)

Formal entry to **Minecraft Comprehensive Acceptance**. Architecture from 2.3d.3 remains frozen:

| Parameter | Value |
| --- | ---: |
| WAL Group | 64 |
| Prefetch | 2 |
| Mutation budget | 2 ms |
| Max tickets | 3 |

No `setBlockState` flag changes, no ChunkSection bypass, no new persistence framework.

**ID namespace:** these are **Phase 2.3e E01–E08**. They are **not** the Phase 2.3c.3 WAL/checkpoint E01–E09.

## Non-destructive sync (product E10 / Core policy)

Shrinking, deleting, or moving a SketchUp model does **not** enqueue `release` for vacated cells. Core `_position_needs_dispatch` returns false when `desired` lacks a cell. In-game Undo remains the explicit clear path.

## Acceptance matrix (automated)

| ID | Item | Core | PanelGameTest | Notes |
| --- | --- | --- | --- | --- |
| E01 | First connect | HTTP bind roundtrip | Identity after bind success | Mock peer OK; full SU→Core→MC later (E27) |
| E02 | Reference point | — | Lock / persist / reload labeled | Existing coverage |
| E03 | First generation | `target_blocks` | Placed == owned == target | Synthetic drain |
| E04 | No-change re-sync | Idle / no recompute | Idle ticks → mutations 0 | Core owns “no duplicate ops” |
| E05 | Local add | Incremental set | Only new cells mutate | Old footprint unchanged |
| E06 | Material change | Color patch | Owned recolor; player skip | Existing coverage labeled |
| E07 | Delete / shrink | No orphan release | Old world blocks remain | No release batch |
| E08 | Move model | Set at new only | Old + new footprints present | Non-destructive |

## Out of scope (this wave)

- SketchUp A/B/C 真机 buildings (section 十一)
- E-B / E-C / E-D (E09–E30)
- P1-01 production-path MSPT rewrite, cold 100k RT, 500k
- Architecture expansion

## Verification

- Core unittest (incl. `test_phase23e_ea`)
- `runPanelGameTest` without PERF/XLARGE
- Version lockstep **0.10.23**
