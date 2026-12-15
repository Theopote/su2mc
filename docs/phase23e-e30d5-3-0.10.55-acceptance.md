# E30-D5.3 — 0.10.55 Final Cross-End Stability

**Version:** 0.10.55  
**Baseline:** `bcd8286`  
**Scope:** D5-R06–R11, D5-T01–T02  
**Freeze held:** no core class splits; G64 / Prefetch 2 / Max Tickets 3 / 2 ms; Mesh Definition + Instance retained; WAL / Ownership / Undo Stamp / player-protect / non-destructive build held; no E29 reopen; no ChunkSection bypass; no per-batch world save-all.

## Results

| ID | Status | Evidence class | Notes |
|----|--------|----------------|-------|
| D5-R06 | PASS | Core unittest + MC classifier | `undo_recovery={session,undo_id}`; matching idempotent flush restores `ready`+`requeue`; MC `isUndoCheckpointRecovery` retries without permanent `coreRecoveryFaulted` |
| D5-R07 | PASS | GameTest (production WAIT) | WAIT-phase `pairingRedirected` every ~3s; cancel with old identity before publishing confirmed credentials |
| D5-R08 | PASS | GameTest | After `prepareWorld`, `bindAdmissionOk` ∧ `diskIdleForReconnect` required before session/generation/bind |
| D5-R09 | PASS | Ruby harness | Handoff settle consults `scene_upload`; `job=nil`+receiving keeps wait; cross-doc `manual_update` enters handoff while computing; handoff forbids scope/roots mutation |
| D5-R10 | PASS | Ruby harness + unit | `@pending_mode` gates `send_pending`; `:requery`→`wait_reconcile`; `:manual_resume_required` status-readonly (no remint/budget burn) |
| D5-R11 | PASS | Core unittest | MC UndoOutstanding isolates apply; Core cross-order fix: stale-epoch undo preserves completed newer SET ack; orphan ack still cleared |
| D5-T01 | PASS | GameTest + Ruby | E30D52 drives connect/tick/continueConnect/applyPrepared/recover; lost part/commit via `accept_status`+ticks |
| D5-T02 | PASS | Core + Ruby harness | Bounded growth counters (mesh/unit/material caches, WAL, HTTP dups, timers) |
| D5-20 | NOT RUN | process kill | Real MC exit with unsaved chunks |
| Live SketchUp edit | NOT RUN | live | Three-end edit context |
| Reverse ACK | NOT RUN | live | Reverse import ACK path |
| E28 | NOT RUN | live | Real three-end acceptance (next) |

## Production call chains

- **Undo recovery:** checkpoint fail → `undo_recovery` identity → matching `/v1/undo` retry → durable flush → clear gate + `ready`/`requeue`
- **WAIT pairing:** disconnected WAIT ticks → `pairingRedirected` votes → confirm snapshot → cancel(old) → publish(new)
- **Final admit:** `prepareWorld` → `bindAdmissionOk` + `diskIdleForReconnect` → else stay WAIT
- **Handoff:** cancel wait + `scene_upload` receiving → keep; terminal job **or** cleared upload → complete handoff
- **Reconcile:** decision → `@pending_mode` → `pending_continuation_ok?` / status-readonly under manual resume

## Tests run

- Ruby: `ruby_auto_sync_harness` OK; `ruby_stability_harness` OK (`cycles=12 parts=12 commits=12`)
- Core unittest: **Ran 405 tests** — **OK (skipped=7)** including `test_e30d5_2_undo_persist`, `test_e30d5_2_stale_undo`, `test_e30d5_3_stability`
- Minecraft GameTest: `runPanelGameTest -I ../tools/panel-smoke/smoke.gradle` — **BUILD SUCCESSFUL** (E27 live-save `stateFile` + bridge-identity `/v1/bind`; E30D52 production paths)
- `package.py` + `check_package.py`: **0.10.55** OK (jar / rbz / core zip)

## Remaining / next

- D5-20 process kill, live SketchUp, reverse ACK, **E28** — **NOT RUN**
- After pass: stop new theoretical refactor tracks → **E28** real three-end acceptance
