# Phase 2.3c.3 — Checkpoint Async + WAL Outcome Hardening

Version **0.10.10**. Closes Round-25 follow-ups E01–E12 on top of 2.3c.2 Batch hot-path async.
Undo crash-window rewrite remains **2.3d**.

## Product semantics (E10)

SU2MC defaults to **non-destructive incremental generation**:

- Shrinking, deleting, or moving a SketchUp model, or switching the sync selection, does **not** automatically clear already-generated buildings.
- In-game undo only covers the **current recorded generation window**, not arbitrary historical builds.
- Phase 5 may surface “current model / waiting / retained” UI metrics; this phase does not.

## Wave A — WAL write outcomes (E01 / E02 / E09)

`WalWriteOutcome` classifies append+force chains:

| Outcome | Meaning |
| --- | --- |
| `NOT_APPENDED` | Append failed (or never wrote); safe to retry append |
| `APPENDED_NOT_DURABLE` | Bytes on disk, force failed; retry **force only** |
| `DURABLE` | Append + force succeeded |
| `TRUNCATION_FAILED` | Truncate-after-fail blocked further appends |

PREPARE / RESULT / COMMIT share the same outcome → retry mapping. COMMIT append failure must **not** reach ACK via force-only paths (GameTest E01/E09).

## Wave B — Archive disk gate (E03 / E04)

`ArchiveDiskGate` is per-world exclusive:

- `connect` / worker replace acquire the gate; stop releases it.
- A second Worker cannot steal the gate while the previous owner is still registered.
- New writes refuse when another worker still holds the archive.

## Wave C — Durable LSN (E05)

`durableAppliedLsn` advances only after durable WAL apply (not the assigned-ahead `nextWalLsn` cursor).
Owned checkpoint `coveredLsn = max(ownedCheckpointLsn, durableAppliedLsn)` so in-flight assignments cannot leapfrog durable evidence.

## Wave D — Checkpoint / Compact / Metadata async (E06 / E07 / E08)

- Owned checkpoint bytes encode on the server thread; `PersistenceTask.OWNED_CHECKPOINT` writes via Worker.
- Compact / BEGIN + lean metadata stay on the single active persistence task (no parallel pipeline).
- `awaitDiskIdleForRecovery` drains Worker callbacks before recovery / rebind.
- **0.10.10 caveat:** some paths still used Worker + `.join()` (server thread blocked). True non-blocking callbacks landed in **0.10.11** wrap-up — see [`phase23c3-wrapup.md`](phase23c3-wrapup.md).

## Wave E — Docs & perf (E10 / E11 / E12)

| ID | Deliverable |
| --- | --- |
| E10 | README / quickstart / validation retention wording |
| E11 | 1k / 10k / 100k Fast Drain table vs 2.3b (10k P95 6.714 / max 7.866 / 8151 ops/s) |
| E12 | WAL_GROUP 32 / 64 / 128 / 256 Fast Drain 1k contrast (`setWalGroupForTest`) |

Full numbers: [`phase23c3-checkpoint-async-perf.md`](phase23c3-checkpoint-async-perf.md).

### E11 snapshot (Fast Drain, this machine)

| scene | blocks/s | tick_p95 | tick_max | notes |
| --- | ---: | ---: | ---: | --- |
| S1 1k | ~3872 | ~3.07 | ~3.15 | default CI |
| S2 10k | ~10100–10580 | ~1.8–1.9 | ~2.5–2.9 | 2.3b was 8151 / 6.714 / 7.866 |
| S3 100k | ~5081 | ~0.25 | ~12.3 | LARGE exit; cp_bytes ≈ 8.6 MiB |

### E12 snapshot (Fast Drain 1k)

| WAL_GROUP | blocks/s (approx) |
| ---: | ---: |
| 32 | 6.1k–6.9k |
| 64 | 10k–12k |
| 128 | 15k–18k |
| 256 | 20k–22k |

Default production group remains **64**. Larger groups raise Fast Drain ops/s but increase tick max. Default CI still runs S1 (~1k) + PREPARED recheck only.

## Verification

- PanelGameTest: E01 outcome enum, E09 COMMIT append-fail no ACK, E04 gate, E05 covered LSN, seal/compact WAL
- Core unittest (no-release / recovery)
- `mc-mod` + panel-smoke compile; version **0.10.10** across JAR/RBZ/core

## Out of scope

- Rolling back the Batch async state machine
- Strict-sync vs retain mode switch in UI
- Phase 5 retention progress UI
- Multi-world disk scheduler / per-block async tasks
- Undo crash window → **2.3d**
