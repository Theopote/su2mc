# Phase 2.3e E29 — First-batch performance baseline (0.10.33)

Ship: **0.10.33**. Architecture freeze unchanged: Group **64** / prefetch **2** / maxTickets **3** / mutate budget **2 ms**. No SyncBridge split; no `setBlockState` flags / ChunkSection bypass; non-destructive + undo stamp unchanged. **Do not** retune production knobs from this doc.

## How to measure

| Env | What runs |
| --- | --- |
| (default CI) | Fast Drain S1 ~1k + PREPARED recheck only |
| `SU2MC_MC_PERF=1` | + S2 10k loaded, S5 material, S6 undo subset, E12/J08/J09, Real Tick samples |
| `SU2MC_MC_PERF_LARGE=1` | + S3 100k loaded, `J10_D_100k` cold, S-U3 100k undo |
| `SU2MC_MC_PERF_XLARGE=1` | + L23 100k Real Tick gen/undo (long; local only) |
| `SU2MC_MC_PERF_WRITE_DOCS=1` | Merge markdown under `docs/` (optional) |
| `SU2MC_TRANSFER_STRESS=1` | Core HTTP segment stress (`test_transfer_stress.py`) |

Harness: [`McPerfBaseline.java`](../tools/panel-smoke/src/com/su2mc/smoke/McPerfBaseline.java) / PanelGameTest PERF paths. Fast Drain = tight `applyTick` loop (**not** in-game generation speed). Real Tick = one `applyTick` per client `waitTick`.

**Do not** invent duplicate-owned filler JSON as scale proof. **Do not** linearly extrapolate missing sizes from smaller rows.

## E29 matrix (this ship)

| ID | Fixture | Size / mode | 0.10.33 result |
| --- | --- | ---: | --- |
| E29-01 | `S2_10k_loaded` | 10k Fast Drain loaded | **NOT RUN** |
| E29-02 | `S3_100k_loaded` | 100k Fast Drain loaded | **NOT RUN** |
| E29-03 | `J10_D_100k` (`D100k`) | 100k Fast Drain cold (G64 / tickets 3 / prefetch 2) | **NOT RUN** |
| E29-04 | `S-U3_100k_fast` | 100k Fast Drain undo | **NOT RUN** |
| E29-05 | `S5_material_replace` | ~1k material delta on footprint (unique coords) | **NOT RUN** |
| E29-09 | Core transfer stress | opt-in HTTP segment | **NOT RUN** |
| SketchUp export / UI | live SketchUp | — | **NOT RUN** |

E29-06..10 (500k / 1M) remain **out of scope**.

## Historical anchor (0.10.22 / L32 — not remeasured here)

From [`phase23d3-large-model-throughput.md`](phase23d3-large-model-throughput.md) under the same freeze:

| Scene | wall_s | mutations_per_s | world_mutations | notes |
| --- | ---: | ---: | ---: | --- |
| `L23_100k_RT_gen` | 427.1 | **234.1** | 100000 | Real Tick, preloaded chunks; ACK complete |
| `L23_100k_RT_undo` | 517.6 | 193.2 | 100000 | READY_TO_SEND / COMMIT durable |

Comparison rule for future remasures: cite **mutations vs targets vs scan**, MSPT / chunk waits / WAL+checkpoint / JVM peak when present. Treat Fast Drain blocks/s and Real Tick mutations/s as different metrics — never equate them.

## Prior Fast Drain snapshots (reference only)

Lean CI / earlier wraps still publish S1 and (when env set) larger rows into `phase23c3-wrapup-perf.md` / `phase23d2-undo-perf.md`. Those numbers are **not** claimed as 0.10.33 remasures. When E29-01..05 are executed, paste raw JSON fields into this section (wall_s, blocks_per_second or mutations_per_s, tick_p95/max, chunk_waits, wal/cp bytes, JVM peak if available).

## Acceptance notes

- Default CI stays lean (no PERF / LARGE / XLARGE / TRANSFER_STRESS).
- Large runs are env-gated / local.
- Gaps above stay **NOT RUN** until a measured run fills them — no invented throughput.
