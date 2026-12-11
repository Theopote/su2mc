# Phase 2.3e — E29 Final Safety & Performance Closeout (0.10.37)

审查基线：`bbdc5bb2ac9bdcbd14a2decefb50db1c836cd557`（0.10.36 树 + 本轮未提交 closeout 改动；`git_dirty=true`）。
本轮关闭 E29 专项：三 P1 安全修复 + 同 SHA Real Tick + HTTP/INCR + 队列收尾 + E28 NOT RUN。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| R11-01 Computing WAL 异常安全 | **通过** — append 失败不启幽灵；checkpoint 失败保留 durable job；thread start 失败 → failed + staging |
| R11-02 Complete WAL 可靠回执 | **通过** — append 失败不报 complete、不 wipe staging；重启无假 complete |
| R11-03 Scene Target ∩ Undo | **通过** — Desired=Clip(SceneTarget∖Revoked)；undo 同步移除 scene_target；sanitize 非法块 |
| E29-P01 同 SHA Real Tick ≥3 | **通过** — SHA `bbdc5bb` dirty；Gen 中位 **234.3**；Undo 中位 **167.3** |
| E29-P02 HTTP + 137K INCR | **通过** — 产物入库；noop Snapshot 0；scene_target 双份约 **10.3 MB** JSON |
| E29-P03 归并位置微基准 | **通过** — front/mid/tail/uniform + 生产 `_merge_into_dispatch` |
| E28 SketchUp Live | **NOT RUN**（清单已推进，全部未执行） |
| 架构冻结 | **保持** G64 / Prefetch 2 / Max Tickets 3 / 2 ms |
| **E29 专项** | **结束** — 后续主线转 E28 / E30 |

## 1. R11-01：Computing WAL 异常安全

- `persist_scene_job`：先 `_append_durable_transaction`，成功后再写 `self.scene_job`；checkpoint 失败只记日志，不回滚已追加 LSN。
- Commit：Computing WAL 成功后才 `started` / 启线程；append 失败 → Conflict，无 Computing、无 Worker。
- Worker `Thread.start` 失败 → `failed` + 保留 staging，允许同身份重试。
- 测：`test_computing_wal_append_failure_leaves_no_ghost`、`test_computing_checkpoint_failure_keeps_durable_job`、`test_thread_start_failure_marks_failed_keeps_staging`。

## 2. R11-02：Complete WAL 可靠回执

- Complete/Failed 回执必须 WAL 成功才对外终态；失败路径：非 complete、staging 保留、重启非假 complete。
- 加强 `test_persist_failure_on_complete_surfaces`（断言 failed + receipt 文案 + staging + restore）。
- 轻量 `scene_job` WAL 保留（不全量 Job Snapshot）。

## 3. R11-03：Scene Target ∩ Undo

契约：`Desired = Clip(SceneTarget \ Revoked)`。

- `_apply_height_to_scene_target` 过滤 `revoked` 与非法 BLOCKS；同步 desired_units。
- `undo` 从 `scene_target` / `scene_target_units` 同步移除撤销坐标。
- Snapshot sanitize 覆盖 `scene_target`。
- 测：undo→高度 shrink/expand；undo→重启→高度；非法 TNT 不经高度回填；`clear_revoked=true` 可再生；inflight 超高退役（既有 R10）。

## 4. E29-P01：同 SHA Real Tick

环境：Windows 11 · Temurin JDK **25.0.4.1** · `SU2MC_MC_PERF_RT_ONLY=1` · ship `0.10.37`。

### Exploratory（0.10.36 混 SHA — 不并入严格表）

| 版本 | Runs | Gen mut/s | Undo mut/s | 备注 |
| --- | ---: | ---: | ---: | --- |
| 0.10.36 r1 | 1 | 232.039 | 169.251 | SHA `9698c9f` |
| 0.10.36 r2 | 1 | 239.381 | 179.356 | SHA `9698c9f` |
| 0.10.36 r3 | 1 | 240.630 | 188.038 | SHA `0b898de` |
| exploratory median | 3 | **239.381** | **179.356** | 混 SHA |

### Strict 同 SHA（0.10.37 · `bbdc5bb` · dirty=true）

| Run | Gen mut/s | Undo mut/s | Gen idle | Undo idle | 原始 |
| --- | ---: | ---: | ---: | ---: | --- |
| r1 | 234.336 | 164.936 | 0.714 | 0.707 | `mc-rt-bbdc5bb-r1-L23_100k_RT_{gen,undo}.json` |
| r2 | 240.351 | 174.844 | 0.702 | 0.711 | `mc-rt-bbdc5bb-r2-L23_100k_RT_{gen,undo}.json` |
| r3 | 232.955 | 167.329 | 0.718 | 0.704 | `mc-rt-bbdc5bb-r3-L23_100k_RT_{gen,undo}.json` |
| **median** | **234.336** | **167.329** | — | — | — |

历史对照：0.10.22 Gen **234.1** / Undo **193.2**；0.10.34 Gen **170.4** / Undo **116.3**。

解读：

- **Gen**：中位 **234.3 ≈ 0.10.22**，仍明显高于 0.10.34。
- **Undo**：中位 **167.3** 仍 **< 193.2**；Idle ≈0.70–0.71。Undo `persist_callback_ms` 均值约 **74–77 ms**（Gen 约 **44 ms**）— 等待构成仍以 Persistence 回调为主，非 Chunk（`chunk_wait_ticks`≈1）。**不**提高 2 ms / **不**改 G64。
- **0.10.22 同机复测**：本轮 **NOT RUN**（未切历史树；沿用历史对照）。

## 5. E29-P02：HTTP + 137K 增量

产物：`.su2mc/e29-http-transfer-latest.json`、`.su2mc/e29-incremental-latest.json`（ship 0.10.37 · sha `bbdc5bb`）。

### HTTP（Commit→Complete）

| label | commit→complete s | Δ snapshot_calls | Δ wal_bytes | notes |
| --- | ---: | ---: | ---: | --- |
| scene_first | 0.400 | 2 | 339 | 2000 targets |
| scene_noop | 0.100 | **0** | 345 | 无全量 Snapshot |
| scene_local_material | 0.156 | 2 | 343 | |
| scene_move_instance | 0.151 | 2 | 345 | |
| scene_add_component | 0.152 | 2 | 344 | |
| owned_bind / undo_notice | — | — | — | 20k 唯一坐标 |

Windows 上 `ru_maxrss` 不可用（null）。

### 137K INCR（targets≈137396）

| op | wall_ms | recomputed | changed_cells | scene_storage_skipped | scene_target_pair_json_bytes | promote_ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| first_generate | 10766 | 9359 | 0 | 0 | 10 304 574 | 341 |
| noop_repeat | 659 | 0 | 0 | **1** | 10 304 574 | 0 |
| move_one_instance | 1850 | 1 | 12 | 0 | 10 305 474 | 420 |
| local_material_windows_color_mode | 1769 | 0 | 9800 | 0 | 10 236 874 | 449 |
| edit_add_10000 | 3743 | 10000 | 9000 | 0 | 11 122 838 | 435 |

`scene_target` + `scene_target_units` 编码约 **9.7–11.1 MB**；双份 target 对 Snapshot 体积影响显著，暂不重构“仅存裁剪差分”。

## 6. E29-P03：队列微基准

产物：`.su2mc/e29-merge-bench-latest.json`。

- 100K 队列 front 插入：ordered merge ≪ full sort（~2 ms vs ~22 ms）。
- **tail / uniform**：Timsort 可更快（merge 不一定赢）— 倍数不解读为 MC 施工加速。
- 生产 `_merge_into_dispatch`（20K 队列 +100）：front/mid/tail/uniform 中位约 **4.5–7.9 ms**。

## 7. E28 SketchUp

[`docs/phase23e-e28-sketchup-checklist.md`](phase23e-e28-sketchup-checklist.md) ship **0.10.37**；含连续局部编辑、自动同步、取消重来、Undo 后不补回、Core 重启、MC 重进世界 — 全部 **NOT RUN**。

## 8. 版本钉

七处 pin → **0.10.37**（`__init__.py` / `pyproject.toml` / `main.rb` / `su2mc.rb` / `gradle.properties` / `package.py` / `check_package.py`）。

## 9. 剩余瓶颈（移交 E28/E30）

1. Undo Real Tick 中位 167.3 < 0.10.22 的 193.2；Persistence 回调偏重。
2. E28 SketchUp Live 未跑。
3. `scene_target` 双份 Snapshot 体积（~10 MB / 137K）。
4. 0.10.22 同机严格复测未做。

## 架构冻结（再次确认）

不改 G64 / Prefetch 2 / Max Tickets 3 / 2 ms soft budget；不改 `setBlockState` flags；无 ChunkSection bypass；不拆 SyncBridge；不弱化非破坏性同步、WAL、Undo Stamp、玩家保护。

---

**E29 专项正式结束。** 后续主线：E28 SketchUp Live / E30。
