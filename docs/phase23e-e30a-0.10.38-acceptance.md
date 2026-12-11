# Phase 2.3e — E30-A Persistence Failure Recovery (0.10.38)

审查基线：`867e1b63e90cf185a62abd67e88fab82079ef953`（0.10.37）。
本轮目标：消除 Worker 已退出后的幽灵 Computing、隔离旧 Worker 终态发布，并附带 E29 测量修正。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-A01 持续性 WAL / 双重失败 | **通过** — `_enter_scene_receipt_recovery`；非 Computing、非假 Complete |
| E30-A02 旧 Worker 回调隔离 | **通过** — `bind_generation` + identity；superseded → failed |
| E30-A03 故障注入 | **通过** — `tests/test_e30_receipt_recovery.py` |
| E29 测量修正 | **通过** — Commit-to-Complete 从 Commit 发起计时；固定 Color Settings |
| E28 SketchUp Live | **NOT RUN** |
| **E29 专项** | **正式结束** |
| 架构冻结 | **保持** G64 / Prefetch 2 / Max Tickets 3 / 2 ms |

## 1. E30-A01：Receipt Recovery

[`engine.py`](../core-server/src/su2mc_core/engine.py)：

- `finalize_scene_job_after_worker`：尝试 durable 终态 → 再试 durable failed → `_enter_scene_receipt_recovery`。
- Receipt recovery：内存 `failed` + `recovery_error` + `ready=False`；**保留** Desired / Owned / Revoked / Scene；**不**清空 dispatch 队列（不同于整库 `_enter_recovery_failure`）。
- [`uploads.py`](../core-server/src/su2mc_core/uploads.py)：Worker 启动失败 + Failed WAL 失败；`compute()` Complete/Failed 双重失败。
- `scene_direct`：双重失败先 enter recovery 再抛 `RECOVERY_REQUIRED`（不再留下 Computing）。

## 2. E30-A02：旧任务隔离

- Worker 启动捕获 `bind_generation`。
- 终态发布前 `_worker_owns_computing_job`；不匹配则 demote 本 request 的 computing → failed（superseded），不覆盖异 identity Job。
- 确定性测：generation bump 于 terminal 前；computing 中同 session 高度 rebind；cancel 竞态。

## 3. 验收测

[`test_e30_receipt_recovery.py`](../core-server/tests/test_e30_receipt_recovery.py)：

- 持续 Complete+Failed WAL 失败 → recovery_error、staging 保留、后续 Commit `RECOVERY_REQUIRED`。
- Thread.start + Failed WAL 失败 → recovery。
- `scene_direct` 同构。
- Stale worker / cancel race / rebind 后新 request 可达。

## 4. E29 遗留测量

- HTTP：`commit_to_complete_s` 从 **发起 Commit** 起算；局部材质/移动/增构件固定 Color Mode，断言 `changed_cells > 0`；报告 `delta_full_snapshot_bytes` / `delta_backup_promote_bytes`。
- 后续 Real Tick 基线建议干净 Git SHA（本轮不强制重跑长矩阵）。

## 5. E30-B 前置：Scene Target 精简（设计笔记，未改格式）

137K 实测 `scene_target` + `scene_target_units` ≈ **10.3 MB** JSON；无高度裁剪时与 Desired 大量重复。

建议后续（不在本轮落地）：

- Snapshot 保留 `desired` + `desired_units`。
- 另存 `clipped_delta`（仅超出高度的补充映射）；无裁剪时为空。
- 必须保持 Undo / Revoked / `clear_revoked` / 重绑 / 恢复契约。

外推（仅双份 target 序列化粗估）：500K ≈ 37.5 MB；1M ≈ 75 MB。

## 6. 版本钉

七处 pin → **0.10.38**（含 McPerf 默认 `SU2MC_SHIP`）。

## 7. 移交

- **E28**：真机清单全部 NOT RUN — 下一优先产品验收。
- **E30-B**：Snapshot 体积 / WAL 增长 / Clipped Delta。
- **E30-C…E**：长时间同步、生命周期、Undo Persistence 等待。

## 架构冻结（再次确认）

不改 G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 `setBlockState` flags；无 ChunkSection bypass；不弱化非破坏性同步、WAL、Undo Stamp、玩家保护。不做 500K/1M。

---

**E29 大规模性能专项正式结束。** 主线：E28 + E30。
