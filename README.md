# SU2MC

把 SketchUp 桌面版中的建筑模型，持续同步为 Minecraft Java Edition 中的方块模型。

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

当前阶段：**0.10.12 开发预览版**（2.3d.1 Wave A：BEGIN 重试、生产路径去 drain、重连 Tick 优先级、检查点 ACK 契约、无门禁读盘、Worker 内编码/压缩）。单次 SketchUp 选中转换上限为 **100 万 contribution cells**（过大请拆成多个组/组件分批同步）；Minecraft 侧仍按批次写入，采用 64 MiB 分段上传、后台体素计算、按区块顺序生成与远处区块按需加载。支持 Minecraft 撤销最近一次实际新增（空气→方块）的模型方块；主动完整同步可补回撤销空位。新增 Minecraft 参考点周围区域反向导入（半径滑动条、隐藏面剔除、贪婪合并）。支持单方块和 CIELAB 材质颜色映射，完整扫描 Minecraft 1.21.10 原版目录 1,166 个方块，并将生成限制为 280 个安全建筑方块。支持按哈希增量上传、定义网格缓存、owned/核心状态恢复、HTTP 在线检测与自动重连。安装器和纹理 UV 采样尚未实现。

先阅读 [反向导入](docs/reverse-import.md)、[安装与使用](docs/quickstart.md)、[验证记录](docs/validation.md) 和 [实际预览协议](docs/protocol-preview.md)。`docs/architecture.md`、`docs/protocol.md` 是长期设计，部分功能尚未实现。

Minecraft 界面现为左侧四分之一宽度的 HUD 面板，鼠标内外分配 UI/游戏操作，面板外按住中键转视角。详见 [侧栏交互](docs/minecraft-sidebar.md)。

开发版入口：SketchUp **SU2MC 工具条 → 启动并连接**；Minecraft 持工具右键方块设置模型参考点，右键空气或 **K** 打开面板。RBZ 已携带核心代码，后台启动仍需要 Python 3.12。

## 产品目标

- 首次导入所选模型，之后可重复提交移动、旋转、缩放和几何编辑后的模型。
- SU2MC 默认采用**非破坏性增量生成**：缩小、删除、移动 SketchUp 模型或切换同步范围，不会自动清理已经生成的建筑。游戏内撤销仅作用于当前记录范围内的生成操作，而非任意历史建筑。
- 操作完成后异步同步，允许逐步生成；只写自己的 acknowledged→desired 差异，并仅覆盖空气或本绑定尚未被玩家改动的方块。
- 可使用指定的单一方块，或按 SU 材质的 RGB 在 CIELAB 中匹配最近方块。
- Minecraft 端使用 Fabric；本地核心使用 Python 3.12；SketchUp 端使用 Ruby API。
- 首版锁定 SketchUp 2026、Minecraft 1.21.10、Windows 本机单人世界；先实现一个同步绑定。
- Minecraft 1.21.10 是当前兼容基线，用于保持现有玩家链路；计划在 1.21.10 稳定后回归 26.3，`minecraft-26.3` 分支作为未来升级路线的安全基线。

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
- 已构建环境：Minecraft `1.21.10`、Loader `0.19.5`、Fabric API `0.138.4+1.21.10`、Loom `1.18-SNAPSHOT`、Gradle `9.8.0`、Temurin JDK `25`。
- `gradlew build` 已通过，开发客户端日志已确认模组加载与集成服务端启动。
- 已补齐客户端入口，删除未使用的模板 mixin 配置及 ExampleMixin。
- 项目已初始化 Git；本机配对文件和构建产物不纳入版本控制。

下一步：安装 0.10.12 RBZ/JAR（JAR+RBZ 必须同版本）；验证 G01–G06。阶段细节见 [phase23d1-persistence-finale](docs/phase23d1-persistence-finale.md)、[phase23c3-wrapup](docs/phase23c3-wrapup.md) 与 [开发路线](docs/roadmap.md)。
