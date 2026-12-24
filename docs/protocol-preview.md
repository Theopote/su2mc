# 0.5.1 实际预览协议

> 注意：本文件是**当前正在使用的实际 HTTP 协议说明**（[`protocol.md`](protocol.md) 为早期长期设计草案）。

本文件描述已实现接口。`protocol.md` 为后续完整方案，不是本次预览版的准确接口表。

全部请求需 `Authorization: Bearer <token>`。服务仅绑定 loopback；带 Origin 的请求须同时携带 X-SU2MC-Client: sketchup 及有效 Bearer 配对认证；其他 Origin 请求被拒绝，不开放 CORS 和 OPTIONS 预检。JSON UTF-8，单请求上限 8 MiB，不支持压缩或 chunked request；场景可按段上传，整次上传最多 64 MiB、1024 段。

| 方法与路径 | 行为 |
| --- | --- |
| GET /v1/health | 返回状态（也需要认证） |
| GET /v1/status | 返回当前世界绑定、场景 revision、目标/已管理/待应用/冲突计数 |
| POST /v1/bind | MC 提交 session_id、world_id、dimension、anchor、owned 列表 |
| POST /v1/scene | SU 提交场景增量或 replace 快照 |
| POST /v1/scene/cancel | 取消正在后台计算的同一 request_id |
| GET /v1/batch?session=… | MC 每约 250 ms 拉取最多 512 项操作；只有一个在途批次 |
| POST /v1/ack | MC 执行完批次后提交每项 ok/conflict；收到确认才拉取下一批 |
| POST /v1/undo | MC 撤销完成后提交需要从核心永久抑制的位置 |

`/v1/scene` 字段：`session_id`、`request_id`、`base_revision`、`replace`、可选 `clear_revoked`（默认 false；为 true 时清空撤销抑制坐标，供用户主动完整同步补空位）、`meshes`、`instances`、`deleted`、`scale`、`origin`、`block`。

- meshes 是 mesh_id → {vertices, triangles, colors?} 字典；米制局部坐标，三角形 0 起始索引。
- instances 是 instance_id → {mesh_id, transform, color?} 字典；row-major 4×4，米制平移，作用于列向量。
- deleted 是待移除 instance_id 列表。replace 为 true 时替换场景，在完整计算校验成功后才提交。
- scale 是方块/米；origin 为固定 SU 米制原点；block 为许可的完整建筑方块 ID。
- 0.5.1 SU 插件固定 origin=[0,0,0]，MC anchor 由工具拾取确认。映射为 anchor + scale × [SU.x, SU.z, -SU.y]，不按包围盒重新居中。
- 最近一次 request_id 的相同内容重传幂等；内容不同或 base_revision 失配返回 409。SU 首次同步发送 replace 快照，之后仅发送几何哈希变化的网格、颜色补丁、变化实例和 deleted。

批次结构为 `{type:"batch", batch_id, sequence, session_id, revision, operations}`。每项是 `{op:"set", pos:[x,y,z], block:"minecraft:white_concrete"}` 或 `{op:"release", pos:[x,y,z]}`。空队列返回 `{type:"idle", …status}`。

ACK 为 `{session_id, batch_id, results:["ok","conflict",…]}`，每项按操作下标对应。MC 保留已执行 ACK，网络失败只重试确认，不再次执行世界修改。Core 在 ACK 前保持批次不可变。新场景计算与在途批次并存，ACK 后从实际应用状态追赶最新目标。过期批次的成功 `set` 记入 `forced` 以强制再收敛；成功 `release` 从 `acknowledged` 移除该坐标（不 forced），以便重建场景时补 `set`，且在 desired 已空时不产生空 release。

冲突位置不自动热循环重试，新场景提交会清除冲突抑制并再尝试。Core 只把 acknowledged/desired 差集排入队列；新场景提交后旧批次被标为 retired，仍可幂等确认，但确认结果不会直接写入新场景的 acknowledged，而是标记受影响位置让最新场景重新收敛。删除最后一个贡献时生成 `release`，MC 仅在位置仍等于本绑定最后写入状态时清为空气。

MC 将 owned、暂停状态、未完成批次与待发送撤销通知原子写入世界存档。Core 将绑定、场景缓存、desired、acknowledged、在途批次和撤销墓碑原子快照到 `core-state.json`。普通核心重启后可继续同一会话；MC 会话替换时由真实 owned 重新对账，SU 只需为新会话重提增量/全量快照。

Core 无法在没有 MC 请求时独立验证世界方块状态；崩溃恢复后的 owned 对账发生在 `/v1/bind`。同一会话重新绑定会用 MC 发来的完整 owned 替换 acknowledged；未重新 bind 时，Core 不宣称已完成世界实物核验。恢复出的待处理反向任务带 `recovered: true`，仍可由 SketchUp 正常确认，不会静默重新生成。

MC 重载 owned 时按方块 ID 判断是否仍属于玩家或本绑定；同一 block id 的属性变化（例如原木朝向）会保留记录，但默认状态精确匹配仍是自动覆写/释放的前提。

后台场景计算最多运行 120 秒，可由 `/v1/scene/cancel` 取消；未提交的分段上传 300 秒后过期，续传需从 segment 0 重新开始。Core 快照写盘前 fsync，并保留上一份 `.bak`；损坏快照会备份为 `.corrupt` 后重建。

MC 按 tick 最多执行 256 项操作且预算约 2 ms，不包含批次日志文件 I/O 耗时。操作和区块保存都不具备全批原子性。MC 当前没有多在途序列窗口；sequence 用于诊断，幂等依赖 batch_id 和保留 ACK。

## 颜色增量（0.5.1）

scene 可增加 mode="single"|"color"（默认 single）、palette=["stable"]（默认稳定建筑方块），可选 all/full_cube/stone/wood/earth/terracotta/glass/metal/concrete/wool/glazed_terracotta；多个分类为并集。colors 是每个三角形对应的 RGB 整数三元组、精确 block id 字符串（如 `"minecraft:stone"`）或 null，长度须等于 triangles；instance.color 同理。block id 须在共享建筑方块白名单中，精确项绕过 nearest 与 exclude。缺失/空材质回退至 block。

mesh_colors={mesh_id:colors} 只替换已有网格的三角形颜色，不传几何。场景校验失败不提交颜色或 revision。几何、变换和比例不变时复用 cell→triangle 缓存，再计算方块差分。边界重叠采用第一个相交三角形；实例按 ID 排序，后者覆盖前者，删除后恢复剩余贡献。

status 包含 palette_version、color_count、最多 32 条 color_matches（rgb、block、delta_e）。MC 接收器用与核心相同的 280 项建筑方块白名单校验，排除 TNT、命令方块、基岩、液体、刷怪笼、功能/发光/随机刻/重力方块。放置前检查 canSurvive，放置后确认实际状态，不可放置的位置报告冲突。所有者仍保存 block_id，邻接连接形状变化可能产生冲突，尚未保存任意方块状态属性。

status 新增 catalog_count（完整目录数量）、candidate_count（当前选择候选数）、palette_categories（id/label/count）。color_matches 新增 source，区分模型纹理、特殊纹理近似、生物群系染色近似和地图色近似。目录记录包含没有可见颜色的空气、屏障等，但 all 匹配集合只包含有代表色的条目。

## HTTP 在线检测（0.5.1）

POST /v1/heartbeat 请求 {session_id}；需原有 Bearer 认证，过期会话返回 409。bind、batch、ack、heartbeat 更新 MC 在线时间。status 的 minecraft_online 在 60 秒 lease 内为 true，超时为 false（单人暂停/服务端卡顿常超过旧的 15 秒窗口）；GET status/health 不延长 lease。heartbeat 不改变 scene revision、目标方块、批次、确认或所有权。

HTTP 连接失败与逻辑会话分开处理：MC 保留在途批次/ACK 并重新请求，暂停时也维持心跳。SU 对所有请求设取消看门狗；场景超时后保留 request_id 与提交内容，不能据本地超时判断核心未接受。Scene computing; retry 的 409 保留待提交请求；真正失配的会话/版本则重新读取状态并生成快照。


## 批次流水线与服务生命周期（0.9.1）

POST /v1/ack-next 接受与 /v1/ack 相同的请求，返回原 ACK 状态字段及 next（下一不可变 batch 或 idle）。确认与取下一批在同一锁内完成。同一 ACK 的重试不会重复累计，下一批在确认前保持不变；修改重试结果仍返回 409。旧 /v1/ack 接口保留。

MC 有待执行批次或待确认结果时不等待固定 250ms；idle 仍间隔轮询，失败保持 2 秒退避。撤销与反向扫描分支每 5 秒发送心跳，不改写其操作提示。

SketchUp 启动核心时传入 --parent-pid；核心检测进程退出或本配对文件已被另一端口/令牌替换后正常退出，清理上传目录。新上传目录含创建进程标记；下次启动只清理超过一天且创建进程已退出的带标记目录，不删除无标记旧目录。0.9.0 及更早核心不具备此退出机制，首次升级应手动退出旧核心一次。
