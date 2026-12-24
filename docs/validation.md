## 最新状态（2026-12-14 · Phase 2.3e E30-D4.1 SketchUp Document Isolation · 0.10.50）

- E30-D4.1：D3-R23/R24/T04 Minecraft 收尾 + D4-R01～R06 SketchUp 单文档归属、Observer/上传/反向导入隔离、材质非破坏安装。
- Ruby：`tools/ruby_document_lifecycle_test.rb`；GameTest：ArchiveLifecycle R23/R24/T04 加固。
- **Minecraft 架构冻结保留**；下一站 **E30-D4.2**；真机 SketchUp / E28 **NOT RUN**。
- 报告：docs/phases/phase23e-e30d4-1-0.10.50-acceptance.md。

## 最新状态（2026-12-14 · Phase 2.3e E30-D3.4 Minecraft Lifecycle Closeout · 0.10.49）

- E30-D3.4：D3-R17～R22 — ACK 隔离不重复 COMMIT；stop 清 reconnect；Checkpoint 延续身份隔离；Hop 仅 Server 消费；Core Fault 统一阻断自动 Bind；存档初始化门禁。
- GameTest：E30D3ArchiveLifecycleChecks（同一 Bridge A→B→A）+ Reconnect/Persistence/Lifecycle 回归。
- **E30-D3.3 保留**；下一站 **E30-D4 SketchUp**；E28 / 真机维度传送 / 真机跨存档 **NOT RUN**。
- 报告：docs/phases/phase23e-e30d3-4-0.10.49-acceptance.md。

## 最新状态（2026-12-14 · Phase 2.3e E30-D3.3 Core Disconnect / Reconnect / Pairing Redirect · 0.10.48）

- E30-D3.3：D3-R10～R16 — 有效 Callback 不可丢弃；完整 Persistence Drain；Pairing 两阶段切换；重连门禁等业务回调；WAIT 不阻断 Drain；显式连接意图；Core 故障 ≠ 本地事务清空。
- GameTest：E30D3ReconnectChecks + 收紧后的 E30D3PersistenceChecks；E30-D3.1/D3.2 回归保留。
- **E30-D3.2 保留**；下一站 **E30-D3.4**；E28 / 真机维度传送 **NOT RUN**。
- Core skipped=7：可选长测/HTTP/场景压力门禁未开（非回归）。
- 报告：docs/phases/phase23e-e30d3-3-0.10.48-acceptance.md。

## 最新状态（2026-12-14 · Phase 2.3e E30-D3.2 Persistence & Lifecycle Hardening · 0.10.47）

- E30-D3.2：D3-R04～R09 — Batch/Undo 持久化收尾与施工门禁分离；HTTP ticket 与 persistence generation 隔离；Callback 队列；APPEND→FORCE Worker 捕获；Compact 超时预算。
- GameTest：E30D3LifecycleChecks（中途 Batch hold）+ E30D3PersistenceChecks（RESULT Soft Hold / HTTP / hop / R05 / R06）。
- **E30-D3.1 保留**；下一站 **E30-D3.3**；E28 / 真机维度传送 **NOT RUN**。
- 报告：docs/phases/phase23e-e30d3-2-0.10.47-acceptance.md。

## 最新状态（2026-12-12 · Phase 2.3e E30-D3.1 Minecraft Lifecycle Admission · 0.10.46）

- E30-D3.1：施工门禁与持久化收尾分离（LifecycleHoldReason / allowsWorldMutation / allowsPersistenceDrain）。
- D3-R01/R02：离开绑定维度、玩家不存在、非创造 → soft hold；不得 resume 不存在玩家；不切换绑定 level。
- D3-R03：Creative/维度 soft park 不再 invalidateActivePersistence / generation++；drain 仍可运行。
- GameTest：E30D3LifecycleChecks（模拟门禁，非真机维度传送）。
- **E30-D1/D2 已结束**；下一站 **E30-D3.2**（R04～R06）；E28 **NOT RUN**。
- 报告：docs/phases/phase23e-e30d3-1-0.10.46-acceptance.md。

## 最新状态（2026-12-12 · Phase 2.3e E30-D Ownership Contract Final Hardening · 0.10.45）

- E30-D-R07：Owned rebind 清除 inflight 后再 requeue；禁止旧 Generation 批次再下发。
- E30-D-R08：tombstone 仅回收无合法 Batch 引用的地板；Undo 后立即 prune。
- E30-D-R09：Fresh SET 走 `_ack_write` + Revoked；Inflight Undo→ACK 不得复活所有权。
- E30-D-R10：`:resume_pending` sticky CTA；保持 Auto Sync 关闭，手动「立即同步」续传。
- E30-D-R11：Complete 校验 job session；staging 缺 sid/rid/next_index fail-closed；recovery finalize 清 sync UI。
- **E30-D1/D2 收尾完成**；下一站 **E30-D3 行为矩阵**；E28 **NOT RUN**。
- 报告：`docs/phases/phase23e-e30d-hardening-0.10.45-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-D1/D2 Final Closeout · 0.10.44）

- E30-D-R01/R02/R03：RELEASE 序 + 所有权 tombstone 地板 + Owned rebind 代际；旧 ACK 不得逆转 Owned。
- E30-D-R04：`/v1/status` 返回 `scene_upload`；缺字段 fail-closed。
- E30-D-R05/R06：同身份 complete 先于 base_revision；`finalize_upload_terminal!`。
- **E30-D1/D2 正式关闭**；下一站 **E30-D3**；E28 **NOT RUN**。
- 报告：`docs/phases/phase23e-e30d-closeout-0.10.44-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-D1/D2 Ownership & Restart Lifecycle · 0.10.43）

- E30-D1-01：`acknowledged_seq`（batch sequence）定材料序；红迟到 orphan 胜；旧白不回写。
- E30-D1-02/03：所有权冲突矩阵；SimWorld full/protected 收敛；过滤后 Scene Target/Units oracle。
- E30-D2-01/02：重启窗口 + Inflight/Retired/Owned/幂等四路径（含子进程杀）。
- E30-D2-03：Pending+staging → resume / from-zero / re-export；sticky「存储已恢复」。
- **E30-C 结束**；本轮 **E30-D1/D2**；下一站 **E30-D3**；E28 **NOT RUN**。
- 报告：`docs/phases/phase23e-e30d-0.10.43-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-C Final Ownership Reconciliation · 0.10.42）

- E30-C-R07：迟到 SET orphan 写入 `acknowledged`（不覆盖较新、不复活 Revoked）。
- E30-C-R08/R09：SimWorld execute→ACK；Owned 对账；`expected_revoked` 完整 oracle。
- E30-C-R10：已有 mid/100/500 JSON 资源摘要（RSS/Heap unavailable）；Run ID artifact 名。
- SketchUp：故障恢复后 Pending 安全校验，否则重新导出。
- **E30-C 正式结束**；E30-D 跨端生命周期下一阶段；E28 **NOT RUN**。
- 报告：`docs/phases/phase23e-e30c-0.10.42-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-C Validation Hardening · 0.10.41）

- E30-C-R01/R02：删除吞 ACK；SimWorld；多 batch 立即/延迟/乱序 ACK 协议矩阵。
- E30-C-R03/R04：隔离 oracle（无共享 WAL）；rotate/新 mesh/真 material；planned/executed/effective/skipped。
- E30-C-R05/R06：完整 Owned 正常重启；RSS/Heap bytes 拆分；独立 JSON artifact + P50/P95/Max。
- E30-B-R03：`RECOVERY_REQUIRED` 存储门禁；`core_connected` 断开统一；fault 下允许 health。
- Worker：异 request 不覆盖 post-commit complete；幂等 scene 记 commit marker。
- 长跑：mid×100、137K×100、137K×500 均有证据（500 Mode A ≈1540s）。
- E28：**NOT RUN**。报告：`docs/phases/phase23e-e30c-0.10.41-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-C Long-running Incremental Sync · 0.10.40）

- E30-B-R01：SketchUp `@core_connected` / `@scene_ready` / `@storage_fault` 拆分；Session 生命周期先于 fault UI；同步门禁共享。
- E30-A-R04：checkpoint 后终态仍 `complete`；Worker token 收紧；提交前 rebind 仍 demote。
- E30-B-R02：真部分裁剪 + Undo/重启/高度扩大；load `Desired∩Delta=∅` sanitize；旧 Core 不识 delta 降级说明。
- E30-C01–C04：默认 CI 小 fixture Mode A/B + 重启烟测；`SU2MC_E30C=1|100|500` 门控 137K 长跑与采样 JSON。
- E28：清单 **NOT RUN**。报告：`docs/phases/phase23e-e30c-0.10.40-acceptance.md`。

## 最新状态（2026-12-12 · Phase 2.3e E30-B Persistence Resource Optimization · 0.10.39）

- E30-A-R01/R02：Scene 数据提交与终态回执共用 `bind_generation` + 运行时 `worker_token`；Computing WAL 后再注册 cancel。
- E30-A-R03：Ruby `recovery_error` / `wal_append_blocked` 优先提示；暂停不安全自动同步。
- E30-B01：Snapshot 改存 `clipped_delta*`（无裁剪≈空）；运行时仍保留完整 `scene_target`。
- E30-B02/B03：裁剪/高度/Undo/bak/旧格式恢复测；相对 0.10.37 双份 target（~10.3 MB）无裁剪时可接近消除。
- E28：清单 **NOT RUN**。报告：`docs/phases/phase23e-e30b-0.10.39-acceptance.md`。

## 最新状态（2026-12-11 · Phase 2.3e E30-A Persistence Failure Recovery · 0.10.38）

- E30-A01：Worker 退出后终态 WAL 双重失败 → receipt recovery（非 Computing、非假 Complete）。
- E30-A02：旧 Worker 终态发布校验 `bind_generation` + identity；superseded → memory failed。
- E30-A03：故障注入测（持续 WAL 失败 / scene_direct / 竞态 / rebind 恢复）。
- E29 遗留：HTTP Commit-to-Complete 计时起点修正；局部修改固定 Color Settings。
- E28：清单 **NOT RUN**。E29 正式结束。报告：`docs/phases/phase23e-e30a-0.10.38-acceptance.md`。

## 最新状态（2026-12-11 · Phase 2.3e E29 Final Closeout · 0.10.37）

- R11-01/02/03：Computing WAL 先写后发布；Complete WAL 失败不报假 complete；Desired=Clip(SceneTarget∖Revoked)。
- E29-P01：同 SHA `bbdc5bb`（dirty）RT_ONLY ≥3 次；Gen 中位 **234.3** / Undo 中位 **167.3**；exploratory 混 SHA 与严格表分列。
- E29-P02：HTTP Commit→Complete + 137K INCR + `scene_target` Snapshot 体积（~10.3 MB 双份）。
- E29-P03：前/中/尾/均匀归并微基准 + 生产 `_merge_into_dispatch`。
- E28：清单推进；全部 **NOT RUN**。
- E29 专项结束；后续主线 E28 / E30。报告：`docs/phases/phase23e-e29-final-0.10.37-acceptance.md`。

## 最新状态（2026-12-11 · Phase 2.3e E29 E2E Optimize · 0.10.36）

- E29-P02-B：Scene Job 走 WAL `scene_job`；HTTP 无变化路径显式全量 Snapshot **0**，有变更 **1**（`test_e29_scene_job_persist`）。
- E29-P00-B：Color Mode 局部材质；Scene perf 冻结与 ACK 独立统计；fsync 缺失为 null；bak promote 细分计时。
- E29-P03：100K 归并微基准有实测（有序归并墙钟低于全量 sort）；Unit Cache 粗估；Chunk/Unit 切换未测。
- R10-01：Cancel 等待绑定 Session+Request+ConnectionGeneration。
- R10-02：高度 shrink→expand 经 `scene_target` 恢复；超高 inflight 退役。
- E29-P01：本机 RT_ONLY **3 次**完成；Gen 中位 **239.4** mut/s（≥0.10.22 234.1）；Undo 中位 **179.4**（>0.10.34 116.3，仍 <193.2）。原始 `mc-rt-*-r{1,2,3}-*.json`。
- E28 / SketchUp Live：仍 **NOT RUN**。
- 架构冻结不变。报告：`docs/phases/phase23e-e29-e2e-0.10.36-acceptance.md`。

## 最新状态（2026-12-11 · Phase 2.3e E29 Optimization Wave · 0.10.35）

- R9：取消后重置 SketchUp 增量哈希/`replace`；取消中/已退出区分；Compute stall 用累计运行时间（非 HTTP 心跳）；restart `pause_auto` 不再自动 timer；同 session 高度变化会重裁剪 desired。
- E29-P00：增量测量按坐标计 changed_cells；场景前排空队列；材质固定模式 vs 全局 color 切换拆分。
- E29-P02：无变化 Scene 跳过全量 snapshot（有 blocked/conflicts 时仍 checkpoint）；`scene_storage_*` 子计时。
- E29-P03：实例 Unit Cache；dispatch 增量归并（稳定 unit rank）。
- E29-P01：`SU2MC_MC_PERF_RT_ONLY=1`；Real Tick `idle_ticks`；对照协议写入 `docs/phases/phase23e-e29-performance-baseline.md`（恢复目标仍为 234.1 / 193.2 — **需重测**）。
- E28 / SketchUp Live：仍 **NOT RUN**。
- 架构冻结不变。报告：`docs/phases/phase23e-e29-performance-baseline.md`。

## 最新状态（2026-12-10 · Phase 2.3e E29 Performance Measurement · 0.10.34）

- E27-R09：Cancel 失败保留真实 HTTP Status/Code/Message；禁止固定 409 与宽泛 `cancel`/`404` 文本判断；Commit/新 Scene 重置恢复预算；Auto 关闭时仍 timer 恢复当前上传。
- E27-R10：mid-compute Commit 校验 `SceneUploads.identity`；配对属性恢复不再写入 env；E27-10 标注为 Checkpoint 级测试。
- E29-A 实测：Fast Drain 10k/100k/cold/undo + Real Tick L23 gen **170.4** mut/s（587 s）/ undo **116.3** mut/s（860 s）；对照 0.10.22 **234.1** / **193.2**。
- E29-B：Core 137k campus 增量矩阵（noop recomputed=0；edit_add_10..10000）；E29-C：真实 HTTP Scene/Bind/Undo 计时。
- E28 / SketchUp Live：仍 **NOT RUN**。
- 本机核验：Core unittest（含新 E29 门控用例）版本钉一致；`runPanelGameTest` PERF+LARGE+XLARGE 完成 L23 后 E27-10 在污染世界失败（测量 JSON 已写入）；默认 CI 仍为 lean E27 闸。
- 报告：`docs/phases/phase23e-e29-performance-baseline.md`。架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e E27 Final & E29 · 0.10.33）

- E27-R06：SketchUp CORRUPT cancel+remint / WRITE_FAILED 同身份重试；预算 3；立即同步重置计数。
- E27-R07：COMPLETE commit 校验 `parts`；计算中同身份返回 status（非 expired）。
- E27-R08：E27-05/06/08/09/10 断言收紧；`SU2MC_PAIRING_HOME` 配对隔离。
- E29：性能基线文档（本船测量行 **NOT RUN**；对照历史 Real Tick **234.1** mutations/s）。
- E28：长空闲续同步 / 上传失败恢复 / 快速编辑 / 大型本地更新 — 全部 **NOT RUN**。
- 本机核验：Core **256 OK (skip 3)**；Ruby recovery **ok**；`runPanelGameTest` **BUILD SUCCESSFUL**（含 `phase23e E27 real Core HTTP` / `production tick closeout`）；package **0.10.33** JAR/RBZ/core zip。
- 报告：`docs/phases/phase23e-e27-final-e29-acceptance.md`；`docs/phases/phase23e-e29-performance-baseline.md`。
- 架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e E27 Closeout · 0.10.32）

- E27-R01/R02：Scene TTL 不再把 `started` 当计算中；wipe 先于内存；COMPLETE commit 回执。
- E27-R03：SketchUp `body['code']`（`SCENE_WRITE_FAILED` / `CORRUPT` / `BUSY`）。
- E27-R04/R05：E27 跨 Real Tick + 生产 `tickBody`（禁止 acceptBatch 驱动）；断言收紧。
- E28 清单扩充，全部 **NOT RUN**。报告：`docs/phases/phase23e-e27-closeout-acceptance.md`。
- 标签：Component / Real HTTP / **Production Tick** / SketchUp NOT RUN / Stress opt-in。
- 本机核验：Core **254 OK (skip 3)**；`runPanelGameTest` **BUILD SUCCESSFUL**；结果 JSON 含 `phase23e E27 real Core HTTP` / `phase23e E27 production tick closeout`。
- 架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-D / E27 · 0.10.31）

- ED-R06：自动 remint 预算耗尽后 Connect **手动**恢复（重置 `payloadRecoveryCycles`，保留 upload / undoNotice）。
- SceneUploads 与 PayloadUploads 共用 `staging_file`；TTL 不在 scene `computing` 时擦 staging。
- E25/E26 断言收紧；E27：**真实 Core HTTP** ↔ SyncBridge 生产 poll/ack GameTest（组件 / 真 Core HTTP / GameTest 分层）。
- E28：SketchUp 人工清单全部 **NOT RUN**（`docs/phases/phase23e-e28-sketchup-checklist.md`）。
- 可选传输压力：`SU2MC_TRANSFER_STRESS=1`（默认 CI 不跑）。
- 本机核验：Core **250 OK (skip 3)**；`runPanelGameTest` **BUILD SUCCESSFUL**；结果 JSON 含 `phase23e E27 real Core HTTP`。
- 报告：`docs/phases/phase23e-e27-acceptance.md`。架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-D / E26 · 0.10.30）

- ED-R05：`CANCEL_FAILED` 经 Connect 手动恢复（保留 Undo Notice）、`payloadRecoveryCycles` 上限、取消观察者替代静态 Token 字段。
- E25 补强：Core 侧无变化 / 重叠 Revision；MC 禁止 E25-07 假补发；撤销与 `prepareWorld` 重进收紧。
- E26：Scene / Owned Bind / Undo Notice 分段传输 CI 矩阵（小夹具）；大规模压力不进默认 CI。
- 本机核验：Core **243 OK (skip 1)**；`runPanelGameTest` **BUILD SUCCESSFUL**；结果 JSON 含 `ED-R05 and E25 harden` / `E26 segmented transfer`。
- 报告：`docs/phases/phase23e-e26-acceptance.md`。SketchUp 真机未跑。下一步 E27–E28 真机端到端。
- 架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-D · 0.10.29）

- ED-R01–R04：StagingCorrupt 异步取消状态机（禁 Server `Future.get`）、配对切换旧连接 Cancel、`CoreHttpException` 结构化错误。
- E25：连续增量同步 GameTest（`Phase23eEdChecks`）；SketchUp 真机未跑。
- 本机核验：Core **227 OK (skip 1)**；`runPanelGameTest` **BUILD SUCCESSFUL**；结果 JSON 含 `phase23e E-D ED-R01-R04 and E25 continuous sync`。
- 报告：`docs/phases/phase23e-ed25-acceptance.md`。
- 架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-D Entry · 0.10.28）

- ED-00：Bind/Undo supersede 分判、SUPERSEDED 重连恢复、Cancel 连接快照 + StagingCorrupt 确认取消、容量超限 `PAYLOAD_TOO_LARGE` 贯通。
- 报告：`docs/phases/phase23e-ed-entry-acceptance.md`。E-C 底层专项结束；E25–E30 为后续综合验收 backlog。
- 架构冻结不变。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-C Final · 0.10.27）

- EC-R10–R15：MC `cancelActivePayload`、bind/undo 陈旧 staging 统一 supersede、机器可读 Conflict.code + StagingCorrupt 取消后重传、确定性 Worker hold + 真实 `stop()`、staging 文件优先清理、PREPARED drain 全量退出断言 / mid-write 故障注入。
- 报告：`docs/phases/phase23e-ec-final-acceptance.md`。P2-02 SyncBridge 拆分仍延后；架构冻结不变。
- 下一步 Wave E-D。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-C Closeout · 0.10.26）

- EC-R03–R09：Prepared recheck 真实 drain、Worker 统一 shutdown 预算、Gate 超时重入、分段上传回滚/取消/代际清理、指纹增量哈希。
- 报告：`docs/phases/phase23e-ec-closeout-acceptance.md`。P2-02 SyncBridge 拆分仍延后；架构冻结不变。
- 下一步 Wave E-D。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-C · 0.10.25）

- E16–E24 生命周期与故障恢复；EC-R01 `stop()` 不再重建 Worker/重占存档门；EB-R01–R03 正式 ACK / COMMIT 终态 / 同 revision 多 Batch 撤销。
- 报告：`docs/phases/phase23e-ec-lifecycle-acceptance.md`。P1-04 玩家改块永久解除 owned 仍为产品决策（未改）。
- E-D 真机性能仍延后。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-B · 0.10.24）

- E09–E15 玩家保护与撤销综合验收；EA-R01–R05 回补 revision/ACK/缩叠移动/迟到 ACK/清理。
- 报告：`docs/phases/phase23e-eb-player-undo-acceptance.md`。生产契约不改（`canModifyOwnedBlock`、undo stamp、`revoked`）。
- E-C 正式连接 / E-D 真机性能仍延后。

## 最新状态（2026-12-10 · Phase 2.3e Wave E-A · 0.10.23）

- **2.3d.3 性能架构冻结**（G64 / prefetch 2 / 2 ms / maxTickets 3）；不再主动扩张持久化或诊断架构。
- **正式进入 Phase 2.3e** — Minecraft 综合验收；本波 E01–E08 基础生成与非破坏性增量同步。
- 报告：`docs/phases/phase23e-ea-incremental-acceptance.md`。勿与 2.3c.3 WAL E01–E09 混淆。
- 真机三栋代表性建筑、E-B/E-C/E-D、冷 100k / 500k 延后。

## 最新状态（2026-12-08 · Phase 2.3d.1 Wave A G01–G06）

- G01：`BEGIN_PENDING` — BEGIN 追加失败保留字节并在 Tick 重试，禁止永久停滞。
- G02：生产重连/恢复不再调用 `drainPersistenceForTest`。
- G03：`WAIT_OLD_DISK_TASK` 与 FORCE/BEGIN 重试优先于 `!connected` 早退。
- G04：独立维护 ACK — COMMIT 已耐久后检查点失败仍可 ACK。
- G05：未获存档门时 `prepareWorld` 不加载 owned/WAL。
- G06：Owned 排序/JSON 与 WAL 压缩解析在 Worker 内完成。
- 报告：`docs/phases/phase23d1-persistence-finale.md`（Wave A，**0.10.12**）；`docs/phases/phase23d1-wave-b-chunk-scheduling.md`（Wave B，**0.10.15**）；`docs/phases/phase23d2-undo-crash-safety.md` / `docs/phases/phase23d2-undo-perf.md`（Undo closeout，**0.10.22**）。

## 最新状态（2026-12-08 · Phase 2.3c 收尾 F01–F10）

- F01：`FORCE_RETRY_PENDING` — 连续 force 失败不解暂停后直接改世界。
- F02：`ArchiveDiskGate.tryReclaimTerminated`；禁止 idle/shutdown 偷门。
- F03：重连 Tick 状态 `WAIT_OLD_DISK_TASK`，热路径不跳过磁盘交接。
- F04：`forceBatchWalIfNeeded(true)` 不依赖 `batchWalDirty`。
- F05：`WalGroupRange` 按任务 `lastLsn` 推进 `durableAppliedLsn`。
- F06–F08：Checkpoint/Compact/BEGIN 热路径无 `.join()`；`batchBeginDurable` 门闩。
- F09/F10：GameTest 回归 + Real Tick 写入 `docs/phases/phase23c3-wrapup-perf.md`。
- 报告：`docs/phases/phase23c3-wrapup.md`。版本 **0.10.11**。

## 最新状态（2026-12-07 · Phase 2.3c.3 Checkpoint 异步 + WAL Outcome）

- E01/E02/E09：`WalWriteOutcome`；PREPARE/RESULT/COMMIT 统一追加/force 重试；COMMIT 追加失败不得靠 force 拿 ACK。
- E03/E04：`ArchiveDiskGate` 独占存档磁盘；旧 Worker 未释放时禁止新写入。
- E05：`durableAppliedLsn` 约束检查点 `coveredLsn`。
- E06–E08：Owned Checkpoint / Compact / BEGIN+Lean Metadata 经 Worker；单活动任务（热路径 join 见 **0.10.11** 收尾）。
- E10：文档统一为**非破坏性增量生成**（缩小/删除/移动不自动清理；撤销仅当前记录窗口）。UI 三指标延后 Phase 5。
- E11/E12：本机 Fast Drain 10k ≈ **10100–10580 ops/s**、P95 ≈ **1.8–1.9**（对照 2.3b：8151 / 6.714 / 7.866）；100k ≈ **5081 ops/s**（tick max ≈12.3）；Group 32/64/128/256 ≈ 6.1k / 10–12k / 15–18k / 20–22k ops/s。表：`docs/phases/phase23c3-checkpoint-async-perf.md`。默认 CI 不闸 100k。
- 报告：`docs/phases/phase23c3-checkpoint-async.md`。版本 **0.10.10**。PanelGameTest（含 E01/E04/E05/E09 + LARGE）本机已绿。

## 最新状态（2026-12-07 · 第六轮复审跟进）

- 已修：J-08 `clearAppendBlock` + `wal_append_blocked`；J-03 owned 主备双坏隔离并暂停；J-04/C-02 残留（不可解析行可 peek LSN 后按检查点跳过）；J-02 `HttpTimeout` 不再重试；J-07 队列满不再 sync force；C-08 `_sync_store(repair=False)`；C-10 拒绝死 WAL 类型写入；C-11 去掉进程内死账本写入；C-15 收据缓存 32；C-16 bak 提升改为拷贝（频率/节流仍未做）；J-05 禁止混用 LSN/legacy 行；J-06 SyncJob generation 校验。
- **定夺落地**：C-01 = 单次选中 **100 万 contribution cells**（超限拆选同步）；E4 = 撤销/通知日志损坏行**逐行跳过**（原文件保留并打日志）。
- **R7-02 定夺**：不自动 `release`（产品：SU 删除不擦游戏建筑）；孤儿留在 `acknowledged`；`status` 暴露 `orphan_blocks` / `matched_blocks`；清理路径=游戏内撤销。不采用有上限自动清理队列，也不从 ack 剪枝到旁路集合。
- **C-16 定夺**：接受「每次仍全量快照+bak 拷贝、无节流」；拷贝已去掉双编码，频率优化延后。
- **E6**：本机 Windows 已跑通 `runPanelGameTest`（0.10.9 / 2.3c.2 异步排空）；CI 仍以 Linux xvfb game-test 为主，未加 Windows runner 门禁。

## 最新状态（2026-12-07 · Phase 2.3c.2 Batch 热路径异步）

- D01–D05：`ActivePersistenceTask`、Worker Future 取消、独占 IO、`WalDisk` 截断、APPENDED force-fail 中止 connect。
- D06：Core scene/bind 检查点失败进入 `RECOVERY_REQUIRED`，后续 `batch()` 拒绝。
- D07–D10：`BatchPersistPhase`；PREPARE/RESULT/COMMIT 经 Worker；`WORLD_APPLY_READY` 重检；仅 `ACK_READY` 后发 ACK。
- D11–D13：GameTest `drainPersistenceForTest`；T0–T3 时序指标；`SU2MC_MC_PERF` / `_LARGE` 基线说明。报告：`docs/phases/phase23c2-batch-async.md`。版本 **0.10.9**。
- C-01 / E4 定夺见上文「第六轮复审跟进」。

## 最新状态（2026-12-07 · 第五轮复审跟进）

- 已修：检查点下损坏 WAL 跳过校验（C-02）；bind/scene 检查点失败回滚 generation/revision（C-03）；重放拒绝覆盖不同 inflight（C-04）；primary 校验失败不提升 bak（C-05）；`append_blocked` 经成功 `repair_wal_tail` 清除并在 `status.wal_append_blocked` 暴露（C-06）；异会话 payload part(0) 报 Conflict 而非静默清空（C-07）；batch_ack 强制 session_id（C-09）；恢复路径不再硬编码 `core-state.json`（C-12）；part 校验 session 类型并把 undo check 放进锁内（C-13/C-14）。
- C-01 / E4 其后在第六轮定夺落地。
- applyTick 同步 FORCE 修复已随 `54011d2` 推送（Fast Drain 不再被 `forceInFlight` 卡住）。

## 最新状态（2026-12-07 · Phase 2.3c.1 异步持久化基础）

- C01：`APPENDED` 不得当 ACK 等待；重连先 force 或保留 unfinished。
- C02：`UndoPersistPhase` 阶段门闩，仅 `READY_TO_SEND` 可发 `/v1/undo`。
- C03：WAL 压缩按原始行身份顺序保留。
- `com.su2mc.persistence` Worker（队列 4）+ generation 隔离 + `PersistenceIoFault`；热路径 append 仍同步，FORCE 可异步。
- 报告：`docs/phases/phase23c1-async-foundation.md`。版本 **0.10.8**。

## 最新状态（2026-12-07 · 兼容与同步卡顿热修）

- 日志 `SU2MC-1207-1-latest.log`：**未加载 su2mc**（模组列表无 `su2mc`）；会话约 1 分钟，无 SketchUp 同步轨迹。可见 `Can't keep up! … 73 ticks behind`（Axiom/Voxy/Iris/Sodium/Plot 等同装负载）。
- **非创造模式键盘全吞**：`SyncPanelOverlay.key()` 曾对任意按键 `return true`，Mixin 取消全部输入，导致其他模组快捷键失效。现仅拦截面板键（K）并提示创造模式。
- **同步卡顿**：每 tick 多次 `FileChannel.force`（prepare/result/commit 各一次且双开文件）。改为同 tick 合并 fsync：prepare 后一次、result+commit 后一次。
- 创造模式限制只关闭 SU2MC 自身功能，不会改其他模组的游戏模式。

## 最新状态（2026-12-07 · Phase 2.3b.2 恢复边界收尾）

- 分离 `replayFromLsn`（加载的检查点）与 `nextWalLsn`（追加序号）；空 owned 检查点合法。
- `batch_recovered` 关闭已恢复的开放事务；undo `owned_delta` 纳入 WAL LSN 边界。
- 历史事务 `validateWalGroup`；`wal_recovery_blocked` 持久化；COMMIT 步骤幂等；完整 `FileChannel.write`。
- 报告：`docs/phases/phase23c-entry.md`（T01–T05 入口门槛）；异步写盘主体仍为 **2.3c**。版本 **0.10.7**。

## 最新状态（2026-12-07 · Phase 2.3b.1 所有权恢复与检查点安全）

- 多批次 WAL：按事务分组恢复；先校验后提交 owned；身份/结构失败隔离并 `walRecoveryBlocked` 禁止继续生成。
- 真实 WAL `lsn`；检查点覆盖边界；压缩 `min(primary, bak)`；OwnedCheckpoint `force` + 主损坏回退 bak。
- 完成批次不再经检查点写回 lean `pending`；`saveWorldMetadata` 与强制检查点职责分离；0.10.2 迁移延后到 WAL/undo 加载之后。
- 统计：`total_persist_bytes`、`undo_tick_ms`、`undo_blocks_per_second`。
- 报告：`docs/phases/phase23b1-recovery.md` → 边界收尾见 **2.3b.2**。

## 最新状态（2026-12-05 · Phase 2.3b 所有权增量持久化）

- 热路径：`su2mc-state.json` 不再嵌入完整 `owned`；Batch WAL 增加 `batch_begin` / `batch_commit`，`result` 携带 `owned_set`/`owned_remove`；周期性 `su2mc-owned.json` 检查点（128 批或 16 MiB）。
- 基准纠正：S6 真实 `undoImport`/`undoTick`；S5 仅计量材质替换；Fast Drain / Real Tick 分模式；统计字节仅在 perf 开启时用 `Files.size`。
- 目标：常规批次完整 owned 快照 **0** 次；10k 累计持久化写入量较 2.3a 降 ≥80%（含 WAL）。同步 `force` 保留 → 异步写盘 **2.3c**。
- 报告：`docs/phases/phase23b-mc-baseline.md`；ACK 默认 10k/100k 不变。
- Round-20 验收：性能方向通过，崩溃恢复暂不通过 → 转入 2.3b.1。

## 最新状态（2026-12-05 · Phase 2.3a Minecraft 客户端性能基准）

- Core 2.2 专项收口；Dirty Chunk / Mesh 级材质缓存继续延后。
- MC：`McPerfStats` 拆分 applyTick / WAL / owned sort·encode / state_write（含 P95/P99/max）；合成 Batch 基准 S1 默认进 GameTest。
- `SU2MC_MC_PERF=1`：S2 10k、S5 材质替换、S6 撤销子集、S4 近距未加载（`chunk_wait_ticks`）；默认 CI 仅 S1 + PREPARED 复查。
- 实测：1k tick max ≈12.5 ms、10k ≈20 ms ≫ 2 ms；10k `state_write_bytes` ≈25 MiB（全量 owned）；未加载相对已加载有 chunk wait。
- T08：`PREPARED` 执行前复查区块加载，未加载则等待且不重写 prepare WAL。
- T12：进入 2.3b 所有权增量持久化；有序异步写盘 → 2.3c。
- 报告：`docs/phases/phase23a-mc-baseline.md`；ACK 默认 10k/100k 不变。

## 最新状态（2026-12-05 · Phase 2.2.4c 缓存安全 + Large 评估）

- 哈希事务：`next_hashes` 仅成功提交后写入 `mesh_geometry_hashes`；cancel/预算/材质失败不污染已提交态；失败后再提交正确重算。
- 指标：`geometry_hash_hits` / `computes` / `changed`；材质匹配改为有界 LRU。
- 基准：Medium 编辑+彩色矩阵 + 内存粗估；Large 可选 `SU2MC_SCENE_LARGE=1`；Mesh 级三角映射仅测量、默认不落地。
- Dirty Chunk：**不做/延后**（Medium 移动 merge+requeue ≈10% wall，持久化仍主导）；Core 场景专项收口，建议转 Phase 2.3。
- 报告：`docs/phases/phase224c-scene-baseline.md`；ACK 默认 10k/100k 不变。

## 最新状态（2026-12-05 · Phase 2.2.4b 几何/材质缓存）

- 基准纠偏：纯材质操作在稳定几何上断言 `recomputed_instances==0`；完整 `desired` 比较；增量 vs 全量 oracle；Medium 校园夹具 ≥10k 目标方块。
- 缓存：`mesh_geometry_hashes` + 跨 scene 材质匹配有界缓存；`voxel_probe_cells` / hash&material 命中指标。
- 恢复：WAL 归档失败保留 `recovery_error`；孤儿 WAL → recovery；409 带 `code=RECOVERY_REQUIRED`；SyncBridge 优先统一处理。
- 报告：`docs/phases/phase224b-scene-baseline.md`；ACK 默认 10k/100k 不变。

## 最新状态（2026-12-05 · Phase 2.2.4a 恢复三修 + 场景基准）

- P1 恢复：`load_snapshot` 初始化主/备 LSN 缓存，禁止用新主 LSN 猜测 bak；Engine `_bootstrap_persistence` 统一主/bak/坏 WAL → `recovery_error`（进程不崩）；recovery 下成功 `bind` 归档 WAL 并重建干净检查点；MC 对含 `Core recovery failed` 的 409 禁用自动重连。
- 场景：`scene()` 拆分 validate/diff/hash/voxelize/material/merge/requeue/storage 计时与计数；夹具 A–D + 编辑/材质操作矩阵见 `docs/phases/phase224-scene-baseline.md`（`SU2MC_SCENE_WRITE_DOCS=1`）。材质改色当前多数仍会重算体素（观测项，未改算法）。
- ACK 基准默认仍为 10k/100k，`SU2MC_PERF_LARGE=1` 才跑 500k。

## 最新状态（2026-12-05 · Phase 2.2.3c 可靠性收尾）

- P1：`confirmUndoFromCore` 先清 `undoReconcilePending` 再落盘；成功 Undo 走 `_durable_checkpoint(promote_bak=True)`；恢复失败设 `recovery_error` 并保留文件，禁止静默空白化（`batch`/`check` 拒绝，成功 `bind` 清除）。
- P2：`_scan_records` 预计算 `content_end`；compact 使用主/备 LSN 缓存；`storage_ms`/`storage_bytes` = persist + compact。
- 基准：10k/100k/500k 见 `docs/phases/phase223-wal-baseline.md`（本机 `SU2MC_PERF_LARGE=1`：500k ≈ 34.4 s wall，`wal_scan_calls=0`）。

## 最新状态（2026-12-05 · Phase 2.2.3c WAL 性能与恢复收尾）

- 热路径：正常 WAL 追加不再全量 `repair_wal_tail`（仅启动/长度异常时扫描）；`wal_scan_*` / `wal_encode_ms` / `wal_write_ms` / `wal_fsync_ms` / `compact_*` 拆分计量。
- 一致性：任意 `persist()` / checkpoint 都将 `checkpoint_lsn` 推进到 `last_applied_lsn`；主快照损坏恢复使用 `preserve_backup` 保护健康 `.bak`；Scene/Bind 双写提升 bak；跨 revision WAL 拒绝静默重放。
- MC：`undo_reconcile_pending` 写入世界状态并在重载后继续阻断 `/v1/batch`。
- 基准：drain 前场景检查点 + 结束后重启状态全量比对；见 `docs/phases/phase223-wal-baseline.md`。

## 最新状态（2026-12-05 · Phase 2.2.3b Batch/ACK WAL）

- WAL 硬化：torn tail 截断后才追加；write/flush/fsync 失败回滚到 `pre_len`；严格 LSN 连续与内容指纹；`checkpoint` 必须在 `[checkpoint_lsn, last_applied_lsn]`；compact 不越过 primary/bak/调用方上限。
- 生产路径：`batch()`/`ack()` 先写 `batch_issued`/`batch_ack` WAL 再改内存；正常 ACK 不再每次全量快照；周期检查点每 128 条或 WAL≥16MiB；Scene/Bind 强制检查点；启动从快照 + WAL 重放恢复（bak 先重放再写 primary）。
- MC：`undoReconcilePending` 在 quarantine/terminal 后仍阻断 `/v1/batch`，仅 Core 确认或显式 discard 清除。
- 指标：`snapshot_bytes` / `backup_bytes` / `wal_bytes`；`persist_bytes`=三者之和（与 2.2.1 全量快照口径不可直接对比）。基准见 `docs/phases/phase223-wal-baseline.md`（`SU2MC_PERF_WRITE_DOCS=1` 刷新）。

## 最新状态（2026-12-05 · Phase 2.2.3a 持久化基础）

- 可靠性：`batch()` 仅在持久化成功后暴露 inflight；失败回滚队列；未确认撤销（含 `payloadSendTerminal`）禁止 `applyTick`/`/v1/batch`。
- 语义：`remaining`=未派发，`status.queued`/`inflight`/`pending=queued+inflight`。
- 模块：`persistence.py`（format-1 快照 + `.bak` + `core-runtime.wal`）。2.2.3b 已将生产 Batch/ACK 迁到 WAL。
- 指标：`snapshot_*` / `backup_*` / `wal_*`。

## 最新状态（2026-12-05 · Phase 2.2.2 增量差异队列）

- 通信残留：`bind_generation` 先于 `persist`；`payloadSendTerminal` + oversized 跳过重复序列化；永久拒绝保留 notice 不再自动重发。
- 队列：`rebuild_queue`/`requeue` 仅用于 scene/bind/restore；正常 ACK/undo 走 `update_positions`；`batch` 懒跳过失效项；10 万方块 ACK 全量重建 197→0，队列计算 ~6.2s→~44ms（持久化仍占主导，见 `docs/phases/phase222-queue-baseline.md`）。
- 测试：增量 vs 全量 oracle、随机混合操作与 restore；perf unittest 只写 `.su2mc/perf-baseline-latest.json`，不再改写冻结的 `phase22-perf-baseline.md`。

## 最新状态（2026-12-04 · Phase 2.1 收尾 + 2.2.1 基线）

- 通信收尾：`Engine.bind_generation` 覆盖普通/分段 Bind；payload tick 独占；Part Session 409→重绑；Bind 回执校验当前 Session；超限 `payloadOversized` 终止态；错误分类（暂存丢失/永久/可重试）。
- 回归：Core `test_direct_bind_invalidates_stale_segmented_commit` / 回执失效；GameTest 覆盖 payload 独占 tick、part 409 binding-changed 保 notice 重绑、oversized 终止不重序列化；`unittest` 122 通过；`runPanelGameTest` 通过。
- Phase 2.2.1：`requeue`/`persist`/`scene`/`voxelize` 耗时与体积计入 `metrics`/`perf`；离线基准见 `docs/phases/phase22-perf-baseline.md`（10k/100k 全量 ACK；大 N 可选）。

## 最新状态（2026-12-04 · Phase 2.1.1 分段生命周期）

- P1：bind 分段允许新 Session（undo 仍校验当前绑定）；`bind_generation` 拒绝迟到 commit；tick 驱动分段重试；commit 回执缓存；`last_confirmed_undo_id` 避免误删未确认 notice。
- P2：`/v1/undo` 与 `/v1/undo/commit` 统一 400 处理；客户端 64 MiB 预检；`paused` 不阻断 bind/payload；生命周期失败注入测试。

## 最新状态（2026-12-04 · Phase 1 封板 + Phase 2.1）

- Phase 1 封板：`/v1/undo` HTTP 400 分类（空清 / epoch 超前保留重绑 / 其余隔离）；Core undo 去重命中仍 `persist`；ACK 后先存状态再删 notice；双区块恢复全程（焦点 chunk 完成后前进下一未加载 chunk）、bind 失败重试、epoch-ahead GameTest；`test_undo_duplicate_retries_persist_after_flush_failure`。
- Phase 2.1：owned/undo 体积基线见 `docs/phases/phase2-comms.md`（160k owned / 700k undo 超 8 MiB）；`PayloadUploads` + `/v1/payload/part`、`/v1/bind/commit`、`/v1/undo/commit`；MC `PAYLOAD_SOFT_LIMIT` 6 MiB 走分段上传；直连超限 413、分段提交 HTTP 与 GameTest 覆盖。

## 最新状态（2026-12-04 · Phase 1.4 第六轮收尾）

- P1：恢复单区块顺序调度（`recoveryFocusChunk` + `recovery_done`）；恢复完成与 `bindAfterRecovery` 绑定重试分离（防空 pending NPE）；空 `undoNotice` 不入发送队列，`/v1/undo` HTTP 400 终止；`EXTERNALLY_MODIFIED` 对账清除与世界不符的 owned（存档回退匹配则保留）。
- P2：撤销 notice 按 `WAL_GROUP` 分组落盘，禁止逐块全量重写空/完整 JSON；`earlyResultRows`+`prepareRows` 一次预写、失败统一回滚；恢复期 WAL 只回放一次，进度变化才 `checkpoint`。
- GameTest：双远处 chunk 焦点、离线 bind 不 NPE、空 notice 丢弃、失效 owned 对账、混合预写回滚。

## 最新状态（2026-12-04 · Phase 1.4 最终收尾）

- P1：`needsOwnershipRecovery` 要求 `batch==null`（活动批不再误入恢复清理）；`recover` 对 UNLOADED 调 `ensureImportChunk`，EXTERNALLY/AMBIGUOUS/NOT_EXECUTED 不阻塞；恢复完成后再 `/v1/bind`（`bindAfterRecovery`）；`applyPrepared` 执行前重验当前空气/owned；result WAL 失败保留 APPLIED/SKIPPED，仅经 `pendingResultWal` 重试持久化。
- P2：身份不匹配 WAL 原子隔离为 `su2mc-batch.quarantine.<ts>.jsonl`；`BatchRecovery` 严格要求 result `state` 与 prepare `before_air`；`undoNotice` 期间禁止改参考点；撤销首次删块前先持久化 notice。
- GameTest 生产链路覆盖：acceptBatch→tick 不进恢复、PREPARED 后玩家块不覆盖、result WAL 失败不二次 RELEASE、EXTERNALLY 不永久阻塞、恢复后 owned 认领、WAL 隔离与严格字段。

## 最新状态（2026-12-04 · Phase 1.4）

- Phase 1.4 事务闭环：`replayBatchWal` 在 `recover` 前合并 `su2mc-batch.jsonl`；`applyTick` 按 `op_states` 扫描并用索引写 ACK；未完成所有权恢复时拒绝新批次；`undo_id` 内容不可变（Core fingerprint）；WAL 分组 `force`；撤销通知原子替换；CI GameTest 3 分钟硬超时并上传诊断。

## 最新状态（2026-12-03）

- 修复 owned 材质改色、真实 ownership 持久化、release、核心状态快照、旧批次 ACK 收敛、撤销墓碑与自动重连。
- Ruby 现按几何/颜色/实例哈希发送增量；核心仅派发 acknowledged→desired 差集，无变化不会产生 MC 写入操作。
- 移除 100,000 固定目标方块上限；保留 1,000,000 累计贡献、2,000,000 体素工作、64 MiB/1024 段上传保护。
- 2026-12-04 本地验证：120,001 级目标模型仍可后台计算并按每批 512 个操作派发；Minecraft 参考点支持手动 X/Y/Z、锁定持久化、锁定后输入拒绝，以及方块轮廓加全可建筑高度中央线渲染。
- 创造模式门禁：Client GameTest 显式进入创造模式后执行全部同步断言；切换到生存模式后 K 面板拒绝打开，桥接与世界标记关闭。同步工具只注册到创造模式工具栏入口。
- 生成候选与 MC 接收器统一为 280 项安全建筑方块白名单，排除 TNT、命令方块、基岩、液体、刷怪笼和功能/发光/重力类。
- `.github/workflows/ci.yml` 运行 Python unittest、Ruby 语法与增量过滤测试、Fabric build、MC Client GameTest、版本与 RBZ 打包烟测。
- P0 复审尾项：MC Client GameTest 已修复 1.21.10 / Fabric API 0.138.4+1.21.10 的窗口焦点、输入和等待 API 迁移，并在 JDK 25 本地实际通过；[GitHub Actions run 47073141299](https://github.com/Theopote/su2mc/actions/runs/47073141299) 的 core、package、game-test 均通过。客户端 GameTest 当前在 Ubuntu/Xvfb 执行，Windows 客户端行为仍需手动验收。改色、release、owned 往返有生产 `SyncBridge` 回归覆盖；改色 GameTest 直接调用 `apply()`，尚非 SU→Core→MC 全链路验证（T6c 部分关闭）。
- 客户端 GameTest 依赖 Fabric 内部 `ClientGameTestImpl`（升级 Fabric API 时须复核）；测试 mixin 将世界加载上限设为 2,700 tick，并节流每 tick INFO。CI `game-test` 与 core/package **并行**，跑在 Ubuntu/Xvfb；步骤硬超时 5 分钟、job 8 分钟，失败/取消时上传 logs。`panelGameTest` 启用 `-Dfabric.client.gametest.disableNetworkSynchronizer=true`，避免 CI 上 packet lockstep 导致 `Timeout loading world`（level 一直 null）。慢 runner 曾在 spawn ~16% 时撞 1,800 tick（[run 47512443184](https://github.com/Theopote/su2mc/actions/runs/47512443184)）；Windows GHA 曾把客户端冻住导致 tick 无效（[run 47337634358](https://github.com/Theopote/su2mc/actions/runs/47337634358)）。成功路径约 1 分钟（如 [run 47323452270](https://github.com/Theopote/su2mc/actions/runs/47323452270)）。
- 第三轮尾项（2026-12-03，本机 Windows、Temurin JDK 25.0.4.1）：Python 97 项、Fabric build 和隔离 Client GameTest 通过，覆盖撤销通知去重、日志检查点与旧状态迁移、损坏日志报错保留、pending 清理失败重试、旧批次迁移以及核心直连/分段场景互斥。Windows 客户端仍无 CI 门禁；新会话补发已验证核心差分，尚未完成三端断线重连实测；损坏日志仍需备份后人工修复。
- 第四轮本地验证（2026-12-03，Windows 11、Python 3.13.10、Temurin JDK 25.0.4.1）：可靠性测试 15 项、Fabric build 与隔离 Client GameTest 通过，覆盖 Windows 原生快照替换及失败路径、运行中撤销日志重建、清理重试时的心跳和实际键盘事件。该本地结果不能替代 HEAD 的 GitHub Actions 重跑。
- 第四轮续项（2026-12-03，同机）：Core 103 项、Fabric build 和隔离 Client GameTest 通过，覆盖 pending 检查点重启、未加载/不匹配位置重查、流式与直连场景的增量结果和请求幂等。约 1.56 MiB、150 个全部引用网格的样本，`tracemalloc` 记录的 Python 堆峰值从约 20.3 MB 降至约 14.1 MB；这是样本测量，不含 SQLite 原生内存或操作系统缓存，也不是总内存上限。单网格、缓存及目标体素仍会驻留内存。
- Palette 已按 Minecraft 1.21.10 客户端资源重生成：1,166 条目录、1,159 个可见颜色、280 个安全同步方块。

以下为早期验证记录，不替代上面的当前行为。

## 2026-10-17 · 0.9.1 连接与批次稳定性

- Python 全量 60 项通过；随后新增版本一致性检查并重跑可靠性 7 项通过。覆盖 ACK-next 连续批次、相同 ACK 重试不重复累计、改变 ACK 拒绝、非 ASCII 鉴权返回 401、残留目录只清理已退出进程的过期带标记目录、进程存活检测、配对替换与父进程退出时核心正常退出。
- Ruby 请求回调回归通过：409 计算重试保留连接状态，401/403/500 清除状态；既有确认、自动同步开关和阶段进度检查通过。未执行原生 SketchUp 端到端建模验证。
- Fabric build + runPanelGameTest 通过。新增本地 HTTP 测试端，实际收到撤销分支和反向扫描分支发出的心跳；既有撤销保护、日志重载、512 格远区块生成、左侧折叠、自由鼠标、键盘路由、滑条、灰色按钮悬停提示和关闭恢复回归通过。测试客户端自动退出，仅使用隔离测试世界。
- 0.9.1 JAR/RBZ/核心 ZIP 已打包；解压 RBZ 核心的 pythonw 后台启动、带 Origin 认证、颜色映射、心跳、ACK-next 重试和配对替换后正常退出通过。所有运行时和包元数据版本一致，打包与测试均增加一致性校验。
- 工作流移到仓库根 .github/workflows，修正 Java 工作目录并增加 Python 测试任务；尚未在 GitHub 托管运行。
- 本轮未解决纯 Python 体素计算速度、全量目标集合的峰值内存与取消计算能力；不宣称百万方块吞吐实测。没有恢复固定模型大小上限，也没有改变完整提交与仅填空气语义。

## 2026-10-17 · 0.9.0 左侧收起与紧凑面板

- 收起窄条命中与绘制统一改为屏幕左侧 12 GUI 像素，< 收起、> 展开。展开仍为左侧四分之一。
- 内容高度 386 → 278，移除常驻 SU 原点、范围、导出、撤销和页脚操作说明。说明迁移到按钮/滑条悬停提示；保留实际连接、参考点和操作结果。HUD 提示直接提取绘制，支持灰色按钮，延迟 400ms，提示绘制在滚动条之后。
- Fabric build 与 runPanelGameTest 通过：实际点击左侧窄条展开、灰色撤销按钮的鼠标命中、失焦保留、输入捕获、中键视角、64 格滑条、远区块放置及撤销重载回归。已查看原生截图确认撤销提示可见；末次仅调整提示与滚动条绘制顺序，再构建验证。
- 本机 Gradle 缓存缺少 Maven/运行库，已通过 Maven Central 官方 Google 镜像恢复，使用临时 init 文件与独立进程完成构建，未改项目依赖版本或仓库配置。0.9.0 JAR 修订，RBZ/核心无需更新。

## 2026-10-15 · 0.9.0 确认、进度、后台焦点与折叠

- Ruby 独立 contract smoke 通过：取消手动更新不执行导出；确认后打开进度面板再提交；所选范围入口确认；自动同步首次开启确认、关闭不确认；生成进度按已处理量更新，未知计算量不伪造百分比。Ruby 语法检查通过；未启动原生 SketchUp 检查消息框与 HtmlDialog 外观。
- Fabric build + runPanelGameTest 通过：在真实单人世界模拟 Window.onFocus(false/true)，面板失焦后仍保留、无暂停屏幕，关闭恢复原 pauseOnLostFocus；实际点击标题收起按钮与最右窄条完成折叠/展开，点击不泄漏为世界攻击。既有远区块生成、撤销、滑条与键盘/中键回归通过，临时游戏已自动关闭。
- 0.9.0 JAR/RBZ/核心 ZIP 打包，解压 RBZ 的核心后台启动、认证 HTTP、颜色映射与心跳检查通过。需同时更新两端，RBZ 内含同版本核心。

## 2026-10-14 · 0.8.0 正向大模型

- 移除 SU 与核心的 50,000 面/三角形、1,000 实例、100,000 目标方块、200,000 累计占据及参考点 ±256 格门槛。单包 8 MiB 保留，正常 SU 使用分段上传与后台场景任务。
- Python 54 项回归通过；上传临时文件清理实现调整后，额外重跑 5 项大模型测试通过。包括 400×300 平面 / 120,000 方块、最远 X=999、235 个最多 512 操作的批次、9 MiB 场景分段 HTTP、提交重试幂等、后台失败不改 revision、超过旧网格/实例上限、斜三角投影与暴力 SAT 比对。
- Fabric build + 原生 runPanelGameTest 通过：参考点外 512 格的未加载区块异步加载、批次校验与实际放置；新增追加式撤销日志存在，检查点小于 32 KiB，日志重载后只撤销最新模型并保护玩家改动。既有侧栏输入/滑条测试通过。临时游戏自动退出，没有修改用户世界。
- Ruby main.rb 语法检查通过；0.8.0 JAR/RBZ/核心 ZIP 打包及 RBZ 解压核心后台启动、认证 HTTP、颜色映射和心跳检查通过。此次未运行 SketchUp 原生大场景端到端测试。
- 当前目标体素仍完整驻内存；先算完再放置，不保证任意规模的峰值内存或耗时。Minecraft 世界边界/高度仍有效。反向半径 64 和网格复杂度限制保持原有规则。

## 2026-10-13 · Minecraft 撤销导入

更新同版本 0.7.0 JAR，RBZ/核心接口保持兼容。新增 K 侧栏“撤销上次导入”，每个 session/revision 只记录实际成功放置的位置；全跳过的新提交保留上一有效记录。记录随世界的 su2mc-state.json 保存，旧版本已有建筑不追溯生成撤销记录。单次撤销最多 256 个方块 / tick、2ms 软预算，区块须已加载，当前状态改变或带方块实体时保留；撤销后生成保持暂停。

Fabric build 和 runPanelGameTest 通过（临时单人世界，生产 SyncBridge 方法）：移除新增方块、保留玩家改成泥土的位置、单次历史消耗、保存后由 prepareWorld 重新加载、只撤销最新导入而保留更早模型、第二次撤销不删除旧模型。侧栏、滑条、中键视角和输入捕获回归同时通过。测试世界自动关闭。

## 2026-10-13 · 0.7.0 完整补空位与 64 格反向范围

- Python unittest：49 项通过（35.5 秒），包括重复新请求重新提交全量、相同请求/ACK 幂等、旧批次 ACK 不消耗新任务、删除不发 release、skipped 不计冲突。
- 半径 64 的压缩实心区域：2,146,689 体素、99,846 暴露面、6 个合并面，坐标 -64 至 65；游程重叠、越界与材质索引校验通过。
- Fabric build 与 runPanelGameTest 通过。原生临时单人世界验证空气放置成功、已有 SU 方块与玩家方块不覆盖、清空后可补回、release 拒绝；滑条拖至 64 且面板外拖动不攻击世界。原有侧栏键鼠验证同时通过。
- Ruby main.rb 语法检查通过；RBZ 提取后的核心后台启动、认证 HTTP、颜色和心跳测试通过。SketchUp 原生 EntitiesBuilder 双端联动本次未重跑。
- 发布 0.7.0 JAR/RBZ/核心 ZIP。同步范围默认为全部可见模型，主动绑定选择集时完整提交选择集；反向导入的可见组也参与。每次新反向任务产生独立组，同任务重试仍去重。

# 0.6.0 Minecraft 侧栏修订验证（2026-10-13，Minecraft 26.3 历史记录；当前 1.21.10 由最新 GameTest 覆盖）

- 输入状态检查通过：UI/游戏归属、跨边界释放、拖动捕获、Esc 重复事件与关闭清理。
- 原生 Minecraft 26.3 / Fabric 0.19.5 客户端加载生产鼠标/键盘 Mixin 成功；1280×720、640×360、320×240 GUI 坐标尺寸下四分之一宽度与控件边界及滚动检查通过。结果 .su2mc/panel-runtime/panel-runtime-result.json。
- Fabric Client GameTest 独立单人世界通过：HUD 不安装全屏 Screen、释放光标、中键专用视角、UI 内外键盘路由、进入 UI 释放 held W、滑条拖出面板变为半径16但不攻击、Esc 关闭恢复抓鼠且不打开暂停菜单。结果 .su2mc/panel-gametest/panel-gametest-result.json；截图 screenshots/0000_su2mc-left-sidebar.png。测试模组不进入发布 JAR，不使用实际世界或核心服务。
- Fabric 发布构建、打包检查与提取 RBZ 核心检查通过；发布 JAR 不含测试模组。再次 GameTest 验证工具重复使用不会关闭已打开侧栏。此次仅需更新 JAR；协议与 RBZ/核心版本仍为 0.6.0。普通游戏中的其他模组兼容性、自由鼠标射线拾取不在本次验证范围。

# 0.6.0 反向导入验证（2026-10-08）

- 46 项 Python 测试通过；新增 8 项几何/隐藏面/法线/色彩边界/范围/面数/幂等/认证 HTTP 测试。10×10×1 墙体 240 暴露小面合并为 6 个矩形面；空腔保留内壁。
- Fabric build 和 Ruby 语法检查通过；已提供真实 SketchUp 隔离 HTTP 导入脚本。当前安装目录缺少 SketchUp.exe，启动失败，原生导入与撤销尚未验收。真实 Minecraft UI/扫描也尚未游戏内验收。
- 体素近似/贴图限制、12,000 面上限、内存任务与分帧非原子扫描见 reverse-import.md。

# 0.5.1 外部建议采纳与加固验证（2026-10-03）

- 工具条修订：启动并连接改为插头；自动同步关闭为灰色左滑块，开启为绿色右滑块，同时更新提示文字、菜单文字与原生勾选状态。面板关闭时仍更新工具条。保持 0.5.1 协议版本，仅需更新 RBZ。
- 真实 SketchUp 26.2.243 命令验证通过：初始关闭、点击开启/关闭、面板关闭时更新、自动关闭后复位。结果 .su2mc/sketchup-smoke/toolbar-result.json；验证图标路径与 validation 返回值，未进行截图验收。SVG XML 校验和重新打包后的 RBZ 核心启动检查通过。

- 38 项 Python 测试通过：新增 MC 在线 lease 到期、SU status 不延长 lease、暂停期间心跳保持批次/revision不变、有效 batch/ack 更新在线时间、错误认证和过期会话拒绝。
- Fabric build 通过。新增 MC 暂停时 HTTP heartbeat、可达状态分离与立即安排重试、界面离线红色；这些真实 Minecraft 交互和网络中断场景尚未进行游戏内验收。
- 真实 SketchUp 2026 / Ruby 3.2.2 隔离缓存测试通过：两立方体初次 52 方块；纯移动 rebuilt=0/reused=3；一个定义推拉 rebuilt=1/reused=2、目标60，另一网格对象保留；面材料 RGB 编辑 rebuilt=0、只提交颜色，核心不重算体素也不增加 mesh_uploads；标签文件夹隐藏目标34、恢复60。
- 空闲连接测试关闭本次启动的隔离核心，SU 自动检测离线；重启相同端口核心后空闲检测恢复；新的MC模拟会话绑定触发自动快照重发，目标恢复60，无需进一步修改模型。结果 .su2mc/sketchup-smoke/cache-v2/result.json。
- 原生编辑回归通过：保持组内编辑推拉3m立方体至4m，26→34方块；非零组平移正确。结果 .su2mc/sketchup-smoke/edit-v051/result.json。
- 初次缓存测试使用 Entities 对象作 Hash 键发现不同 API 包装对象不能可靠定位缓存；改用父定义 persistent_id 后完整重跑通过。只操作项目内临时模型和隔离核心，不保存模型或修改实际 Minecraft 世界。
- RBZ 解压后的独立 pythonw 核心认证 HTTP、完整目录改色、heartbeat 与revision保持检查通过。

时间片是软预算；Face#mesh、排序/哈希/JSON编码和MC单次方块联动/日志I/O仍可能超时。未验证大场景TPS，未增加OKLab/ΔE2000，也未增加macOS支持。详见 [建议核查](review-v0.5-suggestions.md)。

# 0.5.0 完整方块目录验证（2026-10-03，Minecraft 26.3 历史记录；当前 1.21.10 结果见最新状态）

- Minecraft 26.3 实际注册表扫描 1,286 个方块；导出器逐项核验 MC 接收器支持所有非空气原版 ID，空气不接受为生成目标。解析默认模型状态和纹理后得到 1,279 个颜色候选、17 个重叠分类；7 个不可见记录保留但不匹配。
- 35 项 Python 测试通过，新增完整目录覆盖、不可见过滤、自然/玻璃/植物/发光分类、稳定候选特性、扩大集合的色差不增、分类切换复用几何。重复 RGB 允许多个 ID，相同色差优先稳定完整方块；例如石头优于虫蚀石头。
- Fabric build 与独立 catalog 源集导出通过；RBZ 解压后的 pythonw 核心通过认证 HTTP、完整候选数量、自然方块匹配和颜色增量不重算检查。
- 真实 SketchUp 2026 隔离测试通过：面正面/背面 RGB 与实例继承提取；稳定候选生成 26 个石头；材质 RGB 编辑和切换 all 后生成 26 个橡木板操作，候选 1,279/目录 1,286，不释放、不重算几何。结果位于 .su2mc/sketchup-smoke/catalog-v2/result.json。
- 首次完整目录 smoke 的最后一项因测试误用告示牌代表色作为木板预期而失败；修正输入为实际橡木板 RGB 后完整重跑通过。测试未向 Minecraft 用户世界写入。真实世界内特殊方块物理行为和视觉外观尚待验收。

# 0.4.0 颜色映射验证（2026-10-03）

32 项 Python 测试通过：D65 标准 Lab 值、48 色 palette 往返、候选家族过滤、RGB 校验、颜色增量不重算几何、仅受影响体素更新、共享实例继承颜色、重叠删除恢复颜色、模式切换和无效请求原子性。Fabric build 成功；RBZ 解压后的独立核心通过 pythonw 后台启动、认证 HTTP 和颜色映射检查。

真实 SketchUp 2026 隔离测试通过：组材质继承生成 26 个红色混凝土；MaterialsObserver 检测材料 RGB 改色，生产自动同步提交 26 个蓝色混凝土更新，不释放方块也不重算几何。测试模拟 MC 拉取与确认，没有向实际游戏世界写入。新版彩色方块在实际 Minecraft 世界中的外观仍待用户验收。

# 0.3.1 验证更新（2026-10-03）

26 项 Python 测试、Fabric 构建和 RBZ 独立核心启动通过。真实 SketchUp 26.2.243 / Ruby 3.2.2：嵌套编辑前后网格及实例变换一致；生产观察者和自动定时器完成整个模型首次同步（26 方块）及保持组内编辑的推拉更新（34 方块），非零平移保持正确。测试使用隔离核心，没有向实际游戏世界写入。实际游戏自动重连及更新后的世界显示尚待验收。

# 0.3.0 验证更新（2026-10-03）

26 项 Python 测试通过；新增原生 SketchUp Origin + 配对认证及拒绝网页预检测试。0.3.0 Fabric build 通过。RBZ 解压后的独立核心通过 pythonw 后台启动与认证 HTTP 检查，不依赖项目核心目录。真实 SketchUp 26.2.243 / Ruby 3.2.2 新版加载与原生 HTTP 五次场景更新通过（模拟 MC 最终 26 方块、待处理 0）；实际 Ruby Process.spawn 启动 pythonw 并完成原生认证请求通过。隔离测试未向游戏世界写入。实际游戏内右键提示、自动连接和布局仍待验收；后续历史记录不代表本版全部交互已通过。

# 0.2.0 验证记录（Minecraft 26.3 历史记录）

日期：2026-09-27。

## 已通过

- Python 3.12.10：23 项 unittest 全部通过，包含真实 loopback HTTP 请求测试。
- 新增真实 SketchUp 导出夹具回归：3 m 立方体生成 26 个表面方块；平移 5 m 产生 52 项增删操作且仅上传一次网格；重叠删除、嵌套变换和全局原点偏移正确。
- SketchUp 26.2.243 / Ruby 3.2.2：专用临时模型中真实 API 网格、12 个三角形、英寸转米、矩阵转置、共享定义、嵌套变换及工具条/HtmlDialog 创建通过。测试使用 abort_operation 撤销临时几何。
- 轴对齐单位立方体、3 m 空心立方体、负坐标、三角形内部覆盖、退化三角形和计算预算。
- 实例变换增量、共享占据删除、重复请求与 ACK、新场景追赶在途批次、冲突抑制、会话/版本错误、无变化零写入、改方块不重算几何。
- 旋转/缩放的增量结果与独立全量重算一致。
- HTTP 认证、拒绝跨源浏览器请求、模拟 SU→Core→模拟 MC 的完整请求/确认链路。
- 历史验证环境：Java 25 / Minecraft 26.3 / Fabric Loader 0.19.5 / Fabric API 0.161.0+26.3 / Loom 1.18.2；Gradle build 成功，包含 main 和 client 源集。
- 历史 `runClient` 日志：SU2MC 0.1.0 被 Fabric 加载，Minecraft 26.3 集成服务端启动，玩家进入单人世界。系统性能计数器相关警告未阻止启动。

## 尚未通过真实应用验收

- 0.2.0 新工具图标、创造模式列表、右键/K 面板布局、原点拾取确认和存档恢复尚未完成实际游戏内验收。0.1.0 启动记录不代表新功能通过。
- 真实 SketchUp→Python→Minecraft 世界写入、删除/撤销及断线重连联合验收仍待完成。
- Java 构建成功不等价于真实世界写入正确；模拟 MC 的 HTTP 测试不等价于 Fabric 世界集成测试。
- 真实 SU 导出测试发生在最后一轮设置面板文案调整之前。真实 SU HTTP 五版本测试已编写（tools/run_bridge_smoke.py 与 tools/sketchup_smoke.rb），但未运行完成，不计作通过。
- 崩溃/存档一致性、区块卸载、百万体素性能及长期持续同步尚未验证。

## 交付物

运行 `tools/package.py` 生成 `dist/su2mc-0.2.0.jar`、`dist/su2mc-0.2.0.rbz`、`dist/su2mc-core-0.2.0.zip`，附使用说明与 SHA-256 校验和。打包前检查 JAR 版本、工具与客户端类、物品模型资源及 SketchUp 扩展版本。

RBZ 结构为顶层 `su2mc.rb` 和 `su2mc/` 目录；未自动安装到 SketchUp。JAR 未复制进用户日常游戏实例。开发客户端使用项目 `mc-mod/run/` 目录。

