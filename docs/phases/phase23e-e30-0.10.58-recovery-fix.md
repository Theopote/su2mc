# SU2MC — 0.10.58 Minimal Recovery Fix (E28 readiness)

**Version:** 0.10.58  
**Baseline:** `2cc974e983f8420bb013ab5fd5ef7018035a6e11`  
**Scope:** R01 ready_before inherit + R02 rebind checkpoint failure gate only  
**Freeze held:** G64 / Prefetch 2 / Max Tickets 3 / 2 ms; no class splits; no E29 reopen; WAL / Ownership / Undo Stamp / player-protect retained.

## Results

| Task | Status | Evidence class | Notes |
|------|--------|----------------|-------|
| R01 Preserve original ready_before | PASS | Core unittest | Same session+undo_id inherits first-fault `ready_before`; triple fail then recover; restart; ready=false preserved |
| R02 Rebind checkpoint failure | PASS | Core unittest | `_reset_runtime_after_recovery` CP fail → Recovery Required; no undo grant; batch refused; later rebind + scene dispatch |
| E28 live acceptance record | Template | docs | `docs/phase23e-e28-live-acceptance.md` — all rows NOT RUN |

## Production call chains

- **Consecutive undo CP fail:** `_enter_recovery_failure` inherits prior `ready_before` for matching session+undo_id  
- **Successful undo restore:** `_clear_undo_recovery_and_restore` restores ready only if first-fault `ready_before`  
- **Recovery rebind CP fail:** clear undo grant → clear recovery_error → durable fail → `_enter_recovery_failure` (no undo) → Conflict

## Tests run

- Core unittest: **Ran 415 tests** — **OK (skipped=7)** including `test_e30_0_10_58_recovery_fix`
- Ruby: `ruby_auto_sync_harness` OK; `ruby_stability_harness` OK (`cycles=12`)
- Minecraft GameTest: `runPanelGameTest` — **BUILD SUCCESSFUL** (su2mc 0.10.58)
- `package.py` + `check_package.py`: **0.10.58** OK

## Remaining / next

- Execute **E28** live A–C on a simple SketchUp model (`docs/phase23e-e28-live-acceptance.md`)
- Fault-recovery special before release candidate
- No further E30 architecture stages

