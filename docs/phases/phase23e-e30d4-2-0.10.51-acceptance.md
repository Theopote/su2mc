# E30-D4.2 — 0.10.51 Document Recovery & Geometry Consistency

**Baseline:** `054c4ed` · **Version:** 0.10.51  
**Scope:** D4-R07–R14, D4-T01, D3-T05  
**Freeze held:** no further MC class splits; G64 / Prefetch 2 / Max Tickets 3 / 2 ms; Mesh Definition + Instance architecture retained.

## Results

| ID | Status | Fix / evidence |
|----|--------|----------------|
| D4-R07 | PASS (harness) | `auto_wanted` vs effective; leave/return in [`document_lifecycle.rb`](../su-plugin/su2mc/document_lifecycle.rb); UI/timer in [`main.rb`](../su-plugin/su2mc/main.rb) |
| D4-R08 | PASS (harness) | `document_paused` vs `@sync_abort` user cancel; dirty preserved; health poll while reconcile pending |
| D4-R09 | PASS (harness) | `switch_or_rebind_document!`; `set_scope` / `select_roots` no longer wipe pending directly; `@replace=true` in reset |
| D4-R10 | PASS (harness) | `geometry_changed` fail-closed (no `model \|\| @model`); per-observer attach tracking |
| D4-R11 | PASS (harness) | Reverse durable dedup = `reverse_session` + `reverse_job`; runtime `object_id` not persisted for dedup |
| D4-R12 | PASS (math harness) / live **NOT RUN** | [`ruby_edit_transform_test.rb`](../tools/ruby_edit_transform_test.rb) — formula retained; world verts cancel for shared/nested/scale |
| D4-R13 | PASS (harness) | Mesh `cache_epoch`; `SU2MC_FORCE_FULL_MESH=1` / `@force_full_mesh` test bypass; [`ruby_mesh_cache_test.rb`](../tools/ruby_mesh_cache_test.rb) |
| D4-R14 | PASS (harness) | SyncJob `{intent, generation, document_token, job_id}`; clear_revoked gated; cross-doc demotes to automatic |
| D4-T01 | PASS | Lifecycle + recovery harness wired in [`.github/workflows/ci.yml`](../.github/workflows/ci.yml) |
| D3-T05 | PASS (code) | E27-08 pre-snapshots undo targets; ACKED path still asserts blocks (no empty early return) |

## Production call chains

- **Auto:** `toggle_auto` → `@auto_wanted` → `recompute_auto_effective!` → timer gates on `auto_effective_now?`
- **Leave/resume:** `AppLifecycle` → `leave_bound_document!` / `resume_bound_document_if_active!` → pause flags + pending stage table
- **Rebind:** `bind_model` / `set_scope` / `select_roots` → `switch_or_rebind_document!` → `pending_action_on_document_switch`
- **Upload resume:** leave sets `@document_paused`; resume / `sync_now` pending path clears pause; `send_pending` uses `upload_continuation_allowed?(user_cancel:, document_pause:)`
- **Reverse:** `import_reverse_mesh` dedup via `DocumentLifecycle.reverse_duplicate?(session, job)`

## Tests run

- `ruby tools/ruby_document_lifecycle_test.rb`
- `ruby tools/ruby_document_recovery_harness.rb`
- `ruby tools/ruby_sync_job_test.rb`
- `ruby tools/ruby_mesh_cache_test.rb`
- `ruby tools/ruby_edit_transform_test.rb`
- `ruby tools/ruby_incremental_test.rb`
- `ruby tools/ruby_scene_upload_recovery_test.rb`
- Core unittest: **387** (1 flaky reverse HTTP `ConnectionAbortedError` on first full run; single-test re-run OK)
- Minecraft GameTest (`runPanelGameTest`): **BUILD SUCCESSFUL**
- `package.py` + `check_package.py`: **0.10.51** OK

## Remaining risk / NOT RUN

- **Live SketchUp** edit-context coordinates (nested shared components in real SU) — NOT RUN
- **E28** — NOT RUN
- Long-running auto-sync scheduling → deferred to **E30-D4.3**
