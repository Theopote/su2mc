# Phase 2.3e — E30-B Persistence Resource Optimization (0.10.39)

审查基线：`3b86395`（0.10.38）。
本轮：收尾 E30-A Worker 提交一致性，落地 Snapshot **Clipped Delta**。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-A-R01 Scene 提交与回执同 gen 契约 | **通过** — `scene()` 持锁前校验 `bind_generation` (+ token) |
| E30-A-R02 Worker Token + cancel 泄漏 | **通过** — 运行时 `_active_worker_token`；Computing WAL 后再注册 cancel |
| E30-A-R03 Recovery UX + 故障保留 | **通过** — Ruby `recovery_error` 优先；历史 Owned/Revoked 测 |
| E30-B01 Clipped Delta 序列化 | **通过** — Snapshot 写 `clipped_delta*`，运行时保留完整 `scene_target` |
| E30-B02 恢复安全 | **通过** — 裁剪/高度/Undo/bak/旧格式/非法材料 |
| E30-B03/B04 体积测量 | **通过** — 见 §4；无裁剪时 delta≈0 |
| E28 SketchUp Live | **NOT RUN** |
| 架构冻结 | **保持** G64 / Prefetch 2 / Max Tickets 3 / 2 ms |

## 1. Rebind 契约

同 Session rebind 只要 bump `bind_generation`，旧 Worker 对 **数据提交与终态回执** 同时失效。不引入「仅刷新 Owned 仍算完」特例。

## 2. E30-A 收尾

- [`engine.py`](../core-server/src/su2mc_core/engine.py)：`_begin_computing_job`、`_worker_may_commit_scene`、token 感知 publish/demote。
- [`uploads.py`](../core-server/src/su2mc_core/uploads.py)：传 gen+token 入 `scene` / finalize。
- [`main.rb` `accept_status`](../su-plugin/su2mc/main.rb)：`recovery_error` / `wal_append_blocked` 优先于「已连接」。
- 测：[`test_e30_receipt_recovery.py`](../core-server/tests/test_e30_receipt_recovery.py)、[`test_e30b_clipped_delta.py`](../core-server/tests/test_e30b_clipped_delta.py)。

## 3. Clipped Delta

契约：`SceneTarget = Desired ∪ ClippedDelta`；两者不重叠；不含 Revoked。

- Snapshot：**不再写**完整 `scene_target*`；写 `clipped_delta` / `clipped_delta_units`。
- Load：有 legacy `scene_target` 则照旧；有 `clipped_delta` 则重建；否则 Desired 回退。
- 运行时内存仍保留完整 `scene_target`（高度 shrink→expand / Undo 路径不变）。

## 4. 测量

基线工作树：`3b86395` + dirty（本轮改动未提交）。Ship **0.10.39**。

| 场景 | 结果 |
| --- | --- |
| 137K first_generate（无裁剪） | `target_blocks=137396`；`clipped_delta_pair_json_bytes=4`；legacy `scene_target` pair **10,001,754** B；节省 **≈10.00 MB** |
| Snapshot 文件 | **14,436,934** B（仍含 desired/meshes/…）；`has_scene_target_key=false` |
| 存储子计时 | build 222 ms / encode 159 ms / write 19 ms / promote 205 ms |
| Core unittest | **322 OK (skip 4)**；含 E30-A/B 与默认 CI 闸 |

历史对照：0.10.37 双份 target pair ≈ **10.3 MB**；无高度裁剪时该重复项本轮压到空数组开销。

WAL：观测 `append_blocked` + `repair_wal_tail`；**未**缩短 checkpoint，**未**自动删除恢复文件。

## 5. 版本钉

七处 + McPerf / E29 ship 字符串 → **0.10.39**。

## 6. 旧 Core 降级限制

不识 `clipped_delta` 的旧 Core 加载新 Snapshot 时：若无 legacy `scene_target`，只能回退 Desired（裁剪层丢失）。升级后先用识 delta 的 Core 再恢复；运行时完整 `scene_target` 本轮不重构。

## 7. 移交

- **E28**：继续 NOT RUN。
- **E30-C**：长时间连续增量与内存增长（见 `phase23e-e30c-0.10.40-acceptance.md`）。
- 可选后续：精简运行时 `scene_target` 内存表示（本轮刻意未做）。

## 架构冻结

不改 G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 `setBlockState` flags；无 ChunkSection bypass；不弱化非破坏性同步、WAL、Undo、玩家保护。不做 500K/1M。
