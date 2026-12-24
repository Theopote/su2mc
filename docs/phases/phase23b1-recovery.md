# Phase 2.3b.1 — Ownership Recovery & Checkpoint Safety

> Superseded for recovery-boundary details by [`phase23b2-recovery.md`](phase23b2-recovery.md) (0.10.5).

## Scope

Reliability fixes only: multi-batch WAL recovery, real WAL LSN, primary/bak checkpoint compact floor, pending lifecycle, migration order. No async disk I/O (2.3c), no UI.

## WAL LSN

- Every Batch WAL row is stamped with monotonic `lsn` at append (`nextWalLsn++`).
- `su2mc-owned.json` / `.bak` `lsn` is the **covered WAL boundary**, not a free-running version counter.
- On load: `nextWalLsn = max(state, primary, bak, wal) + 1`.
- Rows without `lsn` (0.10.3 upgrade) are treated as unreclaimed history during delta collect.

## Multi-batch recovery

```
su2mc-batch.jsonl
  ├── committed groups (begin → prepare*/result* → commit)
  │     └── apply owned_set / owned_remove (lsn > checkpoint_lsn)
  ├── open group (optional trailing incomplete batch)
  │     └── merge prepare/result into pending only
  └── structure / identity failure
        └── quarantine WAL + walRecoveryBlocked (no generation)
```

Validate-then-commit: owned memory is updated only after grouping and pending identity checks succeed.

## Compact floor

After a durable checkpoint save (`FileChannel.force` on temp):

\[
LSN_{\mathrm{compact}} = \min(LSN_{\mathrm{primary}}, LSN_{\mathrm{bak}})
\]

- Missing or unreadable bak ⇒ do not compact past that absence.
- Always retain the current `pendingBatch` open group rows.
- Mid-file corrupt lines abort compact and keep the original WAL.

## Batch lifecycle

| Object | Role |
|--------|------|
| `batch` | In-memory active / ACK-waiting batch |
| `pendingBatch` | Durable recovery journal in lean state |
| ACK | Cleared after Core confirms |

Checkpoints and metadata saves persist **`pendingBatch` only** — never rewrite a completed ACK-waiting `batch` into lean `pending`.

## Migration (0.10.2 → 0.10.4)

1. Load lean state + owned checkpoint (or legacy embedded `owned[]` into memory **without** compact)
2. Load undo + undo notice
3. Replay pending / WAL
4. Then one forced owned checkpoint if migration or post-recovery compact is needed

## Failure policy

| Fault | Behavior |
|-------|----------|
| Mid-WAL corrupt | Keep file, `walRecoveryBlocked`, pause |
| Identity / structure mismatch | Quarantine WAL, block generation |
| Checkpoint save fail | Keep prior CP + WAL |
| Corrupt primary CP | Load bak; if both bad, fail closed |
| Truncated WAL tail | Skip last incomplete line |

## Perf counters

`state_write_bytes`, `owned_checkpoint_bytes`, `batch_wal_bytes`, `batch_wal_compact_bytes`, `undo_log_bytes`, `undo_notice_bytes`, `total_persist_bytes`, plus `undo_tick_ms` / `undo_blocks_per_second`.

100k scenes: `SU2MC_MC_PERF_LARGE=1` → `S3_100k_loaded` in GameTest / `phase23a-mc-baseline.md` writer (narrative comparison stays in `phase23b-mc-baseline.md`).
