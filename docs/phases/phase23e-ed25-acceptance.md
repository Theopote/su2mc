# Phase 2.3e Wave E-D — ED-R + E25 (0.10.29)

## Scope

Finish ED-00 async integration (ED-R01–R04) and ship E25 continuous incremental sync GameTest. No WAL/Checkpoint/Undo architecture expansion.

**Freeze:** G64 / prefetch 2 / maxTickets 3 / 2 ms · non-destructive · undo stamp unchanged · no SyncBridge split.

Baseline: `d6b8186`.

## ED-R map

| ID | Work |
| --- | --- |
| ED-R01 | Async StagingCorrupt cancel — no server-thread `Future.get` |
| ED-R02 | `CANCEL_PENDING` / `RETRY_WAIT` / `FAILED`; no part send while cancelling |
| ED-R03 | Pairing redirect cancels with old `PayloadCancelIdentity` before swap |
| ED-R04 | `CoreHttpException` keeps status/code/message intact |

## E25 map

| ID | Focus |
| --- | --- |
| E25-01–10 | Continuous revision / non-destructive / player protect / undo / re-enter |

SketchUp live end-to-end: **not executed** this ship.

## Verification (2026-12-10)

- Core unittest: **227 tests, OK (skipped=1)**.
- `runPanelGameTest` (no PERF/LARGE/XLARGE, JDK 25): **BUILD SUCCESSFUL**.
- Result JSON `ok:true` includes `phase23e E-D ED-R01-R04 and E25 continuous sync`.
- Version lockstep **0.10.29**.
- SketchUp live: **not executed**.
