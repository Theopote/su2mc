# Phase 2.3e — E30-D1/D2 Final Closeout (0.10.44)

审查基线：`e8e7c56`（0.10.43）。**E30-D1/D2 正式关闭**。下一站 **E30-D3**。E28 **NOT RUN**。未重跑 500。架构冻结不变。

## 结论摘要

| 编号 | 优先级 | 结论 |
| --- | --- | --- |
| E30-D-R01 | P1 | **通过** — RELEASE 统一序列；旧 RELEASE 不得清新 SET |
| E30-D-R02 | P1 | **通过** — 所有权序列地板 tombstone；有界回收 |
| E30-D-R03 | P1 | **通过** — Owned rebind 掉队 tombstone + bind_generation 拒旧 ACK |
| E30-D-R04 | P1 | **通过** — `scene_upload` 接入 `/v1/status`；nil fail-closed |
| E30-D-R05 | P2 | **通过** — 同身份 complete 先于 base_revision |
| E30-D-R06 | P2 | **通过** — `finalize_upload_terminal!` 统一终态 |
| E28 | — | **NOT RUN** |
| 下一站 | — | **E30-D3** |

## R01 — 迟到 RELEASE

- **根因：** stale/新鲜 RELEASE 调用 `_ack_clear`，无序列比较。
- **路径：** `_apply_ack_transaction` → `_ack_release(p, seq)`。
- **改动：** `seq <= floor` no-op；否则清 material、保留 floor=seq。
- **测试：** `test_old_release_does_not_clear_newer_set`；`test_stale_release_clears_orphan`（更高 seq）。

## R02 — 序列地板生命周期

- **根因：** `_ack_clear` 同时 pop seq → 旧 SET 地板回 0。
- **路径：** `_ack_release` / `_ack_clear(..., floor=)` / snapshot 持久化 tombstone。
- **改动：** tombstone 保留；`_prune_ack_seq_tombstones` 仅硬顶驱逐（不因 batch 离队立刻删）。
- **测试：** `test_release_then_older_set_does_not_resurrect`；undo/WAL restore；`AuthorityIdentityTests`。

## R03 — Owned Rebind

- **根因：** 只抬 Owned 内 floor；同会话保留 retired。
- **路径：** `_ack_bind_owned` 掉队 tombstone；同会话 bind 清 retired；`_validate_ack` 拒 `bind_generation < current`。
- **测试：** `test_empty_owned_rebind_rejects_prebind_retired_ack`。

## R04 — Staging 真实接口

- **根因：** Ruby 矩阵依赖 `scene_upload`，Core status 未返回。
- **路径：** `SceneUploads.summary()` → `server.py` 合并（分锁）；Ruby fail-closed。
- **改动：** `{session_id, request_id, status, next_index, started}` + `staging_status` 别名；禁止整文件哈希。
- **测试：** `test_e30d_status_upload.py`；`ruby_scene_upload_recovery_test.rb`。

## R05 — Complete 序

- **根因：** base_revision 先于 scene_job complete → 完成仍 re-export。
- **路径：** `pending_safe_after_recovery?` 重排。
- **测试：** Ruby「base=30 / rev=31 / job complete → idempotent」；他 request complete 不误完成。

## R06 — 统一终态

- **根因：** Commit 与 idempotent_complete 清理不一致。
- **路径：** `finalize_upload_terminal!`；Commit / idempotent / clear 共用。
- **测试：** Ruby harness + 代码审查 Commit 回调。

## 本机核验

- Core unittest：`370 OK (skip 5)`
- Ruby recovery：ok
- `SU2MC_E30C=mid`：Mode A/B OK
- Package / `check_package`：0.10.44 绿
- **未跑：** 完整 500；E28 SketchUp Live；GameTest 本机未复跑（依赖 CI）

## 剩余风险

- Tombstone 硬顶驱逐在极端 churn 下可能让极旧 ACK 在无引用时短暂可写（需 Owned rebind 收敛）。
- Staging `expired` 依赖 TTL 时钟；轮询本身不扫盘。

## 版本钉

七处 + McPerf / E29 ship → **0.10.44**。
