# Phase 2.3e — E30-C Validation Hardening (0.10.41)

审查基线：`f134050`（0.10.40）。架构冻结不变。E28 继续 **NOT RUN**。不进入 E30-D。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-C-R01 ACK 严格验证 | **通过** — 删除 `except Exception: pass`；协议矩阵 + SimWorld |
| E30-C-R02 真 Inflight | **通过** — 多 batch；seed 立即/延迟/乱序 ACK |
| E30-C-R03 独立全量参考 | **通过** — `full_scene_oracle_maps` 无 state_path；每 25 ops |
| E30-C-R04 操作真实性 | **通过** — rotate / 新 mesh / 真 material / 末引用删除 / 计数拆分 |
| E30-C-R05 重启一致性 | **通过** — 完整 Owned 正常重启；Owned 丢失独立测 |
| E30-C-R06 资源监测 | **通过** — bytes 字段拆分；独立 JSON artifact；P50/P95/Max |
| E30-B-R03 SketchUp 收尾 | **通过** — `RECOVERY_REQUIRED`；`core_connected` 统一断开；fault 下 health |
| Worker 小收尾 | **通过** — 异 request 不覆盖；幂等 scene 记 commit marker |
| C-1 mid × 100 | **通过** — 见 `.su2mc/e30c-mode-a-mid-*.json` |
| C-2 137K × 100 | **通过** — Mode A ~215s；Mode B OK |
| C-3 137K × 500 | **通过** — Mode A wall≈1540s；final_desired≈137437；Mode B OK |
| E28 | **NOT RUN** |

## 1. 测试可信度

[`test_e30c_long_sync.py`](../core-server/tests/test_e30c_long_sync.py)：

- SimWorld 按 batch 操作应用方块；收敛后 Desired 材料比对。
- ACK：迟到 Retired、幂等、ACK changed、Unknown、WAL 失败不得成功。
- Mode B：每次有效 Scene 后 `batch()`；seed 控制 ACK 策略。
- Oracle：[`full_scene_oracle_maps`](../core-server/tests/scene_fixtures.py) 无持久化，不共享 WAL。
- 计数：`planned` / `executed` / `effective` / `skipped`。
- Artifact：`.su2mc/e30c-{mode}-{tag}-{sha}.json` + `-latest.json`。

门控：`SU2MC_E30C=mid|100|500`；`SU2MC_E30C_MEM=1` 单独开 tracemalloc。

## 2. SketchUp

- HTTP `409` + `RECOVERY_REQUIRED` → `enter_storage_fault!`
- `set_core_disconnected!` 同步 `@core_connected`
- fault 期间允许 `poll_health`；仍禁上传
- 无 binding 时若仍有 recovery/WAL block，**不**误清 `@storage_fault`
- Ruby：[`tools/ruby_scene_upload_recovery_test.rb`](../tools/ruby_scene_upload_recovery_test.rb)

## 3. Worker

- Post-checkpoint complete 仅同 identity；异 request 槽位 → `stale`，不覆盖
- Idempotent `scene()` 重放调用 `_mark_worker_scene_committed`

## 4. 长跑证据

| 阶段 | 结果 |
| --- | --- |
| mid × 100 | Mode A desired≈10590；Mode B OK |
| 137K × 100 | Mode A wall≈215s；final_desired≈137322；Mode B OK |
| 137K × 500 | Mode A wall≈1540s；final_desired≈137437；Mode B OK；artifact `.su2mc/e30c-mode-*-500-*.json` |

## 5. 本机核验

- Core unittest（默认门控）：**338 OK (skip 7)**。
- Ruby recovery harness：ok。
- 长跑 mid/100/500：均 OK（证据在 `.su2mc/`）。

## 6. 版本钉

七处 + McPerf / E29 ship → **0.10.41**。

## 架构冻结

G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 setBlockState；无 ChunkSection bypass；不弱化 WAL/Undo/玩家保护。不做 500K/1M。
