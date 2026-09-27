# 0.2.0 实际预览协议

本文件描述已实现接口。`protocol.md` 为后续完整方案，不是本次预览版的准确接口表。

全部请求需 `Authorization: Bearer <token>`。服务仅绑定 loopback；拒绝带 Origin 的浏览器请求，不开放 CORS。JSON UTF-8，单请求上限 8 MiB，不支持分片、压缩或 chunked request。

| 方法与路径 | 行为 |
| --- | --- |
| GET /v1/health | 返回状态（也需要认证） |
| GET /v1/status | 返回当前世界绑定、场景 revision、目标/已管理/待应用/冲突计数 |
| POST /v1/bind | MC 提交 session_id、world_id、dimension、anchor、owned 列表 |
| POST /v1/scene | SU 提交场景增量或 replace 快照 |
| GET /v1/batch?session=… | MC 每约 250 ms 拉取最多 512 项操作；只有一个在途批次 |
| POST /v1/ack | MC 执行完批次后提交每项 ok/conflict；收到确认才拉取下一批 |

`/v1/scene` 字段：`session_id`、`request_id`、`base_revision`、`replace`、`meshes`、`instances`、`deleted`、`scale`、`origin`、`block`。

- meshes 是 mesh_id → {vertices, triangles} 字典；米制局部坐标，三角形 0 起始索引。
- instances 是 instance_id → {mesh_id, transform} 字典；row-major 4×4，米制平移，作用于列向量。
- deleted 是待移除 instance_id 列表。replace 为 true 时替换场景，在完整计算校验成功后才提交。
- scale 是方块/米；origin 为固定 SU 米制原点；block 为许可的完整建筑方块 ID。
- 0.2.0 SU 插件固定 origin=[0,0,0]，MC anchor 由工具拾取确认。映射为 anchor + scale × [SU.x, SU.z, -SU.y]，不按包围盒重新居中。
- 最近一次 request_id 的相同内容重传幂等；内容不同或 base_revision 失配返回 409。

批次结构为 `{type:"batch", batch_id, sequence, session_id, revision, operations}`。每项是 `{op:"set", pos:[x,y,z], block:"minecraft:white_concrete"}` 或 `{op:"release", pos:[x,y,z]}`。空队列返回 `{type:"idle", …status}`。

ACK 为 `{session_id, batch_id, results:["ok","conflict",…]}`，每项按操作下标对应。MC 保留已执行 ACK，网络失败只重试确认，不再次执行世界修改。Core 在 ACK 前保持批次不可变。新场景计算与在途批次并存，ACK 后从实际应用状态追赶最新目标。

冲突位置不自动热循环重试，新场景提交会清除冲突抑制并再尝试。MC 正常断网保留批次；核心重启导致会话失效，游戏端提示重新连接，然后 SU 提交完整选定场景。Core 当前为内存状态，不具备 SQLite 持久恢复。

MC 按 tick 最多执行 256 项操作且预算约 2 ms，不包含批次日志文件 I/O 耗时。操作和区块保存都不具备全批原子性。MC 当前没有多在途序列窗口；sequence 用于诊断，幂等依赖 batch_id 和保留 ACK。
