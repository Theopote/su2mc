# SU2MC — E28 Live Acceptance Record

**Status:** NOT RUN（清单已就绪，等待实机填写）  
**Baseline version:** 0.10.58  
**Git SHA:** `27704160f1ca780e8b6ab781311a61cedb2ffaae`  
**Freeze held:** G64 / Prefetch 2 / Max Tickets 3 / 2 ms；WAL / Ownership / Undo Stamp / 玩家保护 / 非破坏性建造。  
**规则：** 未实际执行的项目必须保持 **NOT RUN**。禁止用 CI / 单元测试冒充三端实机 PASS。

## Environment

| Component | Version / identity | Notes |
|-----------|-------------------|-------|
| Git SHA | `27704160f1ca780e8b6ab781311a61cedb2ffaae` | 填写测试时若检出不同提交请改此行 |
| Core | 0.10.58 | |
| SketchUp plugin | 0.10.58 | SketchUp 版本：_(fill)_ |
| Minecraft mod | 0.10.58 | MC / Fabric Loader / API：_(fill)_ |
| Python | _(fill)_ | 建议 3.12 |
| Test model | _(fill path / name)_ | 建议先用简单立方体 |
| Minecraft save | _(fill)_ | 独立测试世界 |
| Host OS | _(fill)_ | |
| Artifacts | `dist/su2mc-0.10.58.{jar,rbz}` + optional core zip | `package.py` + `check_package.py` |

## E28-A · 基础同步

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 三端启动与连接 | Core + SketchUp + Minecraft 已连接 | | NOT RUN | |
| 单立方体生成 | 方块出现一次 | | NOT RUN | |
| 多个独立组同步 | 各组正确生成 | | NOT RUN | |
| 仅同步选择对象 | 仅选中范围生成 | | NOT RUN | |
| 重复同步不重复施工 | 已收敛格不再重复写入 | | NOT RUN | |

## E28-B · 增量与几何

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 组件移动 | 新位置生成；旧建筑非破坏保留 | | NOT RUN | |
| 组件旋转 | 朝向正确 | | NOT RUN | |
| 非均匀缩放 | 缩放正确 | | NOT RUN | |
| 材质修改 | 已管理且未玩家改动的格可改色 | | NOT RUN | |
| 新增和删除组件 | 新增生成；删除不自动拆楼 | | NOT RUN | |
| 嵌套组件编辑 | 嵌套增量生效 | | NOT RUN | |
| 镜像组件与编辑上下文 | 变换与编辑路径正确 | | NOT RUN | |

## E28-C · 生命周期

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 自动同步连续编辑 | Pending 排空 | | NOT RUN | |
| 暂停与恢复 | 恢复不丢待同步 | | NOT RUN | |
| 计算中取消并重新同步 | 取消干净；重试成功 | | NOT RUN | |
| 文档 A → B → A | 会话 / 场景归属正确 | | NOT RUN | |
| Core 重启后恢复 | 重绑 + 再同步成功 | | NOT RUN | |
| Minecraft 退出存档后重进 | 可继续施工 | | NOT RUN | |

## E28-D · 所有权与撤销

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 玩家修改方块保护 | 玩家改动不被覆盖 | | NOT RUN | |
| 非破坏性建造 | 缩小/删选区不自动拆除 | | NOT RUN | |
| 普通 Undo | 仅清撤销窗口内新增格 | | NOT RUN | |
| 大型分段 Undo | 分段上传 + COMMIT 可达 | | NOT RUN | |
| 自动同步不恢复已撤销方块 | 撤销格保持空 | | NOT RUN | |
| 手动同步补回撤销空位 | 主动同步可补回 | | NOT RUN | |

## E28-E · 反向导入

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 普通方块模型反向导入 | 生成独立组 | | NOT RUN | |
| 材质颜色还原 | RGB 近似符合预期 | | NOT RUN | |
| 导入模型可整次撤销 | SketchUp 一次撤销清除 | | NOT RUN | |
| 重复请求不重复创建组 | 网络重试不叠组 | | NOT RUN | |

## E28-F · 性能与稳定性

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| 一万方块模型 | 可完成；记录耗时/内存 | | NOT RUN | |
| 十万方块模型 | 可完成；记录耗时/内存 | | NOT RUN | |
| 连续运行 30～60 分钟 | 无崩溃；内存无明显泄漏 | | NOT RUN | |
| 远距离区块加载 | 按需加载；可继续施工 | | NOT RUN | |
| UI 响应及内存占用 | 面板可用；记录峰值 | | NOT RUN | |

## E28-G · 故障恢复

| Step | Expected | Actual | Result | Log / notes |
|------|----------|--------|--------|-------------|
| Core 施工中异常退出 | 重启后可恢复/重同步 | | NOT RUN | |
| Minecraft 异常退出 | 重进后可恢复 | | NOT RUN | |
| 大型 Undo COMMIT 重试 | 保留 request_id / COMMIT | | NOT RUN | |
| 连续 Checkpoint 失败恢复 | 保留首次 ready_before（R01） | | NOT RUN | |
| 重新绑定失败后的恢复 | Recovery Required；无旧 Undo 授权（R02） | | NOT RUN | |
| 不提交新场景恢复原有施工队列 | 故障前未完成队列可继续派发 | | NOT RUN | |

## Summary

| Gate | Result |
|------|--------|
| E28-A 基础同步 | NOT RUN |
| E28-B 增量与几何 | NOT RUN |
| E28-C 生命周期 | NOT RUN |
| E28-D 所有权与撤销 | NOT RUN |
| E28-E 反向导入 | NOT RUN |
| E28-F 性能与稳定性 | NOT RUN |
| E28-G 故障恢复 | NOT RUN |
| Release candidate | 阻塞至实机相关项 PASS |

## Exceptions observed

_(none yet — 实机过程中在此记录异常、日志路径与复现步骤)_
