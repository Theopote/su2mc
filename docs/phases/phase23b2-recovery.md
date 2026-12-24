# Phase 2.3b.2 — Recovery Boundary Finalization

## Scope

Close ownership-recovery boundary gaps from Round-21 acceptance. No async disk I/O (2.3c). Version **0.10.5**.

## Replay vs append LSN

| Variable | Role |
|----------|------|
| `ownedCheckpointLsn` / `replayFromLsn` | LSN of the **loaded** checkpoint file (`loadedCp.source()`), including empty owned maps |
| `nextWalLsn` | Append counter = `max(metadata, primary, bak, wal) + 1` |

Never use `Math.max(stateLsn, bakLsn)` as the WAL replay filter. Compact floor remains `min(primary, bak)`.

## `batch_recovered`

When an open pending batch finishes ownership recovery and is cleared, append:

```json
{"type":"batch_recovered","batch_id":"…","session_id":"…","revision":N,"lsn":…}
```

Semantics: validated ownership kept; remaining ops abandoned; no Core ACK for the old batch; group closed. Not a full `batch_commit`.

## Undo ownership deltas

Successful undo removes append Batch WAL rows:

```json
{"type":"owned_delta","cause":"undo","owned_remove":true,"pos":[x,y,z],"lsn":…}
```

Load order: checkpoint → WAL (batch + owned_delta) → undo journal (UI / belt-and-suspenders reconcile) → undo notice.

## Committed WAL validation

`BatchRecovery.validateWalGroup` runs on each committed group before `collectOwnedDeltas`: RESULT index/pos/`owned_set`/`owned_remove`, successful RESULT states, LSN monotonicity, terminal completeness (skipped for `batch_recovered`), BEGIN/terminal identity+revision.

## Durable recovery block

Lean state fields: `wal_recovery_blocked`, `wal_recovery_error`, `wal_quarantine_path`. Survives world leave/re-enter. Cleared only when the lean flag is removed after a successful repair path.

## COMMIT step idempotency

In-memory (+ lean `commit_durable`): `COMMIT_DURABLE` → `METADATA_DURABLE` → `ACK_READY`. Never re-append `batch_commit` after the marker is durable. Checkpoint failure after COMMIT pauses maintenance only.

## WAL append safety

`FileChannel.write` loops until the buffer is empty; partial failure truncates back to the pre-append size (or quarantines).

## Exit-gate GameTests

1. Bak LSN=100 + corrupt primary + metadata LSN=200 → replay WAL 101+
2. Open C recover → `batch_recovered` → D → restart
3. Undo `owned_delta` vs older bak → no re-own
4. `COMMIT_DURABLE` retry → no duplicate commit
5. Quarantine / mid-corrupt → re-enter still blocked

## Perf counters

`owned_checkpoint_write_bytes` (bytes written this save) vs `owned_checkpoint_disk_bytes` (primary+bak size). `total_persist_bytes` uses write bytes.

100k: `SU2MC_MC_PERF_LARGE=1` → `S3_100k_loaded` via GameTest / phase23a writer; narrative stays in `phase23b-mc-baseline.md`.
