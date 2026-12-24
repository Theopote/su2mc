# Phase 2.3e — E30-C Long-running Incremental Sync (0.10.40)

审查基线：`a45a9f2`（0.10.39）。架构冻结不变。E28 继续 **NOT RUN**。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-B-R01 SketchUp 状态拆分 + fault 门禁 | **通过** — `@core_connected` / `@scene_ready` / `@storage_fault`；Session 生命周期先于 fault UI |
| E30-A-R04 Worker 提交点语义 | **通过** — checkpoint 后终态 `complete`；token 收紧；提交前 rebind 仍 demote |
| E30-B-R02 Clipped Delta 边界 | **通过** — 真部分裁剪；Undo/重启/高度扩大；load 不变量 sanitize |
| E30-C01 Mode A drain | **通过（烟测）** / **长跑 env 门控** — `SU2MC_E30C=1\|100\|500` |
| E30-C02 Mode B inflight | **通过（烟测）** / **长跑 env 门控** |
| E30-C03 资源采样 | **通过** — 采样写入 `.su2mc/e30c-*-latest.json`（长跑时） |
| E30-C04 中途 Core 重启 | **通过（烟测 + 长跑半程）** |
| E28 SketchUp Live | **NOT RUN** |
| 架构冻结 | **保持** G64 / Prefetch 2 / Max Tickets 3 / 2 ms |

## 1. SketchUp 状态（E30-B-R01）

语义：

- `@core_connected` = HTTP status 成功（不读 `Engine.ready`）
- `@scene_ready` = `data['ready']`
- `@storage_fault` = `recovery_error` 或 `wal_append_blocked`
- `sync_now` / `send_pending` / 重试 Timer / `connect` 回调共享 `return if @storage_fault`

面板六态：未连接 / 存储异常 / 已连接未绑点 / 可同步 / 同步中 / 游戏离线。

## 2. Worker 提交点（E30-A-R04）

- Checkpoint 成功记下 `_worker_committed_token`。
- Finalize 在 gen/token 失配时：若本 request 已提交 → 仍 `persist_scene_job(complete)`；未提交 → 维持 demote。
- 正式 Worker 不可走 `token is None` 宽松分支（active computing token 存在时）。

测：[`test_e30_receipt_recovery.py`](../core-server/tests/test_e30_receipt_recovery.py)。

## 3. Clipped Delta 边界（E30-B-R02）

- 真部分裁剪：`desired` 与 `clipped_delta` 同时非空且不交。
- Load：`Desired ∩ Delta = ∅`；`SceneTarget ∩ Revoked = ∅`；违规 sanitize drop + log。
- 高度 shrink → Undo → 重启 → expand：裁剪层可恢复；Revoked 不回填。

### 旧 Core 降级限制

不识 `clipped_delta` 的旧 Core 读到新 Snapshot 时：若无 legacy `scene_target` 键，会退回 Desired-only（丢失裁剪层）。升级路径：先升 Core 再恢复含 delta 的状态；运行时完整 `scene_target` **不**重构。

亦见 [`phase23e-e30b-0.10.39-acceptance.md`](phase23e-e30b-0.10.39-acceptance.md)。

## 4. 长时间连续增量（E30-C）

基座：`fixture_e29_100k`（≈137K）。固定 seed。

| 门控 | 行为 |
| --- | --- |
| 默认 CI | 小 fixture Mode A/B 烟测 + 重启权威一致性（始终跑） |
| `SU2MC_E30C=1` 或 `100` | Mode A 100 ops + Mode B 20 ops；写 `.su2mc/e30c-long-sync-latest.json` |
| `SU2MC_E30C=500` | Mode A 500 ops + Mode B 40 ops |

收敛条件以 Core Desired / Units / Revoked / Revision + 队列 idle 为准（**非**「世界==Desired」）。

**未跑满 100/500 不得标长跑 PASS。** 本验收默认 CI 烟测绿；长跑证据需本地或可选 job 引用 JSON。

测：[`test_e30c_long_sync.py`](../core-server/tests/test_e30c_long_sync.py)。

## 5. 本机核验

- Core unittest（默认门控，无 `SU2MC_E29_INCR` / `SU2MC_E30C`）：**331 OK (skip 7)**。
- E30-C 长跑：默认 CI 不跑满；需 `SU2MC_E30C=1|500` 证据 JSON 才可标长跑 PASS。

## 6. 版本钉

七处 + McPerf / E29 ship 字符串 → **0.10.40**。

## 7. 移交

- **E28**：继续 NOT RUN。
- 可选：干净 SHA 下跑满 `SU2MC_E30C=500` 并归档采样曲线。

## 架构冻结

不改 G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 `setBlockState` flags；无 ChunkSection bypass；不弱化非破坏性同步、WAL、Undo、玩家保护。不做 500K/1M。
