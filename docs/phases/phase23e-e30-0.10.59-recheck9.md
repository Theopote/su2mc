# SU2MC — 0.10.59 Recheck-9 defect fixes

**Version:** 0.10.59  
**Scope:** Adopt high-confidence findings from `recheck-2026-12-15-9.md` only. No E30 architecture reopen.

## Adopted

| ID | Verdict | Fix |
|----|---------|-----|
| R9-01 | REAL | `_enter_recovery_failure` best-effort durable flush of recovery gate |
| R9-05 | REAL | Missing `ready_before` fails closed (`False`) on load/clear |
| D9P-02 | REAL | WAL `append_blocked` tries `repair_wal_tail`; successful checkpoint clears latch |
| D9P-01 | PARTIAL→fixed | voxelize cancel/budget/deadline at triangle and `(x,y)` as well as `z` |
| D9J-01 | REAL | Remove `frosted_ice` / `suspicious_sand` / `suspicious_gravel` from 280→**277** allowlist; fix catalog facts; sync Java/Ruby lists |
| D9R-01 | REAL | Selection/model empty after deleted/hidden roots aborts sync with message (no silent empty scene) |
| R7-14 | REAL | Same-session rebind demotes computing `scene_job`, clears worker token + `last_request` |
| R9-03 | REAL | Undo payload parts require matching `undo_id` under `undo_recovery`; MC sends `undo_id` on parts |

## Not adopted this round

- R9-02/04/07 and most other P2/P3 (LAN OP, tick budgets, documentation backlog, test-trust debt R7-19…22)
- Full R7 tail closure beyond R7-14
- Claims requiring live E28 measurement

## Tests

- `test_e30_0_10_59_recheck9.py` + updated recovery/payload/persistence/colors
- Full Core unittest expected green after local run
