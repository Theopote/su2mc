# Phase 2.3e — E29 End-to-End Performance Optimization (0.10.36)

审查基线：`9698c9fec9986153cc917b38b82314ae37af4a7a`（0.10.35）。
本轮目标：真实 HTTP Scene 上传路径的 Job 轻量持久化、测量修正、Real Tick 复测协议与独立产物、Cancel 等待收尾、高度 shrink/expand。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E29-P02-B Scene Job WAL | **通过** — 无变化 HTTP 路径显式全量 Snapshot **0**；有变更 **1** |
| E29-P00-B 测量修正 | **通过** — Color Mode 局部材质；Scene perf 冻结；ACK 独立字段；fsync=`null`；bak promote 细分 |
| E29-P03 归并微基准 | **通过（有实测）** — 100K 队列 + 1/10/100/1000：有序归并墙钟更快 |
| R10-01 Cancel 等待 | **通过（代码+纯 Ruby 逻辑测）** — Session+Request+ConnectionGeneration；本机无 Ruby 解释器未跑脚本 |
| R10-02 高度 shrink→expand | **通过** — `scene_target` 重建；inflight 超高退役 |
| E29-P01 Real Tick ≥3 次 | **已跑 3 次**（本机 JDK 25）；Gen 中位 **239.4** mut/s 已回到/超过 0.10.22；Undo 中位 **179.4** 仍低于 193.2 |
| E28 SketchUp Live | **NOT RUN** |
| 架构冻结 | **保持** G64 / Prefetch 2 / Max Tickets 3 / 2 ms；无 SyncBridge 拆分；无 setBlockState/ChunkSection bypass |

## 1. E29-P02-B：Scene Job 轻量持久化

### 机制

- WAL 新类型 `scene_job`（`session_id` / `request_id` / `state` / 可选 `error`）。
- `Engine.persist_scene_job()`：只写 WAL + `_mark_applied`，**不** `_write_full_snapshot`。
- [`uploads.py`](../core-server/src/su2mc_core/uploads.py) Commit computing / Compute complete|failed / Cancel failed → `persist_scene_job`。
- 恢复：replay `scene_job`；结束后若仍为 `computing` → failed（与快照 demote 一致）。
- Checkpoint 仍嵌入当前 `scene_job`，Compact 后不丢 Job 态。

### HTTP 路径 Snapshot 次数（`test_e29_scene_job_persist`）

| 场景 | 0.10.35 | 0.10.36 实测 |
| --- | --- | --- |
| 首次 / 有实质变更成功上传 | 3 | **1** |
| 符合 heavy_unchanged 的无变化上传 | 2 | **0** |
| Commit 回放 | — | **0** 额外 Snapshot |

崩溃用例：computing WAL → 重启 demote failed；Scene 已 checkpoint 但 complete WAL 未写 → failed + 数据保留；complete WAL 已写 → complete。

## 2. E29-P00-B：测量修正

- 局部材质：固定 **Color Mode**；另测 Single 无效颜色变化（期望 recolored=0）、单方块替换、全局 Single→Color。
- `engine.scene()` 后立即 `freeze_scene_storage`；ACK 累计 `ack_persist_ms` / `ack_wal_ms`。
- `scene_storage_fsync_ms` 缺失为 **`null`**，不用 0 伪装。
- 细分：`build` / `encode` / `write` / `bak` / `compact` / `promote`（含 validate+copy）。

## 3. E29-P03：归并微基准（实测）

原始：[`.su2mc/e29-merge-bench-latest.json`](../.su2mc/e29-merge-bench-latest.json)

| 队列 | 新增 | full_sort median ms | ordered_merge median ms | merge 更快 |
| --- | ---: | ---: | ---: | --- |
| 100K | 1 | ~45–57 | ~3.0 | 是 |
| 100K | 10 | ~43–50 | ~2.7 | 是 |
| 100K | 100 | ~45–52 | ~3.0 | 是 |
| 100K | 1000 | ~43–45 | ~4.5 | 是 |

Unit Cache：单实例 scene 后 entries=1；Chunk-first vs Unit-first 切换 **NOT MEASURED**（报告标明）。

## 4. R10-01 / R10-02

- Cancel wait：`SceneUploadRecovery.cancel_wait_identity` / `resolve_cancel_wait`；`main.rb` 绑定 `connection_generation`；unbind/session 变化 bump 后清除，避免永久 `cancel_blocking?`。
- 高度：`scene_target` / `scene_target_units` 持久化；shrink→expand 恢复；inflight 含超高 op 时退役。

## 5. E29-P01：Real Tick 复测

### 协议（必须执行，禁止只写计划）

```powershell
$env:SU2MC_MC_PERF_RT_ONLY = "1"
$env:SU2MC_GIT_SHA = (git rev-parse --short HEAD)
$env:SU2MC_SHIP = "0.10.36"
# 每次独立 Run ID
$env:SU2MC_PERF_RUN_ID = "r1"   # 然后 r2、r3
cd mc-mod
.\gradlew.bat runPanelGameTest "-Dorg.gradle.java.home=$jdk25" -I ../tools/panel-smoke/smoke.gradle
```

产物：

- `.su2mc/mc-baseline-latest.json`（合并视图，**不可**单独当作跨版本对照）
- `.su2mc/mc-rt-<sha>-<runId>-L23_100k_RT_gen.json`
- `.su2mc/mc-rt-<sha>-<runId>-L23_100k_RT_undo.json`

字段要求：git_sha、run_id、jdk、os、world mutations、idle/productive ticks、mutations_per_s、MSPT（若有）、persist/WAL/chunk 等待归因（现有 Phase 字段优先）。

### 本轮执行状态（本机 Windows 11 · Temurin JDK 25.0.4.1 · `SU2MC_MC_PERF_RT_ONLY=1`）

| 版本 | Runs | Gen mut/s | Undo mut/s | 原始文件 |
| --- | --- | --- | --- | --- |
| 0.10.22（历史） | — | **234.1** | **193.2** | 历史基线 |
| 0.10.34（历史） | — | **170.4** | **116.3** | 历史基线 |
| 0.10.36 r1 | 1 | 232.039 | 169.251 | `mc-rt-9698c9f-r1-L23_100k_RT_{gen,undo}.json` |
| 0.10.36 r2 | 1 | 239.381 | 179.356 | `mc-rt-9698c9f-r2-L23_100k_RT_{gen,undo}.json` |
| 0.10.36 r3 | 1 | 240.630 | 188.038 | `mc-rt-0b898de-r3-L23_100k_RT_{gen,undo}.json` |
| 0.10.36 **median** | 3 | **239.381** | **179.356** | — |

Idle Tick（本轮）：Gen idle_tick_ratio ≈ 0.70–0.71；Undo ≈ 0.69–0.71。有效 Tick 内施工已较高；Undo 仍受等待 Tick 拖累（相对 0.10.22）。

解读：

- **正向生成**：相对 0.10.34（170.4）明显恢复，中位已 **≥ 0.10.22 的 234.1**。
- **Undo**：相对 0.10.34（116.3）明显恢复，但中位 **179.4 < 193.2**，不能宣布 Undo 完全回到 0.10.22。
- **0.10.22 本机等价复测**：本轮 **NOT RUN**（未切历史树；沿用历史对照值）。下轮若需严格同机复测，检出 `0.10.22` 用兼容驱动并注明 RT_ONLY 差异。

## 6. 版本钉

七处 pin → **0.10.36**（`__init__.py` / `pyproject.toml` / `main.rb` / `su2mc.rb` / `gradle.properties` / `package.py` / `check_package.py`）。

## 7. 剩余瓶颈

1. **Undo Real Tick** 中位 179.4 仍低于 0.10.22 的 193.2；Idle ≈70%，下一步用现有 Phase 字段归因 WAL/Persistence/Chunk/Undo PREPARE·COMMIT 等待。
2. SketchUp Live（E28）仍未跑。
3. 有变更 Scene 的 bak promote / encode 仍可能占可观时间 — 结合 `scene_storage_*` 继续拆。
4. Chunk-first vs Unit-first 切换未测。
5. 0.10.22 同机复测未做（仅历史对照）。

## 架构冻结（再次确认）

不改 G64 / Prefetch 2 / Max Tickets 3 / 2 ms soft budget；不改 `setBlockState` flags；不引入 ChunkSection bypass；不拆 SyncBridge；不弱化非破坏性同步、WAL、Undo Stamp、玩家保护。
