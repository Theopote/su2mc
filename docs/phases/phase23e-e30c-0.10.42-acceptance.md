# Phase 2.3e — E30-C Final Ownership Reconciliation (0.10.42)

审查基线：`9439681`（0.10.41）。**E30-C 正式结束**。E28 继续 **NOT RUN**。下一阶段 E30-D。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-C-R07 迟到 SET orphan 所有权 | **通过** — 缺失时写入 `acknowledged`；不覆盖较新；不复活 Revoked |
| E30-C-R08 SimWorld 执行契约 | **通过** — execute→ACK；ok/skipped/conflict；Owned 对账 |
| E30-C-R09 Oracle + expected_revoked | **通过** — 不再因 Revoked 提前 return |
| E30-C-R10 资源摘要 | **通过** — 基于已有 mid/100/500 JSON；RSS/Heap **unavailable**（未开 MEM） |
| SketchUp Pending 恢复校验 | **通过** — `pending_safe_after_recovery?` |
| E30-D 前置 | **部分** — ACK 未发+Core 重启；其余 deferred |
| E28 | **NOT RUN** |

## 1. 迟到 ACK / Orphan

[`_apply_ack_transaction`](../core-server/src/su2mc_core/engine.py) stale SET：

- in Desired → `forced`
- in Revoked → ignore
- else if `acknowledged` missing → record orphan block
- else keep newer ACK

测：[`test_e30_ownership_stale_ack.py`](../core-server/tests/test_e30_ownership_stale_ack.py)。

## 2. 资源证据（未重跑 500）

源：`.su2mc/e30c-mode-*-latest.json` → `.su2mc/e30c-resource-summary-0.10.42.json`（`tools/e30c_resource_summary.py`）。

| 指标 | 500-A |
| --- | --- |
| scene_ms P50 / P95 / Max | 466 / 587 / 9429（含 init） |
| unit_cache start→end | 9359 → 9359（同规模稳定） |
| wal_bytes | start 2.95MB → end 4.56MB；采样中见回落至 0（checkpoint） |
| RSS / Heap | **unavailable**（未设 `SU2MC_E30C_MEM=1`） |
| head vs tail P95（稀疏采样） | head 受 init 拉高；tail ≈584（不可作严格衰减结论） |

Artifact 文件名现含 `run{UTC}-{profile}`；`-latest` 仍为指针。

## 3. SketchUp

故障解除且仍有 Pending：校验 session / `base_revision` / `request_id`；不安全则清 Pending、重置增量哈希、`replace=true`。

## 4. E30-D 移交

| 场景 | 本轮 |
| --- | --- |
| ACK 未发 + Core 重启 | 轻测已建 |
| 故障解除后 Pending | 已建 |
| 计算中重启 / 施工断连 / Undo notice / 文档·世界切换 | **deferred to E30-D** |

## 5. 本机核验

- Core unittest（默认门控）：**345 OK (skip 7)**；mid 长跑冒烟 OK。
- Ruby recovery harness：ok（含 Pending 恢复决策）。

## 6. 版本钉

七处 + McPerf / E29 ship → **0.10.42**。

## 架构冻结

G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 setBlockState；无 ChunkSection bypass；不弱化 WAL/Undo/玩家保护。
