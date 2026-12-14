# Phase 2.3e — E30-D3.3 Core Disconnect / Reconnect / Pairing Redirect (0.10.48)

Baseline: `251755061f2c0def13f9849fdec1344be7bceb3a` (0.10.47)  
Ship: **0.10.48**  
Scope: D3-R10～R16 + D3-T02. Keeps 0.10.46/0.10.47 Lifecycle Admission, Worker capture, Compact timeout, Persistence Drain.

## Contracts retained / extended

| Contract | Behavior |
|----------|----------|
| Pausing construction ≠ pausing necessary persistence | Soft Hold / WAIT still allow durability drain |
| Worker Future done ≠ Persistence Callback consumed | `diskIdleForReconnect` requires handle cleared + hops flushed |
| Network identity change ≠ local txn invalid | Pairing Redirect two-phase; Core RECOVERY_REQUIRED keeps local drain |
| Connect intent is explicit | `userConnectWanted` — not inferred from generic `busy` |

## Per-item results

### D3-R10 — Callback delivery contract

- **Root cause:** Hop queue overflow dropped oldest completions without task/context identity.
- **Change:** `PersistenceHop` carries `PersistenceContext` + `taskId`; overflow drops only stale hops; live completions retained with backpressure; Batch/Undo/Compact callbacks require matching task identity.
- **Evidence:** `E30D3ReconnectChecks.hopOverflowKeepsLiveCallback`.
- **Production reachability:** Yes when Worker completions race under Soft Hold / reconnect.
- **Residual:** Sustained >64 simultaneous live hops still briefly exceeds bound (prefer retain over drop).

### D3-R11 — Complete persistence drain

- **Root cause:** `drainPendingBatchPersistence` ignored COMMIT/Metadata wrap-up and required live `batch`.
- **Change:** Drain covers FORCE / COMMIT-APPENDED / Metadata clear / world-done `tryCompleteBatchCommit`; pendingBatch-only FORCE path.
- **Evidence:** WAIT+RESULT drain in `E30D3ReconnectChecks`; Soft Hold RESULT assert tightened in `E30D3PersistenceChecks`.
- **Production reachability:** Yes Soft Hold / reconnect WAIT with wrap-up pending.
- **Residual:** Full Metadata fault-inject matrix remains light.

### D3-R12 — Pairing Redirect two-phase

- **Root cause:** Confirmed pairing immediately did `generation++` / `invalidateActivePersistence` / published port+token.
- **Change:** Confirm → isolate HTTP (`requestTicket++`) → `WAIT_OLD_DISK_TASK` + `pairingSwitchPending` → drain → `applyConfirmedPairingSwitch` → `continueConnectAfterDiskIdle`.
- **Evidence:** `pairingSwitchDefersInvalidate`.
- **Production reachability:** Yes when SketchUp/Core port flips mid-RESULT.
- **NOT RUN:** live multi-Core handoff with real SketchUp.

### D3-R13 — Safe reconnect admission

- **Root cause:** `diskIdleForReconnect` treated `Future.isDone()` as sufficient.
- **Change:** Require `activePersistence == null`, no live hops, no unsafe RESULT/COMMIT-APPENDED/FORCE phases, Undo disk idle, Archive Gate.
- **Evidence:** `futureDoneHopBlocksReconnect`.
- **Production reachability:** Yes on reconnect after Worker completion races server tick.

### D3-R14 — Tick scheduling order

- **Root cause:** `WAIT_OLD_DISK_TASK` returned before batch drain.
- **Change:** Flush hops + `drainPendingBatchPersistence` before WAIT admission.
- **Evidence:** `waitOldDiskStillDrainsResult`.
- **Production reachability:** Yes when WAIT coincides with RESULT retry.

### D3-R15 — Connection intent

- **Root cause:** Soft Hold inferred intent from `connected` / `automaticConnect` / payload only; mid-first-bind could record false.
- **Change:** Explicit `userConnectWanted` set in `connect()`, cleared on `stop()` / Core recovery; Soft Hold parks with that flag.
- **Evidence:** `softHoldMidBindPreservesIntent` + hardened late-bind Soft Hold test.
- **Production reachability:** Yes user Soft Hold during first bind HTTP.

### D3-R16 — Core recovery fault

- **Root cause:** `handleCoreRecoveryFailure` nulled `batch` without local handoff.
- **Change:** Stop auto-reconnect; ticket-isolate; keep live batch + `pendingBatch` handoff; restore Undo Notice; block mutation via `coreRecoveryFaulted`; allow drain.
- **Evidence:** `coreRecoveryKeepsBatch`.
- **Production reachability:** Yes Heartbeat/request `RECOVERY_REQUIRED` mid-batch.

### D3-T02 — Tests

- New `E30D3ReconnectChecks` wired from `PanelGameTest`.
- Hardened RESULT Soft Hold assert (no IDLE-as-pass); compact late-complete via drain; Soft Hold bind resume intent.

## Verification

- Core unittest: **387** OK (**7** skipped)
- Skipped reason (5→7): optional gated harnesses without env flags — `SU2MC_E29_HTTP`, `SU2MC_E29_INCR`, `SU2MC_E30C` (2 tests), `SU2MC_SCENE_LARGE`, `SU2MC_TRANSFER_STRESS` (2 tests). Not regressions.
- Ruby recovery harness (`tools/ruby_scene_upload_recovery_test.rb`): **ok**
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- Package / check_package: **0.10.48** green
- Real dimension portal switch: **NOT RUN**
- E28 SketchUp+Minecraft linkage: **NOT RUN**

## Next

E30-D3.4 archive exit / re-entry and Minecraft lifecycle closeout.
