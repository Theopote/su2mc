# SU2MC — 0.10.57 Final Recovery Patch

**Version:** 0.10.57  
**Baseline:** `f0a91f8`  
**Scope:** Segmented undo retry identity + undo recovery crash boundary only  
**Freeze held:** G64 / Prefetch 2 / Max Tickets 3 / 2 ms; no class splits; no E29 reopen; WAL / Ownership / Undo Stamp / player-protect / Mesh Definition + Instance retained.

## Results

| Task | Status | Evidence class | Notes |
|------|--------|----------------|-------|
| Segmented Undo Retry Identity | PASS | GameTest (reflection) + Core payload | `handleUndoCheckpointRecovery` keeps request_id/parts/commit; COMMIT-only retry |
| Undo Recovery Crash Boundary | PASS | Core unittest | Persist `recovery_error` + `undo_recovery` (+ `ready_before`); mid-checkpoint reload; second CP fail; ready=false not invented; ordinary recovery clears undo grant |
| E28 | NOT RUN | live | Real three-end acceptance |
| Live SketchUp / Reverse ACK / Process kill | NOT RUN | live | — |

## Production call chains

- **Segmented undo persist fail:** keep payload identity → tick `sendNextPayloadPart` → same `/v1/undo/commit` → Core idempotent restore  
- **Staging expired/corrupt:** existing remint / cancel paths unchanged  
- **Crash after first recovery durable:** snapshot retains undo_recovery → reload → same undo_id completes → ready restored only if `ready_before`

## Tests run

- Core unittest: **Ran 411 tests** — **OK (skipped=7)** including `test_e30_0_10_57_undo_recovery`
- Ruby: `ruby_auto_sync_harness` OK; `ruby_stability_harness` OK (`cycles=12`)
- Minecraft GameTest: `runPanelGameTest` — **BUILD SUCCESSFUL** (segmented undo recovery keeps `payloadRequestId`)
- `package.py` + `check_package.py`: **0.10.57** OK

## Remaining / next

- Enter **E28** real three-end acceptance (A–C can start now)
- No further E30 architecture stages
