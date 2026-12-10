# Phase 2.3e Wave E-D — ED-R06 + SceneUploads parity + E27 (0.10.31)

## Scope

- **ED-R06:** Manual Connect after auto remint budget exhaust resets `payloadRecoveryCycles` while keeping upload context + undo notice.
- **E26-R01 / R02:** Shared `staging_file` helper; SceneUploads append rollback + corrupt latch; TTL must not wipe while scene compute holds staging.
- **E25 / E26 assert harden:** tighter Core/MC assertions (E25-06/07/09, E26-04/11/12).
- **E27:** Real out-of-process Core HTTP ↔ SyncBridge production `tick` / `/v1/batch` / `/v1/ack-next` GameTest matrix (no reflective `acceptBatch` driver).
- **E28:** SketchUp human checklist — **NOT RUN** (documented only).
- Optional transfer stress: env-gated `SU2MC_TRANSFER_STRESS=1` (not default CI).

**Freeze:** G64 / prefetch 2 / maxTickets 3 / 2 ms · non-destructive · undo stamp unchanged · no SyncBridge split · no setBlockState flags / ChunkSection bypass.

Baseline: `0095b64`. SketchUp live: **NOT RUN**.

## Labels

| Layer | Meaning |
| --- | --- |
| Component | In-process Core unittest or SyncBridge GameTest with mock/reflection helpers |
| Real Core HTTP | Out-of-process Core + production SyncBridge poll/ack |
| GameTest | Fabric `runPanelGameTest` |
| SketchUp | Human live — **NOT RUN** this ship |

## ED-R06

| Behavior | Evidence |
| --- | --- |
| Auto remint budget stays `MAX_PAYLOAD_RECOVERY_CYCLES = 3` | Component GameTest |
| Connect while `CANCEL_FAILED` resets cycles to 0, keeps parts/commit/kind/identity/`undoNotice`, schedules cancel | `Phase23eE26Checks` / ED-R06 |
| Status distinguishes **manual** recover | SyncBridge status string |
| Does not `clearPayloadContext`; does not wipe owned/WAL | Code path |

## SceneUploads R01 / R02

| ID | Notes |
| --- | --- |
| R01 | `staging_file.py` wipe / truncate_to / append (+ prior-size rollback) + `require_writable`; PayloadUploads thin adapters |
| R02 | Scene corrupt latch blocks commit; TTL skip while `computing` / active cancel for matching staging; post-compute wipe |

## E25 / E26 harden

| ID | Change |
| --- | --- |
| E25-06 | After drain, `acknowledged == desired` on no-conflict fixture |
| E25-07 MC | Relabeled MC batch-replace smoke; cross-revision proof is E27 |
| E25-09 | `undoExecPhase == READY_TO_SEND` and `undoCommitPhase == DURABLE` separately |
| E26-04 | Duplicate part: equal path size / total_bytes / hashes + idempotent fields |
| E26-11 | After commit empty file + cleared identity; after `close()` directory gone |
| E26-12 | Busy while A computing; after A complete latest desired wins via Core drain |

## E27 matrix (CI-sized cubes; fixtures over HTTP)

| ID | Focus | Layer |
| --- | --- | --- |
| E27-01 | Bind + first place | Real Core HTTP + GameTest |
| E27-02 | Identical scene → no extra world writes | Real Core HTTP + GameTest |
| E27-03 | Add instances | Real Core HTTP + GameTest |
| E27-04 | Recolor | Real Core HTTP + GameTest |
| E27-05 | Shrink footprint → non-destructive retain | Real Core HTTP + GameTest |
| E27-06 | Newer scene while prior batch inflight → latest converges | Real Core HTTP + GameTest |
| E27-07 | Player stone protect | Real Core HTTP + GameTest |
| E27-08 | Undo + notice + Core confirm path | Real Core HTTP + GameTest |
| E27-09 | Kill/restart Core + rebind coherent | Real Core HTTP + GameTest |
| E27-10 | `stop` + re-enter owned restore | GameTest (+ Core already exercised) |

## E28

See `docs/phase23e-e28-sketchup-checklist.md`. All rows **NOT RUN**. Ruby unit/smoke does **not** satisfy E28.

## Optional transfer stress

`core-server/tests/test_transfer_stress.py` — skipped unless `SU2MC_TRANSFER_STRESS=1`. Default CI does **not** run it.

## Verification (2026-12-10)

- Core unittest: **250 tests, OK (skipped=3)** — stress skipped unless `SU2MC_TRANSFER_STRESS=1`.
- Fabric `runPanelGameTest` (no PERF/LARGE/XLARGE, JDK 25): **BUILD SUCCESSFUL**.
- Result JSON `ok:true` includes `phase23e E27 real Core HTTP`.
- Version lockstep **0.10.31**.
- SketchUp live: **NOT RUN**.
