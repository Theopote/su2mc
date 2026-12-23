# SU2MC 安装与使用（0.10.77）

面向当前生产行为的用户说明。历史阶段记录见 `docs/phase23e-*.md` 与 [validation.md](validation.md)，不必按旧版 changelog 操作。

**目标环境：** SketchUp 2026 · Minecraft Java 1.21.10 / Fabric · Windows 单人世界 · Python 3.12 · 模组侧 Java 25。

---

## 1. 安装与升级

1. 将 `su2mc-0.10.77.jar` 放入 Minecraft 实例的 `mods` 文件夹，移走旧版 SU2MC JAR。需要匹配的 Fabric Loader、Fabric API 与 Java 25。
2. 在 SketchUp 扩展管理器安装 `su2mc-0.10.77.rbz`，更新后重启 SketchUp。RBZ 已携带 Python Core，正常使用不必解压 Core ZIP。
3. **JAR 与 RBZ 必须同为 0.10.77**。版本不一致会导致配对端口反复切换、无法稳定连接。
4. 在 SU2MC 工具条点击「启动并连接」（或设置面板中的同名按钮）。已有兼容服务时直接检查连接；未运行时后台启动 Core。
5. Minecraft 创造模式「工具与实用物品」取得 SU2MC 同步工具（或 `/give @s su2mc:sync_tool`）。手持工具右键方块设**模型参考点**，自动尝试连接。右键空气 / 实体或按 **K** 打开面板。

也可以先游戏设点、再在 SketchUp 启动服务。参考点随世界保存。服务后台运行；关闭设置面板不会停止同步。

**仅创造模式：** 生存模式会关闭面板、参考点操作与世界写入；切回创造后再用。

升级时同时替换 JAR 与 RBZ，然后重启 Minecraft 与 SketchUp。「启动并连接」若发现旧 Core，会在空闲端口启动新服务并更新配对文件；Minecraft 会在完成在途批次后跟随新配对。

从源码打包（测试人员）：

```powershell
cd mc-mod
.\gradlew.bat build
cd ..
venv\Scripts\python.exe tools\package.py
venv\Scripts\python.exe tools\check_package.py
```

产物在 `dist/`：`su2mc-0.10.77.jar`、`su2mc-0.10.77.rbz`、`su2mc-core-0.10.77.zip`。

---

## 2. 模型参考点

游戏参考点对应 SketchUp 模型全局原点 `(0,0,0)`，保留模型相对原点的位置，不按包围盒居中。

轴映射：SU +X → MC +X，SU +Z → MC +Y，SU +Y → MC −Z。MC 整数坐标为方块网格角点。

- 默认记录右键方块本身的坐标；面板可切「下次拾取：上方一格」。
- 可在 X/Y/Z 输入整数后点「应用坐标」；可「锁定参考点」防止误改。
- 参考方块不会被删除；模型与参考块或地形重叠时跳过该格。
- 生成完成后可解锁并改点；旧建筑保留。重复点同一参考点不会无意义重绑场景。

---

## 3. 日常同步

SketchUp 默认同步**整个模型**。打开**自动同步**可跟随建模（含组内编辑、散面、新建对象）。若只要部分模型：选中顶层组/组件 →「同步所选组 / 组件」。范围下拉可切回整个模型。

| 操作 | 行为 |
| --- | --- |
| 立即同步 / 同步所选 | 提交当前范围的场景；网络失败重试保留原 `request_id` |
| 自动同步 | 编辑停稳后提交；与手动同步同一套非破坏规则 |
| 取消并重来 | 停止本机提取/上传与 Core 计算；不清空世界已有方块 |
| 暂停 / 继续生成 | 控制 Minecraft 侧放置队列 |

比例、输出方块 / 材质模式保存在 SketchUp 首选项。主界面显示连接、参考点、同步与进度；高级设置折叠收纳 Python 路径与诊断说明。

### 非破坏性与增量（当前规则）

- **不会**因缩小、删除、移动模型或切换选区而自动拆除 Minecraft 中已生成建筑。
- Core 对「仍需施工」的格子下发 SET：目标与当前所有权记录不同时才会派发（含材质改色）。
- SketchUp 侧使用定义网格缓存与哈希：未改几何的实例可复用上传；局部编辑只使相关定义失效。
- 「孤儿」方块（世界里仍在、当前目标已不含）保留在所有权中，计入统计；清理请用游戏内撤销，而不是期望自动 release。

### 写入与玩家保护

Minecraft 侧仅在下列情况写入：

1. 目标格为**空气**；或
2. 目标格为 SU2MC **已管理**方块，且现场 BlockState 仍与记录一致（无方块实体）——此时可**改色 / 换材**。

玩家手动改过的方块、无关地形、容器等带方块实体的位置：**跳过或记为冲突**，不会覆盖。

### 撤销

游戏面板「撤销上次导入」：只处理当前撤销窗口内、由 SU2MC 实际新增（空气→方块）的格子。玩家改过的格、原有地形保留。

- **自动同步不会**把已撤销格自动填回。
- **主动**「立即同步 / 同步所选」可清空撤销抑制并补回空位（需用户确认场景）。
- 大型 Undo 可分段上传；COMMIT 失败时保留同一请求身份重试（见 E28-G）。
- 撤销不会改 SketchUp 原模型；无重做按钮。

### 材质颜色映射

设置面板将「输出模式」改为「材质颜色映射」，选择安全建筑候选类别后同步。未着色面使用单色回退方块。纹理取平均色；透明度与逐像素 UV 不参与。详见 [颜色映射](color-mapping.md)。

### 反向导入

K 面板设置导出半径，点「导入到 SketchUp」。保持 Core 连接并退出组编辑。按比例还原为独立组，可整次撤销；主动导入每次新建组。详见 [反向导入](reverse-import.md)。

### 施工预算（冻结）

| 参数 | 当前值 |
| --- | ---: |
| Core 每批操作上限 | 512 |
| Minecraft WAL 分组 | 64 |
| 每 tick 世界修改软预算 | 2 ms |
| 区块 Prefetch | 2 |
| Max Tickets | 3 |

远处区块按需加载并释放。超出维度可建筑高度的体素在 Core 裁剪。单次选中仍有累计贡献 / 体素工作量保护（过大请拆组分批）。上传分段与体积上限见状态栏进度。

---

## 4. 连接、日志与排障

两端共用 `%USERPROFILE%\.su2mc\connection.json`。正常使用不必改路径；「启动并连接」会恢复默认配对文件。

| 位置 | 内容 |
| --- | --- |
| `%USERPROFILE%\.su2mc\core.log` | Core 滚动日志 |
| `%USERPROFILE%\.su2mc\connection.json` | 端口与 token（勿把 token 贴到公开处） |
| Minecraft 日志 | 所选端口、配对路径、请求失败原因（不含 token） |
| 世界目录 `su2mc-*.jsonl` / 检查点 | 批次与撤销持久化；备份世界请一并保留 |

后台启动顺序：已保存 Python 路径 → 开发 venv → 常见 Python 3.12 → `pyw.exe -3.12`。找不到时在高级设置中指定 `pythonw.exe`。本版仍需要本机 Python 3.12，尚无独立 EXE 运行时。

| 现象 | 处理 |
| --- | --- |
| 服务已启动但游戏未绑定 | 单人创造世界持工具右键方块设点 |
| 没有模型 / 无上传 | 选组或切「整个模型」；散面先成组；退出组内编辑后再同步 |
| Python 启动失败 | 指定 Python 3.12 的 `pythonw.exe`；查看 `core.log` |
| 连不上 / 反复换端口 | 确认 JAR 与 RBZ 同为 0.10.77；只保留一个 Core |
| 端口被占用 | 可用 `start-core.cmd --port …`；两端读配对文件中的新端口 |
| Recovery Required / 恢复门禁 | 按面板提示重新绑定并同步选择；勿并行多开 Core |
| 旧核心残留 | 升级后由新 RBZ 拉起新服务；不要结束无关 Python 进程 |

Core ZIP、`start-core.cmd`、`check-connection.cmd` 仅作诊断；日常流程不需要。

---

## 5. 面板与侧栏

K 打开/关闭左侧约四分之一宽面板。面板内鼠标归 UI，外部归游戏；按住中键拖动才转视角。内容过长时在面板内滚轮。Esc 关闭。背包/聊天等原版界面优先。收起为左侧窄条后仍可操作其他程序。详见 [侧栏交互](minecraft-sidebar.md)。

---

## 6. 开发者快速验证

```powershell
# Core
$env:PYTHONPATH = "core-server\src"
venv\Scripts\python.exe -m unittest discover -s core-server\tests -v

# Minecraft 模组
cd mc-mod
.\gradlew.bat --no-daemon build

# 打包一致性
cd ..
venv\Scripts\python.exe tools\package.py
venv\Scripts\python.exe tools\check_package.py
```

实机清单与记录模板：[E28 实机验收](phase23e-e28-live-acceptance.md)。未实际跑过的条目必须保持 **NOT RUN**。
