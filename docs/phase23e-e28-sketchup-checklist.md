# Phase 2.3e E28 — SketchUp human checklist (NOT RUN)

Ship: **0.10.43**. This document is a human live checklist only. **Do not mark rows passed** for this release — every row is **NOT RUN**.

Ruby unit tests and plugin smoke do **not** satisfy E28.

## Shared rows (all building scales)

| Step | Result |
| --- | --- |
| 基础连接：启动 Core、连接 Minecraft、拾取参考点 | NOT RUN |
| 首次生成：选择模型并同步 | NOT RUN |
| 增量增加：添加墙体、楼板或屋顶 | NOT RUN |
| 材质变更：修改部分建筑材质 | NOT RUN |
| 缩小与删除：删除部分模型，检查非破坏性保留 | NOT RUN |
| 连续修改：Minecraft 正在施工时继续修改模型 | NOT RUN |
| 长间隔同步：首次同步完成后超过五分钟，再提交变化 | NOT RUN |
| 长空闲后续同步：idle 后继续同步，不丢 pending | NOT RUN |
| 上传失败恢复：SCENE_STAGING_CORRUPT / WRITE_FAILED 后自动或「立即同步」恢复 | NOT RUN |
| 快速连续编辑：短间隔多次改模型并触发同步 | NOT RUN |
| 大型本地更新：大 footprint 本地改动后一次同步 | NOT RUN |
| 连续多次提交 Revision | NOT RUN |
| 嵌套组件与重复实例 | NOT RUN |
| Core 计算期间继续编辑 | NOT RUN |
| 玩家保护：手动修改已生成方块，再同步 | NOT RUN |
| 撤销：撤销最近一次生成，检查玩家修改保留 | NOT RUN |
| 大型 Undo Notice | NOT RUN |
| 模型移动 / 缩小 / 材料变更组合 | NOT RUN |
| 重新连接：关闭 Core 后重启并重新同步 | NOT RUN |
| 世界重入：退出 Minecraft 世界后重新进入 | NOT RUN |
| 连续局部编辑 + 自动同步 | NOT RUN |
| 取消后重来 | NOT RUN |
| Undo 后不自动补回撤销格 | NOT RUN |
| Core 重启后恢复与重同步 | NOT RUN |
| MC 重进世界后继续施工 | NOT RUN |

## Small house

| Step | Result |
| --- | --- |
| Select / sync small house | NOT RUN |
| Units / materials / anchor | NOT RUN |

## Mid-rise

| Step | Result |
| --- | --- |
| Select / sync mid-rise | NOT RUN |
| Multi-floor incremental edit | NOT RUN |

## Cluster

| Step | Result |
| --- | --- |
| Select / sync building cluster | NOT RUN |
| 大型模型：多层建筑或建筑群 | NOT RUN |
