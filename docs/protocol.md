# 0.8.0 正向大模型

> 注意：本文件为长期设计方案草案，**当前已实现的 HTTP 接口请以 [`protocol-preview.md`](protocol-preview.md) 为准**。

SU 使用 POST /v1/scene/part {session_id,request_id,index,text} 按顺序上传 UTF-8 JSON 文本的字符串分段，同序号相同内容可重试，差异内容拒绝。POST /v1/scene/commit {session_id,request_id,parts} 幂等提交后台任务；GET /v1/status 的 scene_job 返回 computing/complete/failed 和错误信息。上传临时文件随核心生命周期管理；重启需重新上传。旧 /v1/scene 同步接口保留供诊断，小请求单包限 8 MiB，不能把这个单包限制当作场景总量限制。

移除正向预览总量与 ±256 格门槛。合法性与世界坐标检查保留，分帧、批次上限保留。正向按区块排序且每批最多 512 操作，ACK/幂等/补空气策略不变。反向半径 64 与网格复杂度限制本次保持不变。

---

# 0.7.0 实际协议变化

以下历史协议草案中的增量删除/所有权替换规则已被替代。当前实现使用 server.py 的 /v1/scene、/v1/batch、/v1/ack。

每个新 scene 请求重新排入完整 desired 位置，只有 set 操作，没有 release。相同 request_id 重试幂等；不同 request_id 即使内容不变，也重新提交。MC 仅允许空气位置写入，ACK 分为 ok（放置）、skipped（非空气）和 conflict（位置不可用/放置失败）。跨版本须同时更新 SU、核心与 MC。

反向 POST /v1/reverse 支持 radius 1–64、palette:[{block,opaque}]、runs:[[start,length,palette_index]]。线性索引 x 最快、y 次之、z 最慢，从 (-radius,-radius,-radius) 开始；空气不编码，游程按起点排序且不得重叠。老 blocks 格式仍支持。新 job_id 产生新导入组，原 job_id 重试不重复导入。

---

# 通信协议 v0.1 草案

这是长期实现约定草案。接口稳定后补 JSON Schema 和 Ruby/Python/Java 共用样例测试。

0.1.0 已实现一个更小的 HTTP 预览协议，详见 [实际预览协议](protocol-preview.md)。本文所列 REST 路径与 WebSocket 不适用于当前预览版。

## 1. 连接

核心服务仅监听 `127.0.0.1`；建议默认端口 `28761`，可配置，启动时报告占用错误，不自动连接未知服务。

- SU → Core：HTTP JSON，携带 `Authorization: Bearer <token>`。
- MC → Core：JDK WebSocket 客户端主动连接 `/v1/minecraft`，握手携带 token。
- `GET /v1/health`：协议版本和服务状态，不泄露模型内容。
- `POST /v1/bindings`：建立模型与世界/维度/锚点绑定；绑定须已获游戏端选定。
- `POST /v1/bindings/{id}/scene-deltas`：提交场景增量。
- `POST /v1/bindings/{id}/snapshots`：分段上传初次场景或恢复快照。
- `GET /v1/bindings/{id}/status`：导出/计算/排队/实际应用进度与冲突。

压缩、二进制帧和多在途批次放到后续能力协商。初期用有大小上限的 JSON，超限拆包；不一次构造整个建筑的方块 JSON。

## 2. 公共约定

身份字符串不使用可变对象名。每个绑定具有 `epoch`，重新绑定/重置坐标配置创建新 epoch；旧会话消息全部拒绝。`protocol_version` 主版本不兼容时拒绝连接。

场景 revision、目标 revision、MC batch sequence 是三种不同序号。场景已经接收，不表示已经体素化；已经体素化，不表示已经写入世界。

- 位置：网格 float64 米，方块有符号整数坐标。
- 矩阵：row-major 16 个数，列向量；平移列为元素 3、7、11。
- 三角形索引：0 起始；非有限数、越界索引、超范围矩阵直接拒绝。
- block state：`{"id":"minecraft:white_concrete","properties":{}}`。
- MC 校验 block registry、properties、维度、高度、边界和绑定授权范围。
- 默认草案上限：每条 JSON 4 MiB、每批 4,096 方块操作、每绑定一个在途 MC 批次；数值须在基准测试后调整。

## 3. SU 场景变化

增量信封示意（矩阵平移 1 米）：

```json
{
  "protocol_version": 1,
  "binding_id": "binding-demo",
  "epoch": "epoch-demo",
  "source_session_id": "source-demo",
  "request_id": "request-12",
  "base_scene_revision": 11,
  "scene_revision": 12,
  "operations": [
    {
      "op": "instance_upsert",
      "instance_id": "root-17/instance-42",
      "mesh_id": "mesh-8",
      "mesh_revision": 3,
      "world_transform": [1,0,0,1,0,1,0,0,0,0,1,0,0,0,0,1]
    }
  ]
}
```

完整操作集合：`mesh_upsert`、`instance_upsert`、`instance_delete`、`material_upsert`。`mesh_upsert` 带顶点、三角索引和面材质引用；instance_upsert 为实例完整新记录，材质覆盖字段省略表示无覆盖。实例可复用已缓存网格。资源删除由无引用回收处理，避免删除仍被实例使用的网格。

一个 revision 的变更需要先验证引用完整性，再原子更新 Core 场景缓存。网格分片必须在组装完成、校验成功后才能被实例引用。

同一个 request_id + 相同内容重复提交返回原结果；同 ID 内容不同拒绝。base_revision 不匹配返回 409 与当前 revision，不猜测合并。客户端保留未确认请求，确认后再推进基线。

快照使用 `snapshot_id`、`part_index`、`part_count`、内容摘要和显式 commit。所有分片到齐后才替换场景，不能因为中途断线把尚未收到的实例视为删除。快照只用于首次导入、失去同步基线或明确重新同步，不是每次编辑的默认路径。

## 4. MC 会话与批次

MC hello 带 `world_id`、`dimension_id`、`binding_id`、`epoch`、实际 MC 版本、最后确认序号、恢复状态和能力上限。只有匹配绑定才能接收写入。

批次示意：

```json
{
  "protocol_version": 1,
  "type": "block_batch",
  "binding_id": "binding-demo",
  "epoch": "epoch-demo",
  "world_id": "world-demo",
  "dimension_id": "minecraft:overworld",
  "batch_id": "batch-7",
  "sequence": 7,
  "target_revision": 12,
  "operations": [
    {"op":"set","pos":[10,80,-3],"state":{"id":"minecraft:white_concrete","properties":{}}},
    {"op":"release","pos":[9,80,-3]}
  ]
}
```

`set` 须通过所有权和当前世界状态检查；`release` 表示撤销本绑定对该位置的最终占据，由 MC 按恢复策略处理，不能无条件 set air。Core 只在所有模型贡献消失后发送 release。

MC 先返回 accepted（通过校验并进入有界队列），执行完成再返回 result（实际修改/已满足/冲突/失败）。只有 result 推进 Core 的已应用状态。每项结果必须可关联其操作索引，冲突附实际 state。正常成功项可压缩为索引范围，不能只返回一个总成功数。

世界未加载、维度不匹配、epoch 不匹配、方块无效等在执行前拒绝；批次中途暂停/故障则记录已完成部分并报告，不能伪装全批失败后无条件从头覆盖。

## 5. 幂等、背压和恢复

- batch_id 与 sequence 唯一对应不可变内容；同 ID 不同摘要拒绝。
- 同 epoch 的 sequence 连续执行。重复已完成批次返回原结果；序号缺口要求重传，不跳过。
- 队列满返回 busy/retry_after，Core 保持状态并退避；不得持续向游戏积压无限数据。
- 断线暂停派发，重连先对账再重放；token 错误不无限快速重试。
- 已派发批次不可直接丢弃。新模型版本到达时先完成或核实当前批次，再从实际状态计算到最新目标的差分。
- 取消同步默认停止后续派发，已执行部分保留；若要恢复此前版本，生成显式补偿差分。
- 冷启动/崩溃恢复要核对世界实际状态，尤其是最后确认但区块尚未保存的修改。对账失败时仅核对绑定管理区域，不能清空世界。

完成一个目标 revision 的定义：该目标的所有批次得到结果，后续差分为空且无未解决冲突；有冲突时显示“完成但存在冲突”，不能展示完全同步。

## 6. 必测协议情形

重复场景请求、重复方块批次、ACK 丢失、断线重连、进程在半批执行时崩溃、旧 epoch 延迟到达、世界切换、无效方块、过大消息、队列满、快照分片缺失、用户改动生成方块、A/B 重叠后删除 A。
