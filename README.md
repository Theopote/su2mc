# SU2MC

把 SketchUp 桌面版中的建筑模型，持续同步为 Minecraft Java Edition 中的方块模型。

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

**当前版本：0.10.74** · [Release](https://github.com/Theopote/su2mc/releases/tag/v0.10.74)  
E30 主体架构治理已冻结。0.10.74 继续止血假死：Core 同模型 no-op 不再要求 inflight 为空、周期 checkpoint 锁外写盘、scene 不再每次全量 promote_bak，并将批次/WAL/tick 预算回退冻结值（512 / 64 / 2ms）；当前工作重点仍是 [E28 实机联动验收](docs/phase23e-e28-live-acceptance.md)。

先阅读：[安装与使用](docs/quickstart.md) · [反向导入](docs/reverse-import.md) · [侧栏交互](docs/minecraft-sidebar.md) · [颜色映射](docs/color-mapping.md)

`docs/architecture.md`、`docs/protocol.md` 是长期设计参考；阶段验收与开发记录在 `docs/phase23e-*.md` 与 [validation.md](docs/validation.md)。

## 当前能力（摘要）

- SketchUp ↔ 本地 Python Core ↔ Minecraft Fabric 三端本机同步。
- **非破坏性增量**：缩小、删除、移动模型或切换同步范围，不会自动拆除已生成建筑；清理请用游戏内撤销。
- **所有权与玩家保护**：只写入空气，或仍与 SU2MC 记录一致的已管理方块（可改色）；玩家改过的方块与地形不会被覆盖。
- **撤销**：可撤销最近一次有效生成窗口内的方块；自动同步不会自动补回已撤销格；主动「立即同步 / 同步所选」可补回。
- **材质**：单色输出或 CIELAB 材质颜色映射（Minecraft 1.21.10 目录扫描；安全建筑候选约 277 种）。
- **反向导入**：参考点周围区域导入为 SketchUp 组（见反向导入文档）。
- 施工参数冻结：WAL Group **64** / Prefetch **2** / Max Tickets **3** / 每 tick 世界修改软预算 **2 ms**；Core 每批最多 **512** 操作。

## 环境基线

| 组件 | 版本 |
| --- | --- |
| SketchUp | 2026（Windows） |
| Minecraft Java | 1.21.10 + Fabric Loader / Fabric API |
| Java | 25（模组构建与运行） |
| Python | 3.12（RBZ 后台启动 Core；需本机可用） |

开发版入口：SketchUp **SU2MC 工具条 → 启动并连接**；Minecraft 持同步工具右键方块设参考点，右键空气或 **K** 打开面板。

## 安装包（同版本三件套）

在仓库根目录构建后打包：

```powershell
cd mc-mod
.\gradlew.bat build
cd ..
venv\Scripts\python.exe tools\package.py
venv\Scripts\python.exe tools\check_package.py
```

`dist/` 生成：

| 文件 | 用途 |
| --- | --- |
| `su2mc-0.10.74.jar` | Minecraft 模组 |
| `su2mc-0.10.74.rbz` | SketchUp 扩展（内含 Core） |
| `su2mc-core-0.10.74.zip` | 独立 Core 诊断包 |

日常使用安装 **JAR + RBZ**（必须同版本）。详见 [quickstart](docs/quickstart.md)。

## 三端分工

```text
SketchUp / Ruby 扩展
  提取三角网格、实例变换、材质；跟踪变化
             │ 本机 HTTP：场景快照 / 增量
             ▼
Python 核心服务
  场景缓存 → 体素化 → 贡献合成 → 方块差分 → 可靠发送
             │ HTTP：批次 / 确认 / 进度
             ▼
Fabric Mod / Minecraft 逻辑服务端
  校验世界与坐标 → 有界队列 → 按 tick 预算修改 → 记录结果
```

## 项目布局

| 路径 | 责任 |
| --- | --- |
| `core-server/` | Python 服务、几何与体素、材质映射、持久化 |
| `mc-mod/` | Fabric 模组、世界绑定、批次与撤销 |
| `su-plugin/` | SketchUp Ruby 扩展（打包为 RBZ） |
| `docs/` | 用户说明、协议与阶段验收 |
| `tools/` | 打包、Ruby / GameTest 验收脚本 |

## 开发状态

- **E29** 性能基线已冻结（见 `docs/phase23e-e29-performance-baseline.md`）。
- **E30** A–D 及后续连接/恢复补丁（至 0.10.70）代码治理已收尾。
- **E28** 真实三端联动：**NOT RUN**（验收清单见上）。
- 安装器与纹理 UV 逐像素采样尚未提供。
