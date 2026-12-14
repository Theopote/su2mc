# Phase 2.3e — E30-D3.4 Minecraft Lifecycle Closeout (0.10.49)

Baseline: `cc41e963c81761e3a57e30ffd5866b3652c4e7aa` (0.10.48)  
Ship: **0.10.49**  
Scope: D3-R17～R22 + D3-T03. Keeps ArchiveDiskGate, two-phase Pairing, Soft Hold admission.

## Contracts

| Contract | Behavior |
|----------|----------|
| Local Durable COMMIT ≠ network ACK | ACK isolation must not re-append COMMIT |
| Archive exit resets reconnect schedule | `reconnectPhase` / `reconnectPlayerId` cleared in `stop()` |
| Deferred continuations are identity-bound | Checkpoint ACK continuation cannot publish another archive's ACK |
| Worker publishes; Server consumes | No Worker-thread hop eviction `run()` |
| Core RECOVERY_REQUIRED | No unauthorized auto-bind until user `connect()` |

## Per-item results

### D3-R17 — COMMIT terminal identity

- **Root cause:** `publishBatchAck` reset `commitWalPhase` to `NOT_WRITTEN`; Core fault / Pairing clear `ack` while keeping `batch`; drain re-entered `tryCompleteBatchCommit` and could append COMMIT again.
- **Change:** Keep `commitWalPhase=DURABLE` and `batchCommitMetaDurable=true` after ACK publish; reset only when batch identity is retired (`prepareBatch` / Core ack-next idle / `stop`). Persist `commit_durable` on pending state.
- **Evidence:** `E30D3ArchiveLifecycleChecks.commitTerminalNoDuplicate` (WAL `batch_commit` count stable); reconnect Core-fault drain assert.
- **Production reachability:** Yes — Soft Hold / Pairing / RECOVERY_REQUIRED after ACK_READY.
- **Residual:** Live multi-Core handoff NOT RUN.

### D3-R18 — Runtime reset

- **Root cause:** `stop()` omitted `reconnectPhase` / `reconnectPlayerId`.
- **Change:** Clear reconnect schedule, bump `requestTicket`, zero connect timers in `stop()`.
- **Evidence:** `sameBridgeAToBToA`.
- **Production reachability:** Yes — same BRIDGE across world exit/enter.

### D3-R19 — Deferred continuation isolation

- **Root cause:** `pendingAckAfterCheckpoint` bare `Runnable` with no identity; not cleared on stop.
- **Change:** `PendingAckContinuation` captures context/session/batchId; `runPendingAckAfterCheckpoint` no-ops on mismatch; `clearArchiveDeferredContinuations()` on stop and archive switch in `prepareWorld`.
- **Evidence:** `checkpointContinuationIsolated`.
- **Production reachability:** Yes — exit during Owned Checkpoint.

### D3-R20 — Callback thread ownership

- **Root cause:** Overflow `peek`/`poll`/`run` raced Server flush and could execute on Worker.
- **Change:** Offer + backpressure only; Server flush atomically polls; stale/foreign hops discard without business callbacks (handle clear by taskId).
- **Evidence:** Updated hop overflow assert in `E30D3ReconnectChecks`.
- **Production reachability:** Yes under Soft Hold / reconnect races.

### D3-R21 — Core fault admission

- **Root cause:** `bindAfterRecovery` / `automaticConnect` still drove bind after `coreRecoveryFaulted`.
- **Change:** Clear `bindAfterRecovery`; gate `!connected` auto paths and WAIT bind continuation; block **new** Undo start; in-flight Undo may finish.
- **Evidence:** `coreFaultBlocksBindAfterRecovery`.
- **Production reachability:** Yes during ownership recovery bind.

### D3-R22 — Archive initialization

- **Change:** WAIT / auto-connect require `worldLoaded` and reject `archiveWriteBlocked`; no new blocking waits.
- **Evidence:** structural gates + existing Ec Archive Gate tests.
- **NOT RUN:** live multiplayer archive switch.

### D3-T03 — Same-Bridge tests

- New `E30D3ArchiveLifecycleChecks` wired from `PanelGameTest` — one instance A→B→A.

## Verification

- Core unittest: **387** OK (7 skipped — gated optional harnesses)
- Ruby recovery harness (`tools/ruby_scene_upload_recovery_test.rb`): **ok**
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- Package / check_package: **0.10.49** green
- Live dimension / live multi-world / E28: **NOT RUN**

## Next

E30-D4 SketchUp Document / Model Lifecycle — no further Minecraft architecture expansion.
