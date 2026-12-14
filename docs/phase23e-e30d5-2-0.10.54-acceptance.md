# E30-D5.2 — 0.10.54 Core / Minecraft Combined Fault Recovery

**Version:** 0.10.54  
**Scope:** D5-R01–R05, D5-09–22  
**Freeze held:** no SyncBridge/Batch/Undo/Lifecycle splits; G64 / Prefetch 2 / Max Tickets 3 / 2 ms; no per-batch world save-all.

## Results

| ID | Status | Evidence class | Notes |
|----|--------|----------------|-------|
| D5-R01 | PASS | stub + real Core | undo checkpoint → `RECOVERY_REQUIRED`; evidence kept; idempotent flush clears gate |
| D5-R02 | PASS | GameTest | `bindAdmissionOk`; WAIT re-prepare before bind |
| D5-R03 | PASS | GameTest | confirmed pairing snapshot consumed; mid-WAIT file drift does not silent-bind |
| D5-R04 | PASS | Core unittest | stale-epoch orphan ack cleared; new SET desired preserved |
| D5-R05 | PASS (partial) | GameTest | APPENDED vs durable; far-chunk owned reconcile; process-kill **NOT RUN** |
| D5-09 | PASS | Core | ACK durable + lost HTTP idempotent |
| D5-10 | PASS | Core | ACK-NEXT next-batch identity retained |
| D5-11 | PASS | Core | changed ACK rejected; fresh bind ok |
| D5-12 | PASS | Core | restart preserves inflight batch |
| D5-13 | PASS | GameTest | admission rejects uninitialized / gate-blocked |
| D5-14 | PASS | GameTest | confirmed snapshot vs file drift |
| D5-15 | PASS (prior) | GameTest | A→B→A late HTTP via E30D3ArchiveLifecycle |
| D5-16 | PASS | Core | snapshot / bak promote fail |
| D5-17 | PASS | Core | stale undo vs new SET / orphan |
| D5-18 | PASS | GameTest | player-replaced block not claimed |
| D5-19 | PASS | Core | lost undo response + restart |
| D5-20 | NOT RUN | process kill | real MC exit with unsaved chunks |
| D5-21 | PASS | GameTest | far owned mismatch cleared on load |
| D5-22 | PASS | GameTest | APPENDED blocks diskIdle / ACK-ready |

## Production call chains

- **Undo persist:** memory apply → `_durable_checkpoint(promote_bak=True)` → on fail `_enter_recovery_failure` + `Conflict(RECOVERY_REQUIRED)`
- **Bind admission:** `prepareWorld` → `bindAdmissionOk` → else WAIT + re-prepare → `continueConnectAfterDiskIdle`
- **Pairing:** confirmed snapshot when `pairingSwitchPending`; else file read with mid-WAIT drift guard

## Tests run

- Ruby harnesses (auto-sync / lifecycle / recovery / sync_job / mesh / edit / incremental / scene recovery)
- Core unittest: **403** OK (7 skipped) including `test_e30d5_2_undo_persist`, `test_e30d5_2_stale_undo`, `test_e30d5_2_ack_matrix`
- Minecraft GameTest (`runPanelGameTest` + `E30D52CombinedFaultChecks`): **BUILD SUCCESSFUL**
- `package.py` + `check_package.py`: **0.10.54** OK

## Remaining risk / NOT RUN

- D5-20 real Minecraft process kill with unsaved chunks — **NOT RUN**
- Live SketchUp three-end linkage — **NOT RUN** (E28)
- Next: **E30-D5.3** three-end stability / pre-release
