# E30 — 0.10.56 Final Defect Closure & E28 Readiness

**Version:** 0.10.56  
**Baseline:** `4b352a1`  
**Scope:** D5-R12–R16 + CI stability harness  
**Freeze held:** G64 / Prefetch 2 / Max Tickets 3 / 2 ms; no core class splits; no E29 reopen; no ChunkSection bypass; WAL / Owned / Undo Stamp / player-protect / Mesh Definition + Instance retained.

## Results

| ID | Status | Evidence class | Notes |
|----|--------|----------------|-------|
| D5-R12 | PASS | Core unittest (payload) | `check_undo_payload` allows matching undo_recovery through part/assemble; wrong undo_id / batch still blocked |
| D5-R13 | PASS | Core unittest (reload) | After recovery clear, second durable checkpoint persists `ready`; Engine reload without further writes |
| D5-R14 | PASS | Core unittest | Stale-epoch undo always `_ack_clear` (keep desired); redispath SET; no material-equality skip |
| D5-R15 | PASS | Ruby harness | `set_scope` / `select_roots` abort when `switch_or_rebind_document!` is false; handoff keeps hash baseline |
| D5-R16 | PASS | Ruby harness | Manual pause clear → `:wait_reconcile`; status decision → `:ready_to_resume` before upload |
| CI stability | PASS | Ruby harness in CI | `ruby_stability_harness.rb` executed (not syntax-only) |
| E28 | NOT RUN | live | Real three-end acceptance |
| Live SketchUp edit | NOT RUN | live | Edit context |
| Reverse ACK | NOT RUN | live | Reverse import ACK |
| MC process kill | NOT RUN | process kill | Unsaved chunk exit |

## Production call chains

- **Segmented undo recovery:** checkpoint fail → `undo_recovery` → payload part/assemble via scoped gate → idempotent `engine.undo` → durable flush → restore ready → durable ready snapshot
- **Stale undo:** late epoch → clear ack, keep desired → SET redispath (MC UndoOutstanding isolates apply)
- **Scope/roots:** switch/handoff false → no scope/roots/hash mutation
- **Manual resume:** pause clear → wait_reconcile → `accept_status` decision → send_pending

## Tests run

- Ruby: `ruby_auto_sync_harness`, `ruby_stability_harness`, `ruby_document_lifecycle_test` (+ existing CI Ruby suite)
- Core unittest: **Ran 407 tests** — **OK (skipped=7)** including R12–R14 cases
- Minecraft GameTest: `runPanelGameTest -I ../tools/panel-smoke/smoke.gradle` — **BUILD SUCCESSFUL**
- `package.py` + `check_package.py`: **0.10.56** OK

## Remaining / next

- E28 real three-end checklist drives further fixes
- No E30-D6/D7 theoretical refactor tracks
