# 0.2.0 验证记录

日期：2026-09-27。

## 已通过

- Python 3.12.10：23 项 unittest 全部通过，包含真实 loopback HTTP 请求测试。
- 新增真实 SketchUp 导出夹具回归：3 m 立方体生成 26 个表面方块；平移 5 m 产生 52 项增删操作且仅上传一次网格；重叠删除、嵌套变换和全局原点偏移正确。
- SketchUp 26.2.243 / Ruby 3.2.2：专用临时模型中真实 API 网格、12 个三角形、英寸转米、矩阵转置、共享定义、嵌套变换及工具条/HtmlDialog 创建通过。测试使用 abort_operation 撤销临时几何。
- 轴对齐单位立方体、3 m 空心立方体、负坐标、三角形内部覆盖、退化三角形和计算预算。
- 实例变换增量、共享占据删除、重复请求与 ACK、新场景追赶在途批次、冲突抑制、会话/版本错误、无变化零写入、改方块不重算几何。
- 旋转/缩放的增量结果与独立全量重算一致。
- HTTP 认证、拒绝跨源浏览器请求、模拟 SU→Core→模拟 MC 的完整请求/确认链路。
- Java 25 / Minecraft 26.3 / Fabric Loader 0.19.5 / Fabric API 0.161.0+26.3 / Loom 1.18.2：Gradle build 成功，包含 main 和 client 源集。
- `runClient` 日志：SU2MC 0.1.0 被 Fabric 加载，Minecraft 26.3 集成服务端启动，玩家进入单人世界。系统性能计数器相关警告未阻止启动。

## 尚未通过真实应用验收

- 0.2.0 新工具图标、创造模式列表、右键/K 面板布局、原点拾取确认和存档恢复尚未完成实际游戏内验收。0.1.0 启动记录不代表新功能通过。
- 真实 SketchUp→Python→Minecraft 世界写入、删除/撤销及断线重连联合验收仍待完成。
- Java 构建成功不等价于真实世界写入正确；模拟 MC 的 HTTP 测试不等价于 Fabric 世界集成测试。
- 真实 SU 导出测试发生在最后一轮设置面板文案调整之前。真实 SU HTTP 五版本测试已编写（tools/run_bridge_smoke.py 与 tools/sketchup_smoke.rb），但未运行完成，不计作通过。
- 崩溃/存档一致性、区块卸载、百万体素性能及长期持续同步尚未验证。

## 交付物

运行 `tools/package.py` 生成 `dist/su2mc-0.2.0.jar`、`dist/su2mc-0.2.0.rbz`、`dist/su2mc-core-0.2.0.zip`，附使用说明与 SHA-256 校验和。打包前检查 JAR 版本、工具与客户端类、物品模型资源及 SketchUp 扩展版本。

RBZ 结构为顶层 `su2mc.rb` 和 `su2mc/` 目录；未自动安装到 SketchUp。JAR 未复制进用户日常游戏实例。开发客户端使用项目 `mc-mod/run/` 目录。
