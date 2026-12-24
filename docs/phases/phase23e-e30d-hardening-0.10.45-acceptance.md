# Phase 2.3e — E30-D Ownership Contract Final Hardening (0.10.45)

Baseline: `9ae1fd429a1bed14dde48ba24289a8c254347030` (0.10.44)  
Ship: **0.10.45**  
Scope: E30-D-R07～R11 only. No E29 reopen, no SyncBridge / G64 / setBlockState changes, no E30-D3 Minecraft lifecycle implementation.

## Summary

| ID | Priority | Result |
|----|----------|--------|
| R07 | P1 | Pass — Owned rebind clears inflight before requeue |
| R08 | P1 | Pass — tombstone prune never evicts live batch refs |
| R09 | P1 | Pass — Fresh SET uses `_ack_write` + revoked gate |
| R10 | P2 | Pass — resume_pending sticky CTA; Auto Sync stays off |
| R11 | P2 | Pass — Complete session match; staging fields required; recovery finalize clears sync UI |
| E28 | — | **NOT RUN** |
| E30-D3 | — | Deferred (behavior matrix next; no code this ship) |

## R07 — Rebind vs Inflight

**Root cause:** Same-session Owned rebind bumped `bind_generation` and cleared retired, but kept `inflight`. `batch()` re-dispatched the old batch while ACK rejected old generation; `requeue()` excluded inflight positions.

**Fix:** Clear `self.inflight = None` before prune/requeue on same-session Owned rebind ([engine.py](../core-server/src/su2mc_core/engine.py)).

**Tests:** `OwnedRebindInflightTests` — empty / partial / full Owned + Core restart (`test_e30d_restart.py`).

**Reachability:** Same-session Owned rebind (MC reconnect usually new session). Residual: late ACK of discarded batch_id → Unknown/Conflict (expected).

## R08 — Tombstone GC

**Root cause:** Soft cap could evict floors still referenced by inflight/retired ops; undo did not always prune.

**Fix:** Cap applies only to **unreferenced** tombstones; referenced floors never evicted. Undo calls `_prune_ack_seq_tombstones()`.

**Tests:** referenced survival above cap; undo overflow bound (`OwnershipConflictMatrixTests`).

**Residual:** Total `acknowledged_seq` may temporarily exceed 64 while batches remain live — intentional.

## R09 — Fresh SET

**Root cause:** Fresh SET wrote `acknowledged` without seq/revoked checks → Inflight SET → Undo → ACK could resurrect ownership.

**Fix:** Fresh SET uses `_ack_write` when not revoked; metrics/blocked/forced Fresh semantics retained.

**Tests:** `test_inflight_set_undo_then_fresh_ack_ignored` (+ existing retired late-ACK matrix).

## R10 — Resume Pending UX

**Root cause:** `:resume_pending` was a no-op with no CTA; `@auto` stayed false after storage fault.

**Fix:** Sticky `RESUME_PENDING_NOTICE` (Auto Sync still off; click 立即同步). No timer / no auto re-enable.

## R11 — Identity / Terminals

**Root cause:** Complete ignored job session; empty staging sid/rid/next_index could still resume; recovery finalize left stale stage/progress/`@processing_job`.

**Fix:** Require job session_id; fail-closed on empty staging identity/index; non-commit finalize clears sync UI fields. Modes: Upload Accepted (`:commit_success`), Scene Complete (`:idempotent_complete`), Upload Abandoned (`:clear_pending`).

**Tests:** Ruby harness extras + existing staging matrix.

## Verification

- Core unittest: **387** ran, **OK** (5 skipped); includes `test_e30d_hardening_045` + ownership/restart suites
- Ruby recovery harness: **ok**
- Package / `check_package`: **0.10.45** green (`dist/su2mc-0.10.45.*`)
- E30-C mid: emitted during Core discover (`E30C_LONG_A` mid ops=100)
- Minecraft GameTest: not re-run locally this cycle (architecture freeze; CI gate)
- E28: **NOT RUN**

## Next

Enter **E30-D3** with a Minecraft world / dimension / creative / Core / Persistence Worker behavior matrix (product first). D3-01 dimension pause is the starting draft — no large SyncBridge refactor in the first D3 slice.