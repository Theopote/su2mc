# Phase 2.3d.1 Wave A — Persistence Finale (G01–G06)

Version **0.10.12**. Closes Round-27 reliability gaps before chunk scheduling (G07–G15).
Does **not** change default `WAL_GROUP` (128 remains a later candidate).

## Changes

| ID | Change |
| --- | --- |
| G01 | `BatchPersistPhase.BEGIN_PENDING` — BEGIN `NOT_APPENDED` retains bytes and retries on tick; never mutates until durable |
| G02 | Production reconnect/recovery no longer calls `drainPersistenceForTest` (blocking `Future.get` / sleep / queue pump) |
| G03 | Tick order: `WAIT_OLD_DISK_TASK` + FORCE/BEGIN retry **before** `!connected` early return |
| G04 | Independent-maintenance ACK — durable COMMIT may ACK even if checkpoint/compact/metadata fails (paused + status for retry) |
| G05 | Cold `prepareWorld` without archive gate does not clear state or load owned/WAL |
| G06 | Owned checkpoint sort/JSON encode and WAL compact parse/filter run on `PersistenceWorker` |

## ACK contract (G04)

Periodic checkpoint is storage maintenance. After COMMIT is durable and lean pending is cleared, ACK is published even if owned checkpoint write, WAL compact, or post-compact `writeState` fails. Failures pause generation and set status for independent retry — they must not reopen the committed batch.

## Verification

- PanelGameTest: G01 BEGIN fault → `BEGIN_PENDING` → clear → ACK; G05 gate-blocked prepareWorld; existing E01/E04/E09/F01–F04
- Core unittest unchanged (MC-side wave)
- Real Tick / Group 128 default: deferred to chunk scheduling wave

## Out of scope

- G07–G15 chunk tickets / sliding window
- Default WAL_GROUP change
- Phase 2.3d.2 undo crash window
