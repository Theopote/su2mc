# Phase 2.3c Entry — Recovery Boundary Corrections (T01–T05)

Version **0.10.7**. Closes Round-22 P1 gaps before ordered async disk I/O. No I/O worker thread in this release.

## Acceptance matrix

| ID | Gate | Status |
|----|------|--------|
| T01 | Ownership events replayed in original WAL order | Required |
| T02 | WAL compact rewrites in LSN order | Required |
| T03 | `batch_recovered` seal is idempotent | Required |
| T04 | COMMIT `APPENDED` vs `DURABLE` separated | Required |
| T05 | Pending undo `owned_delta` survives flush failure + blocks notice/bind/checkpoint | Required |

## Same-coordinate ownership order (T01)

| Sequence | Expected owned |
|----------|----------------|
| SET → REMOVE | not owned |
| REMOVE → SET | last SET block |
| SET → REMOVE → SET | last SET block |
| SET → REMOVE → compact → reload | not owned |

Grouping/validation still runs first; ownership application uses `BatchRecovery.collectOwnedDeltasInWalOrder` on the raw row list.

## COMMIT phases (T04)

`NOT_WRITTEN` → `APPENDED` (row on disk) → `DURABLE` (`force` succeeded) → metadata → ACK.

Force failure after append must not re-append `batch_commit`. Lean fields: `commit_appended` / `commit_durable`.

## Out of scope here

Async I/O worker, HTTP retry contract audit (T07), real force counters (T08), 100k baseline run (T09).
