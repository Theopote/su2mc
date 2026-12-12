# Phase 2.3e — E30-D3.1 Minecraft Lifecycle Admission (0.10.46)

Baseline: `ad2942d9130ef523d3fbb3c0b59c752933a1356e` (0.10.45)  
Ship: **0.10.46**  
Scope: D3-R01 / R02 / R03 only. D3-R04～R06 deferred to E30-D3.2.

## Lifecycle behavior matrix (shipped)

| Lifecycle event | World mutation | Persistence drain | Network |
|-----------------|----------------|-------------------|---------|
| Normal creative (bound dim) | Allow | Normal | Normal |
| User manual pause | Pause | Allow wrap-up | Keep connection |
| Leave bound dimension | Pause | Allow wrap-up | Soft pause |
| Leave creative / spectator | Pause | Allow wrap-up | Soft pause |
| Bound player absent | Pause | Allow wrap-up | Soft pause |
| World exit / other save | Stop | Safe close + invalidate | Invalidate |

Soft hold does **not** retarget `level` to the player’s current dimension.

## D3-R01 / R02 / R03 — changes

Primary file: [`mc-mod/src/main/java/com/su2mc/SyncBridge.java`](../mc-mod/src/main/java/com/su2mc/SyncBridge.java)

| ID | Change |
|----|--------|
| Contract | `LifecycleHoldReason`, `allowsWorldMutation()`, `allowsPersistenceDrain()`; `canGenerate()` → mutation gate |
| R01 | `tickBody` soft-holds `OFF_DIMENSION` when player ≠ bound `level` / `anchorDimension`; status CTA |
| R02 | Absent player → `PLAYER_ABSENT` (never resume); spectator / non-creative → `NON_CREATIVE` |
| R03 | Soft park: **no** `generation++`, **no** `invalidateActivePersistence()`; drain paths still run under hold |
| Mutation wire | `applyTick` / `undoTick` / `undoRecoveryTick` / `undoImport` gated; player protection kept |
| UI | Distinct pause strings for dimension / absent / non-creative |

Hard invalidate remains on `stop()` / pairing redirect / archive switch.

## Tests

- **Simulated** GameTest: [`E30D3LifecycleChecks`](../tools/panel-smoke/src/com/su2mc/smoke/E30D3LifecycleChecks.java) (wired in `PanelGameTest`)
  - A: off-dimension hold / no mutation / return
  - B: player absent must not resume
  - C: soft park keeps `activePersistence` + generation
  - D: `userPaused` sticky across dimension hold
- Existing E-C `e18CreativePark` retained (soft park still releases tickets, keeps owned)
- **NOT RUN this cycle:** real multiplayer dimension portal switch; live PREPARE/RESULT/COMMIT fault injection under park (C covers handle retention only)

## Verification

- Core unittest: **387** OK (5 skipped)
- Ruby recovery harness: **ok**
- Minecraft GameTest: **BUILD SUCCESSFUL** (`E30D3LifecycleChecks` + Ec/Ed/E26/E27 regressions)
- Package / check_package: **0.10.46** green
- E28: **NOT RUN**
- Real player dimension portal switch: **NOT RUN** (simulated gates only)

## E30-D3.2 backlog

- D3-R04: shared `pendingPersistenceCallback` slot → task-identity queue / server-bound dispatch
- D3-R05: capture Worker instance on APPEND→FORCE chain
- D3-R06: WAL compact `join()` must honor remaining time budget

## Residual / observation

- R08 tombstone prune scan cost vs Owned size: measure on next long-sync; no index cache yet
- Soft network park still cancels in-flight payload upload (network lifecycle); WAL handles are preserved
