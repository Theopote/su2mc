# Phase 2.3e Wave E-D — ED-R05 + E25 harden + E26 (0.10.30)

## Scope

- **ED-R05:** `CANCEL_FAILED` recovery via Connect; `payloadRecoveryCycles` (cap 3); remove static cancel-token copies (`testOnCancelHttp` observer).
- **E25 harden:** Core twins for no-op / overlapping revisions; MC E25-07 without fake re-drain; stricter undo + `prepareWorld` re-enter.
- **E26:** CI-sized Scene / Owned Bind / Undo Notice segmented transfer matrix.

**Freeze:** G64 / prefetch 2 / maxTickets 3 / 2 ms · non-destructive · undo stamp unchanged · no SyncBridge split.

Baseline: `e76aa0f`. SketchUp live: **not executed**.

## ED-R05

| ID | Work | Evidence |
| --- | --- | --- |
| ED-R05 | Connect recovers `CANCEL_FAILED` without dropping undo notice | GameTest component + force-fail HTTP hook |
| ED-R05 | `payloadRecoveryCycles` stops infinite remint | Unit/GameTest |
| ED-R05 | No `testLastCancelToken` static retention | Observer + compile-time field absence |

ED-R01–R04 remain **component** regressions (delay / injected fail / observer / structured exception).

## E25 harden

| ID | Layer | Notes |
| --- | --- | --- |
| E25-02 | Core | Identical scene → no extra batch |
| E25-06 | Core primary + MC serial smoke | Overlap via inflight + newer scenes |
| E25-07 | Core + MC | No reflective wipe / forced final `drainBatch` |
| E25-09 | MC | Pre-undo BlockState → air for newly placed managed cells; notice + tickets |
| E25-10 | MC | Production `prepareWorld` owned/anchor/worldId restore |

## E26 matrix (CI-sized)

| ID | Link | Layer |
| --- | --- | --- |
| E26-01 | Scene segments | Core |
| E26-02 | Owned bind | Core |
| E26-03 | Undo notice | Core |
| E26-04 | Duplicate part | Core |
| E26-05 | Lost part response | Core |
| E26-06 | Lost commit / receipt | Core |
| E26-07 | Mid-upload cancel | Core |
| E26-08 | Staging corrupt + async cancel | Core + MC |
| E26-09 | Session switch | Core |
| E26-10 | Capacity limit | Core |
| E26-11 | Repeated transfer cleanup | Core |
| E26-12 | Revision ∩ upload | Core |

Large multi-MiB stress is **out of default CI**.

## Verification (2026-12-10)

- Core unittest: **243 tests, OK (skipped=1)** (includes `test_phase23e_e25` / `test_phase23e_e26`).
- `runPanelGameTest` (no PERF/LARGE/XLARGE, JDK 25): **BUILD SUCCESSFUL**.
- Result JSON `ok:true` includes `phase23e E-D ED-R05 and E25 harden` and `phase23e E26 segmented transfer`.
- Version lockstep **0.10.30**.
- SketchUp live: **not executed**.
