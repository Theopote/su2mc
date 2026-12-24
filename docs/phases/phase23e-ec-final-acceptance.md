# Phase 2.3e Wave E-C Final Integration Closeout (0.10.27)

## Scope

Last E-C integration closeout before Wave E-D: Minecraft payload cancel loop, unified stale bind/undo staging, machine-readable payload error codes, deterministic Worker timeout + real `SyncBridge.stop()` coverage, staging clear file-first safety, and assert/fault hardening.

**Architecture freeze (unchanged):** WAL Group 64 · Prefetch 2 · Max Tickets 3 · World mutate soft budget 2 ms · no ChunkSection / setBlockState flag changes · non-destructive sync · undo stamp semantics unchanged · no SyncBridge state-machine split.

Baseline: `87b586c`.

## Remediation map

| ID | Work | Location |
| --- | --- | --- |
| EC-R10 | `cancelActivePayload` fire-and-forget `/v1/payload/cancel`; abandon-only call sites | `SyncBridge` |
| EC-R11 | `_staging_superseded()` for bind + undo (generation / binding session) | `payload_uploads` |
| EC-R12 | `Conflict.code` recovery; StagingCorrupt = cancel then remint request | Core + `SyncBridge` |
| EC-R13 | Uninterruptible `TEST_HOLD` + real `stop()` gate/timeout asserts | `PersistenceIoFault` / `Phase23eEcChecks` |
| EC-R14 | File-first `_clear_staging` / `_reset`; receipt replay after clear fail | `payload_uploads` |
| EC-R15 | Full PREPARED-drain exit asserts; mid-write / cancel HTTP / remainingMs | tests + `PersistenceWorker` |

## Explicit deferred

- P2-02 SyncBridge Batch/Undo/Recovery extract — after Phase 2.3e freeze.
- Wave E-D / 50万–100万 / SketchUp live demos.
- Streaming JSON parser; async Undo Notice.

## Verification

- Core `unittest discover`: **223 OK** (1 skipped), incl. EC-R11–R15 payload cases.
- `runPanelGameTest` without `SU2MC_MC_PERF` / `_LARGE` / `_XLARGE`: **BUILD SUCCESSFUL**; result JSON lists `phase23e E-C final EC-R10-R15`.
- Version **0.10.27**.
