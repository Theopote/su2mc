# Phase 2.3e Wave E-C Closeout (0.10.26)

## Scope

Lifecycle / persistence / segmented-upload reliability closeout after E-C (0.10.25). No new user features; no SyncBridge state-machine split (P2-02 deferred).

**Architecture freeze (unchanged):** WAL Group 64 · Prefetch 2 · Max Tickets 3 · World mutate soft budget 2 ms · no ChunkSection / setBlockState flag changes · non-destructive sync · undo stamp semantics unchanged.

## Remediation map

| ID | Work | Location |
| --- | --- | --- |
| EC-R03 | Prepared recheck drains BEGIN WAL; assert natural `!batchWalDirty` (no dirty stomp) | `McPerfBaseline.runPreparedChunkRecheck` |
| EC-R04 | `shutdownGracefully` single monotonic deadline | `PersistenceWorker` |
| EC-R05 | Timeout gate hold + same/other archive reclaim | `Phase23eEcChecks.ecR05WorkerTimeoutReenter` |
| EC-R06 | Payload append truncate-on-fail; corrupt blocks staging | `payload_uploads._append_encoded` |
| EC-R07 | Identity cancel + bind-generation supersession; `/v1/payload/cancel` | `payload_uploads` / `server.py` |
| EC-R08 | Incremental SHA-256 fingerprint (no raw concat) | `_payload_fingerprint` |
| EC-R09 | Core + GameTest regressions | `test_payload_uploads` / EcChecks |

## Explicit deferred

- P2-02 SyncBridge Batch/Undo/Recovery extract — after Phase 2.3e freeze.
- Wave E-D / 50万–100万 / SketchUp live demos.
- Streaming JSON parser; async Undo Notice.

## Verification

- Core `unittest discover`: **215 OK** (1 skipped), incl. EC-R06–R09 payload cases.
- `runPanelGameTest` without `SU2MC_MC_PERF` / `_LARGE` / `_XLARGE`: **BUILD SUCCESSFUL**; result JSON lists `phase23e E-C closeout EC-R03-R09`.
- Prepared-recheck path uses production BEGIN drain (no `batchWalDirty` stomp).
- Version **0.10.26**.
