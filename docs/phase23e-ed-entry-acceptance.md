# Phase 2.3e Wave E-D Entry (0.10.28)

## Scope

Close E-C reliability expansion. Ship **ED-00** payload cross-end boundary fixes as the Wave E-D gate. E25–E30 remain backlog after this entry — not claimed pass.

**Architecture freeze (unchanged):** WAL Group 64 · Prefetch 2 · Max Tickets 3 · World mutate soft budget 2 ms · no ChunkSection / setBlockState flag changes · non-destructive sync · undo stamp unchanged · no SyncBridge split.

Baseline: `2be9fb6`.

## ED-00 remediation map

| ID | Work | Location |
| --- | --- | --- |
| ED-00A | Bind staging not superseded by session mismatch; undo still session-bound | `payload_uploads._staging_superseded` |
| ED-00B | `PAYLOAD_SUPERSEDED` → reconnect + new request identity (no same-request loop) | `SyncBridge.recoverPayloadSuperseded` |
| ED-00C | `PayloadCancelIdentity` snapshot; cancel before pairing publish; confirmed StagingCorrupt cancel | `SyncBridge` |
| ED-00D | Cumulative/parts `PAYLOAD_TOO_LARGE`; HTTP 413 includes `code` | `payload_uploads` / `server.py` |

## E25–E30 backlog (not in this ship)

| ID | Focus |
| --- | --- |
| E25 | Continuous incremental sync |
| E26 | Large model segmented transfer |
| E27–E28 | SketchUp → Core → MC end-to-end |
| E29 | Perf baselines (10k / 100k; 500k+ later) |
| E30 | Long-run resource release |

Do not mark SketchUp live or unrun stress rows as passed.

## Verification

- Core `unittest discover`: **227 OK** (1 skipped), incl. ED-00A/B/D payload cases.
- `runPanelGameTest` without PERF/LARGE/XLARGE: **BUILD SUCCESSFUL**; result JSON lists `phase23e E-D entry ED-00`.
- Version **0.10.28**.
