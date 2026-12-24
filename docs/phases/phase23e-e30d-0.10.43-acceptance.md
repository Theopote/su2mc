# Phase 2.3e — E30-D1/D2 Ownership & Restart Lifecycle (0.10.43)

审查基线：`8d86091`（0.10.42）。**E30-C 开发专项结束**；本轮交付 **E30-D1 + E30-D2**。E28 继续 **NOT RUN**。下一站 **E30-D3**。不扩大 500 长跑框架；不拆 SyncBridge；架构冻结不变。

## 结论摘要

| 项 | 状态 |
| --- | --- |
| E30-D1-01 `acknowledged_seq` + 红迟到 ACK | **通过** — batch `sequence` 稀疏序；较新 orphan 胜；旧白不回写 |
| E30-D1-02 所有权冲突矩阵 | **通过** — SET/RELEASE/多材质/Undo/clear_revoked/玩家/裁剪/WAL |
| E30-D1-03 SimWorld / Oracle | **通过** — full vs protected 收敛；过滤后 Scene Target/Units |
| E30-D2-01/02 Core 重启 + ACK 四路径 | **通过** — Inflight / Retired / Owned rebind / 幂等；含子进程杀 |
| E30-D2-03 Pending + staging | **通过** — staging 丢→from-zero；sticky「存储已恢复」 |
| E28 | **NOT RUN** |
| 下一站 | **E30-D3** |

## 1. 材料序（D1-01）

[`engine.py`](../core-server/src/su2mc_core/engine.py)：

- 稀疏 `acknowledged_seq: pos → int`（仅已 ACK 坐标）
- 成功 SET ACK（含 stale orphan）：`seq > ack_seq` 才写材料并抬升；否则保留
- Desired → `forced`；Revoked → 忽略
- 新鲜 SET 刷新材料 + seq；RELEASE / undo 同步 pop seq
- Bind 带 MC Owned：覆盖 `acknowledged`，seq 抬到 `max(existing, sequence)`
- Snapshot / restore 持久化 `acknowledged_seq`（缺省 `{}`）

确定性复现：白 ACK → 红 defer → 删除 → 红迟到 orphan 为红；旧白迟到不得回写。

## 2. 冲突矩阵（D1-02）

[`test_e30_ownership_stale_ack.py`](../core-server/tests/test_e30_ownership_stale_ack.py) `OwnershipConflictMatrixTests`：迟到 SET、旧 RELEASE、多次材质、Undo 后迟到 ACK、`clear_revoked` 再生、玩家 skipped、高度裁剪 orphan、WAL restore 后 seq 仍有效。

原则：非破坏性；不自动删楼；不复活 Revoked；不覆盖玩家块。

## 3. SimWorld / Oracle（D1-03）

[`test_e30c_long_sync.py`](../core-server/tests/test_e30c_long_sync.py)：

- `assert_full_convergence` / `assert_protected_convergence`；`player_expected` 保护材料断言
- `assert_oracle`：有 `expected_revoked` 时仍比较过滤后的 `scene_target` / `scene_target_units`

## 4. Core 重启（D2-01/02）

[`test_e30d_restart.py`](../core-server/tests/test_e30d_restart.py)：

| 路径 | 验收 |
| --- | --- |
| 恢复后 ACK 原 Inflight | 接受；Owned/Ack 收敛 |
| 恢复后 ACK Retired | 按 seq 写 orphan |
| 完整 Owned rebind | 收敛；seq 抬升 |
| ACK 已持久化后幂等重放 | 无双重 revision |

另含 Scene checkpoint、batch 已下发、computing demote、bak promote 中断、undo/revoked 身份、**真实子进程**写 WAL 后新进程 ACK。

## 5. SketchUp Pending / staging（D2-03）

[`scene_upload_recovery.rb`](../su-plugin/su2mc/scene_upload_recovery.rb) + [`main.rb`](../su-plugin/su2mc/main.rb)：

- `pending_safe_after_recovery?`：身份通过后看 staging；丢失/过期 → `:restart_from_zero`（不盲续 `@upload_index`）
- 组合：resume / from-zero / clear+re-export / clear / idempotent / corrupt
- sticky status（约 8s）避免普通「已连接」立刻刷掉「存储已恢复，请重新导出」

## 6. 本机核验

- Core unittest：`363 OK (skip 7)`
- `SU2MC_E30C=mid` 长跑冒烟：Mode A/B OK（≈18.6s）
- Ruby：`tools/ruby_scene_upload_recovery_test.rb` ok
- Package：`tools/package.py` + `tools/check_package.py` 绿（RBZ 0.10.43）
- **未强制重跑 500**

## 7. 版本钉

七处 + McPerf / E29 ship → **0.10.43**。

## 架构冻结

G64 / Prefetch 2 / Max Tickets 3 / 2 ms；不拆 SyncBridge；不改 setBlockState；无 ChunkSection bypass；不弱化 WAL/Undo/玩家保护。
