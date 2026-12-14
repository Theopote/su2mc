# Phase 2.3e — E30-D3.2 Persistence & Lifecycle Hardening (0.10.47)

Baseline: `58695620b3c0ccc9ea8e38197691fb09c55f9e33` (0.10.46)  
Ship: **0.10.47**  
Scope: D3-R04～R09 + D3-T01. Keeps 0.10.46 `LifecycleHoldReason` / three admission methods.

## Contracts retained

| Contract | Behavior |
|----------|----------|
| Pausing construction ≠ pausing necessary persistence | Soft Hold / user pause still allow durability drain |
| Retaining persistence context ≠ retaining all HTTP callbacks | Soft Hold bumps `requestTicket`, not `generation` |
| Worker Future done ≠ business callback consumed | Hop queue / identity-checked dispatch |
| Wait timeout ≠ underlying disk task stopped | Compact timeout does not release Archive Gate or claim success |

## Per-item results

### D3-R07 — Batch persistence drain

- **Root cause:** `tickBody` only called `applyTick()` when `connected && canGenerate()`; Soft Hold set `connected=false`, so RESULT WAL retry inside `applyTick` was unreachable.
- **Change:** `drainPendingBatchPersistence()` (BEGIN/FORCE/RESULT durability only); called from `tickBody` under `allowsPersistenceDrain()` before `!connected` / mutation gates. Soft Hold blocks reconnect until admission resumes.
- **Evidence:** GameTest RESULT Soft Hold path in `E30D3PersistenceChecks`; mid-batch OFF_DIMENSION in tightened `E30D3LifecycleChecks` A.
- **Production reachability:** Yes — Soft Hold + failed RESULT requeue.
- **NOT RUN:** live multiplayer portal switch.

### D3-R08 — Undo drain vs mutate

- **Root cause:** Early `undoTick` gate skipped RESULT/COMMIT drain; sync disk success could fall through to `applyUndoActiveGroupWorld`.
- **Change:** Disk drain (FORCE / retained bytes / RESULT / BEGIN / COMMIT persist) runs under Soft Hold; world mutate gated by `allowsUndoWorldMutation()` at write sites including `applyUndoActiveGroupWorld`.
- **Evidence:** Structural gates covered by lifecycle + persistence GameTests; full Undo mid-hold matrix residual below.
- **Production reachability:** Yes for Soft Hold + pending Undo RESULT.
- **Residual:** Deterministic Undo PREPARE→OFF_DIMENSION full owned converge still light in this ship.

### D3-R09 — HTTP vs persistence identity

- **Root cause:** Soft Hold kept `generation` (correct for WAL) but HTTP still accepted old tickets / `onBindSuccess` set `connected=true`.
- **Change:** Soft Hold first entry advances `requestTicket`; `onBindSuccess` / `WAIT_OLD_DISK_TASK` / `!connected` reconnect respect Soft Hold.
- **Evidence:** `softHoldBlocksBindReactivation` GameTest.
- **Production reachability:** Yes for late bind after Soft Hold.
- **Residual:** ACK/Undo idempotent Core converge paths not newly expanded beyond ticket invalidation.

### D3-R04 — Persistence callback delivery

- **Root cause:** Single `pendingPersistenceCallback` slot could overwrite concurrent completions.
- **Change:** Bounded `ConcurrentLinkedQueue<PersistenceHop>` keyed by target server; flush drops foreign-server hops.
- **Evidence:** `hopQueueDoesNotOverwrite` GameTest.
- **Production reachability:** Yes when two Worker completions race onto the server execute queue.

### D3-R05 — Worker capture APPEND→FORCE

- **Root cause:** `thenCompose` re-read mutable `persistenceWorker`; FORCE reject after APPEND could classify as `NOT_APPENDED`.
- **Change:** Capture `PersistenceWorker` locally; `composeForceAfterAppend` maps FORCE reject → failed FORCE result → `APPENDED_NOT_DURABLE`.
- **Evidence:** `appendForceShutdownSemantics` GameTest.
- **Production reachability:** Yes on Worker shutdown between APPEND and FORCE.

### D3-R06 — Compact timeout

- **Root cause:** `activePersistenceFuture.join()` ignored remaining wall budget.
- **Change:** Monotonic `compactWaitBudgetNanos` + timed `future.get(remaining)`; timeout throws without claiming success / deleting WAL.
- **Evidence:** `compactTimeoutDoesNotClaimSuccess` GameTest (delayed COMPACT_WAL write).
- **Production reachability:** Yes on `maybeOwnedCheckpoint(true)` / recovery compact.

### D3-T01 — Tests

- Tightened A (mid-batch hold) and C (real BEGIN fault + Soft Park) in `E30D3LifecycleChecks`.
- New `E30D3PersistenceChecks` wired from `PanelGameTest`.

## Verification

- Core unittest: **387** OK (7 skipped)
- Ruby recovery harness (`tools/ruby_scene_upload_recovery_test.rb`): **ok**
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- Package / check_package: **0.10.47** green
- Real dimension portal switch: **NOT RUN**
- E28 SketchUp+Minecraft linkage: **NOT RUN**

## Next

E30-D3.3 Core Disconnect / Reconnect / Pairing Redirect.
