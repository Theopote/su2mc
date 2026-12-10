# Phase 2.3e — E27 Closeout / E28 Readiness (0.10.32)

## Scope

- **E27-R01:** Scene TTL no longer treats `started=True` as live compute; COMPLETE allows Scene B after >300s.
- **E27-R02:** Scene wipe-before-memory; corrupt flag sync; COMPLETE commit receipt replay.
- **E27-R03:** SketchUp `body['code']` for `SCENE_WRITE_FAILED` / `SCENE_STAGING_CORRUPT` / `SCENE_BUSY`.
- **E27-R04:** E27 matrix driven by Real Tick + production `tickBody` (no reflective `acceptBatch` work loop).
- **E27-R05:** Strict asserts; drain timeout fails hard.
- **E28:** Checklist expanded; all rows **NOT RUN**.

**Freeze:** G64 / prefetch 2 / maxTickets 3 / 2 ms · non-destructive · undo stamp unchanged · no SyncBridge split.

## Labels

| Layer | Meaning |
| --- | --- |
| Component | In-process Core / SyncBridge helpers |
| Real HTTP | Out-of-process Core |
| Production Tick | GameTest thread + `waitTick` + `tickBody` / async callbacks |
| SketchUp | Human live — **NOT RUN** |
| Stress | `SU2MC_TRANSFER_STRESS=1` opt-in; duplicate-owned filler ≠ unique-block perf |

## Verification

- Core unittest: **254 OK (skip 3)** incl. scene TTL / wipe-before-memory / COMPLETE receipt.
- Fabric `runPanelGameTest` (no PERF/LARGE/XLARGE, JDK 25): **BUILD SUCCESSFUL**; result JSON includes `phase23e E27 real Core HTTP` and `phase23e E27 production tick closeout`.
- Version lockstep **0.10.32**.
- SketchUp live: **NOT RUN**.
