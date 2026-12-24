# Phase 2.3e Wave E-B — Player Protection & Undo (0.10.24)

Architecture remains frozen from 2.3d.3:

| Parameter | Value |
| --- | ---: |
| WAL Group | 64 |
| Prefetch | 2 |
| Mutation budget | 2 ms |
| Max tickets | 3 |

**IDs:** Phase **2.3e E09–E15** (+ EA-R01–R05). Not 2.3c.3 WAL E-numbers.

## Contracts under test (unchanged)

- `canModifyOwnedBlock`: owned id + live BlockState match + no BlockEntity.
- Undo stamp = `session_id:revision`; new stamp replaces prior undo window.
- Undo skips player-edited cells (world ≠ expected).
- Core `revoked` blocks do **not** auto refill; only an explicit scene with `clear_revoked=true` may regen those cells.
- Non-destructive: no orphan `release` (EA-R03 extends E07/E08).

## Acceptance matrix

| ID | Item | Automation |
| --- | --- | --- |
| E09 | Player building at target not overwritten | `Phase23eEbChecks` |
| E10 | Resync after player edits managed cell | Full batch path |
| E11 | Undo after player edit | Preserve edited; clear matching |
| E12 | Multi-batch / multi-revision undo scope | rev1 A+A2 then rev2 B |
| E13 | Post-undo auto vs explicit regen | Core revoked / clear_revoked |
| E14 | Partial undo conflicts | Mix edited + clean |
| E15 | COMMIT / Notice / tickets | Stronger notice count + residual 0 |
| EA-R01 | Incrementing revision on synthetic batches | `Phase23eEaChecks` |
| EA-R02 | ACK session/batch_id/results length | drainBatch inspect |
| EA-R03 | Shrink / selection replace / overlap move | `test_phase23e_eb` |
| EA-R04 | Mid-gen scene + late ACK | `test_phase23e_eb` |
| EA-R05 | Ticket / temp cleanup | Ea/Eb `finally` |

## Out of scope

Real SketchUp, E-C formal connect (P1-01), E-D perf, changing undo stamp semantics, player-edit provenance beyond BlockState match.

## Verification

- Core unittest incl. `test_phase23e_eb`
- `runPanelGameTest` (no PERF/XLARGE)
- Version **0.10.24**
