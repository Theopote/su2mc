# 0.1.0 验证记录

日期：2026-09-27。

## 已通过

- Python 3.12.10：20 项 unittest 全部通过，包含真实 loopback HTTP 请求测试。
- 轴对齐单位立方体、3 m 空心立方体、负坐标、三角形内部覆盖、退化三角形和计算预算。
- 实例变换增量、共享占据删除、重复请求与 ACK、新场景追赶在途批次、冲突抑制、会话/版本错误、无变化零写入、改方块不重算几何。
- 旋转/缩放的增量结果与独立全量重算一致。
- HTTP 认证、拒绝跨源浏览器请求、模拟 SU→Core→模拟 MC 的完整请求/确认链路。
- Java 25 / Minecraft 26.3 / Fabric Loader 0.19.5 / Fabric API 0.161.0+26.3 / Loom 1.18.2：Gradle build 成功，包含 main 和 client 源集。
- `runClient` 日志：SU2MC 0.1.0 被 Fabric 加载，Minecraft 26.3 集成服务端启动，玩家进入单人世界。系统性能计数器相关警告未阻止启动。

## 尚未通过真实应用验收

- 在本机检测到 `D:\Program Files\Sketchup2026` 的支持文件，但检测到的目录中不存在 SketchUp.exe，启动尝试返回找不到文件，无法运行真实 Ruby API、工具条、HtmlDialog 和模型导出测试。没有安装其他 SketchUp 副本，也没有修改应用安装目录。
- 桌面操作被用户通过物理 Escape 停止，随后停止全部桌面控制。因此未验证 Minecraft K 键面板视觉布局/交互、真实世界批次写入和三端联合同步。
- Java 构建成功不等价于真实世界写入正确；模拟 MC 的 HTTP 测试不等价于 Fabric 世界集成测试。
- SketchUp Ruby 源码未由真实 Ruby 运行时执行；需要按 quickstart 在 SketchUp 2026 中完成加载及模型操作验收。
- 崩溃/存档一致性、区块卸载、百万体素性能及长期持续同步尚未验证。

## 交付物

运行 `tools/package.py` 生成 `dist/su2mc-0.1.0.jar`、`dist/su2mc-0.1.0.rbz`、`dist/su2mc-core-0.1.0.zip`，附使用说明与 SHA-256 校验和。

RBZ 结构为顶层 `su2mc.rb` 和 `su2mc/` 目录；未自动安装到 SketchUp。JAR 未复制进用户日常游戏实例。开发客户端使用项目 `mc-mod/run/` 目录。
