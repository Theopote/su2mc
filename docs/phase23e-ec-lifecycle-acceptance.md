# Phase 2.3e Wave E-C — Lifecycle & Recovery (0.10.25)

Architecture remains frozen from 2.3d.3:

| Parameter | Value |
| --- | ---: |
| WAL Group | 64 |
| Prefetch | 2 |
| Mutation budget | 2 ms |
| Max tickets | 3 |

**IDs:** Phase **2.3e E16–E24** (+ EB-R01–R04, EC-R01–R02). Not 2.3c.3 WAL E-numbers.

## Production fix (EC-R01)

`SyncBridge.stop()` shuts down the PersistenceWorker and **releases** the archive disk gate. It does **not** create a replacement Worker or re-acquire the same save. Worker creation remains in `prepareWorld` on next world entry.

## Acceptance matrix

| ID | Item | Automation |
| --- | --- | --- |
| E16 | Pause mid-generation | `Phase23eEcChecks` |
| E17 | Resume same batch to ACK | EcChecks |
| E18 | Creative park / resume | EcChecks |
| E19 | Core abnormal close + reload | `test_phase23e_ec` |
| E20 | Rebind same target + clear_revoked | `test_phase23e_ec` |
| E21 | Normal exit — worker null, gate free | EcChecks / EC-R02 |
| E22 | Mid-batch exit + re-enter | EcChecks |
| E23 | Multi-archive isolation | EcChecks |
| E24 | Exit during undo READY_TO_SEND | EcChecks |
| EB-R01 | `confirmUndoFromCore` in EbChecks | `Phase23eEbChecks` |
| EB-R02 | Strict pre/post ACK COMMIT nodes | EbChecks |
| EB-R03 | Same-revision multi-batch undo (4+4+2 CI; 64+64+32 under PERF) | EbChecks |
| EB-R04 | Notice coordinate-set assert | EbChecks E14 |
| EC-R01 | stop() lifecycle fix | SyncBridge |
| EC-R02 | Gate/worker asserts after stop | Eb/Ec cleanup |

## Deferred product decisions

- **P1-04:** player-edit permanent revoke of `owned` — not changed this wave.
- Full HTTP SketchUp↔Core continuous undo; E-D perf notice matrix.

## Verification

- Core unittest incl. `test_phase23e_ec`
- `runPanelGameTest` (no PERF/XLARGE)
- Version **0.10.25**
