# SU2MC

把 SketchUp 桌面版中的建筑模型，持续同步为 Minecraft Java Edition 中的方块模型。

当前阶段：**0.2.0 开发预览版**。已实现 Python 核心、SketchUp 工具条/面板及 Fabric 游戏内面板和单方块增量接收。已新增手持同步工具、方块拾取原点及设置面板；23 项核心测试、真实 SketchUp 几何导出与 JAR 构建通过；真实 SketchUp→Minecraft 联合验收仍待完成。颜色映射和安装器尚未实现。

先阅读 [安装与使用](docs/quickstart.md)、[验证记录](docs/validation.md) 和 [实际预览协议](docs/protocol-preview.md)。`docs/architecture.md`、`docs/protocol.md` 是长期设计，部分功能尚未实现。

开发版入口：双击根目录 `start-core.cmd`；Minecraft **K** 键打开面板；SketchUp 使用 **SU2MC 工具条**。

## 产品目标

- 首次导入所选模型，之后自动同步移动、旋转、缩放、几何编辑和删除。
- 操作完成后异步同步，允许逐步生成；传输和写入增量，避免重建整个世界。
- 首版使用用户指定的单一完整方块，后续增加 CIELAB 最近色映射。
- Minecraft 端使用 Fabric；本地核心使用 Python 3.12；SketchUp 端使用 Ruby API。
- 首版锁定 SketchUp 2026、Minecraft 26.3、Windows 本机单人世界；先实现一个同步绑定。

## 三端分工

```text
SketchUp / Ruby 扩展
  提取三角网格、实例变换、材质；跟踪变化
             │ 本机 HTTP：场景快照 / 场景增量
             ▼
Python 核心服务
  场景缓存 → 体素化 → 贡献合成 → 方块差分 → 可靠发送
             │ HTTP 轮询：方块批次 / 确认 / 进度（后续可换 WebSocket）
             ▼
Fabric Mod / Minecraft 逻辑服务端
  校验世界与坐标 → 有界队列 → 每 tick 分批修改 → 记录实际结果
```

Minecraft 单人游戏也有逻辑服务端；世界修改必须在该端完成。

## 项目布局

保留已有三个目录。`core-server` 是计算与状态核心，不只是消息转发器。

| 路径 | 责任 |
| --- | --- |
| `core-server/` | Python 服务、几何与体素算法、材质映射、增量状态 |
| `mc-mod/` | Fabric 模组、世界绑定、批次执行与恢复 |
| `su-plugin/` | SketchUp Ruby 扩展，最终打包为 RBZ |
| `docs/architecture.md` | 架构与算法决策 |
| `docs/protocol.md` | 三端通信协议草案 |
| `docs/roadmap.md` | 开发顺序、验收条件、风险与待确认事项 |

后续按需要增加 `protocol/`（JSON Schema 与跨语言样例）、`fixtures/`（小型测试场景）、`packaging/`（安装器），不提前堆放空模块。

## 已检查的环境

2026-09-27 本地检查结果：

- `venv/pyvenv.cfg`：Python 3.12.10；保留现有虚拟环境，不重命名。
- 已构建环境：Minecraft `26.3`、Loader `0.19.5`、Fabric API `0.161.0+26.3`、Loom `1.18.2`、Gradle `9.7.1`、Temurin JDK `25.0.2`。
- `gradlew build` 已通过，开发客户端日志已确认模组加载与集成服务端启动。
- 已补齐客户端入口，删除未使用的模板 mixin 配置及 ExampleMixin。
- 项目已初始化 Git；本机配对文件和构建产物不纳入版本控制。

下一步：安装 0.2.0 RBZ/JAR，完成游戏工具拾取和真实模型移动、删除验收，再优化大型模型与恢复能力。阶段细节见 [开发路线](docs/roadmap.md)。安装器安排在链路稳定后。
