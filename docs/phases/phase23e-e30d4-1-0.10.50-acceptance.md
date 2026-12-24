# Phase 2.3e — E30-D4.1 SketchUp Document Isolation (0.10.50)

Baseline: `313dd6ee102b45e8f073cb82dea993a8849f1cec` (0.10.49)  
Ship: **0.10.50**  
Scope: D3-R23/R24/T04 Minecraft closeout + D4-R01～R06 SketchUp document ownership. Architecture freeze: no further SyncBridge splits.

## Contracts

| Contract | Behavior |
|----------|----------|
| ACK ≠ COMMIT durability | `publishBatchAck` refuses unless COMMIT already `DURABLE` + meta durable |
| Hop flush ownership | Only live archive server thread consumes business hops |
| One bound SketchUp document | AppObserver + admission; no auto-auth inheritance on switch |
| Reverse import target | Bound **and** active model only |
| Materials non-destructive | Never overwrite existing same-named materials |

## Per-item results

### D3-R23 — ACK publication contract

- **Root cause:** `publishBatchAck` promoted `APPENDED`/`NOT_WRITTEN` to `DURABLE`.
- **Change:** Fail-closed gate; DURABLE only from WAL durable success paths.
- **Evidence:** `E30D3ArchiveLifecycleChecks.ackRejectsNonDurableCommit`; R17 still green.
- **Production reachability:** Yes if ACK called early; gate blocks incorrect publish.
- **Residual:** Live multi-Core handoff NOT RUN.

### D3-R24 — Old server hop flush

- **Root cause:** Flush could proceed when `expected` mismatched live `server`.
- **Change:** Entry requires `expected == server` and `expected.isOnThread()`.
- **Evidence:** `foreignServerFlushDoesNotRunBusiness`.
- **Production reachability:** Yes on integrated-server world switch races.

### D3-T04 — Archive reattach tests

- **Change:** After `stop()`, assert production cleared reconnect/ACK/batch; `reattach` no longer wipes those fields via `clearArchiveFields`.
- **Evidence:** `sameBridgeAToBToA` T04 asserts.
- **Residual:** Full `prepareWorld` still binds world save root (GameTest uses temp attach for isolation).

### D4-R01 — Document lifecycle entry

- **Change:** `AppLifecycle` AppObserver + `DocumentLifecycle` admission helpers; leave/return pauses/restores auto only with user intent.
- **Evidence:** `tools/ruby_document_lifecycle_test.rb`.
- **Residual:** Live SketchUp AppObserver matrix NOT RUN.

### D4-R02 — Observer ownership

- **Change:** Model/Materials/Layers/Geometry events gated by bound document token.
- **Evidence:** Ruby harness observer cases; watched_entities prune in `watch_geometry`.

### D4-R03 — Document state reset

- **Change:** `reset_document_local_state!` / `bind_model` switch clears document-local caches and pauses `@auto`; committed pending kept for reconcile.
- **Evidence:** harness reset keys + pending stage actions.

### D4-R04 — Export / upload identity

- **Change:** Pending stamps `document_token`; `send_pending` / HTTP continuations require bound+pending+active match.
- **Evidence:** harness upload_continuation_allowed.

### D4-R05 — Reverse import

- **Change:** [`reverse.rb`](../su-plugin/su2mc/reverse.rb) requires bound+active; receipt stores `document_token` + session; B cannot receive A job.
- **Evidence:** harness reverse_import_allowed / reverse_duplicate.
- **Residual:** Live SketchUp reverse ACK-loss UX NOT RUN.

### D4-R06 — Non-destructive materials

- **Change:** Skip existing same-named materials; stamp uses palette version (not plugin patch VERSION); temps cleaned in `ensure`.
- **Evidence:** harness material_install_plan + stamp format.

## Verification

- Core unittest: **387** OK (7 skipped)
- Ruby recovery harness: **ok**
- Ruby document lifecycle harness: **ok** (`tools/ruby_document_lifecycle_test.rb`)
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- Package / check_package: **0.10.50** green
- Live SketchUp API / E28: **NOT RUN**

## Next

E30-D4.2 — component definitions, edit context, incremental cache consistency.
