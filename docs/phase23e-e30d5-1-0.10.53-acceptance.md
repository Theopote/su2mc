# E30-D5.1 — 0.10.53 Cross-End Transaction Consistency

**Baseline:** `6134665` · **Version:** 0.10.53  
**Scope:** D4-R25–R30, D4-T03, D5-01–08  
**Freeze held:** no MC class splits; G64 / Prefetch 2 / Max Tickets 3 / 2 ms; Mesh Definition + Instance retained; no E29 reopen.

## Results

| ID | Status | Fix / evidence |
|----|--------|----------------|
| D4-R25 | PASS (harness) | `pending_continuation_ok?` + `auto_sync_tick!`; manual-resume pauses block `send_pending` without requiring `auto_wanted` |
| D4-R26 | PASS (harness) | Handoff `:core_cancel_then_wait`; confirm before bind; token published only after Core terminal |
| D4-R27 | PASS (harness+unittest) | Computing / align_upload_index / hold_storage_fault / requery; no remint on index skew |
| D4-R28 | PASS (harness) | Same-doc `:bind` preserves `@replace`; first/switch/scope/roots force replace |
| D4-R29 | PASS (harness) | Entities `add_observer` false not recorded; incomplete coverage bumps mesh cache |
| D4-R30 | PASS (harness) | `@pending_generation` at payload; `@accepted_generation` only on commit/idempotent_complete |
| D4-T03 | PASS | Production `auto_sync_tick!` + Fake HTTP request counts in `ruby_auto_sync_harness.rb` |
| D5-01 | PASS (Core) | Duplicate part keeps request identity (`test_d5_01`) |
| D5-02 | PASS (Core) | Commit replay after complete (`test_d5_02`) |
| D5-03 | PASS (Core) | Restart demotes computing (`test_d5_03`) |
| D5-04 | PASS (stub) | Storage fault hold via `hold_storage_fault` + Ruby resume gate |
| D5-05 | PASS (Core+harness) | Cancel old then new request; handoff wait |
| D5-06 | PASS (Core) | Late old session rejected (`test_d5_06`) |
| D5-07 | PASS (harness) | Budget pause zero uploads; clear + tick resumes |
| D5-08 | PASS (code) | Reverse import dirty suppress retained; live ACK path **NOT RUN** |

## Production call chains

- **Timer:** `auto_sync_tick!` → `pending_continuation_ok?` → `send_pending` else `auto_admission_ok?` → export
- **Pending admission:** identity + `!storage_fault` + empty manual-resume reasons (ignores `auto_wanted`)
- **Handoff:** confirm → cancel `/v1/scene/cancel` → status poll → `complete_document_handoff!` → new token
- **Reconcile:** complete → computing wait → storage hold → align `next_index` → staging resume/remint

## Tests run

- All Ruby harnesses (auto-sync / lifecycle / recovery / sync_job / mesh / edit / incremental / scene recovery)
- Core unittest: **392** OK (7 skipped) including `test_e30d5_1_cross_end.py`
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- `package.py` + `check_package.py`: **0.10.53** OK

## Remaining risk / NOT RUN

- Live SketchUp edit-context / reverse ACK — **NOT RUN**
- E28 — **NOT RUN**
- Next: **E30-D5.2** Core ↔ Minecraft combined faults (no further D4 architecture expansion)
