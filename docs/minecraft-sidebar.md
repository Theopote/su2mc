# Minecraft 左侧栏（0.9.0 紧凑修订）

面板为 HUD 叠加层，占 GUI 宽度的四分之一，贴在屏幕左侧，背景仅覆盖面板范围，不暂停游戏或模糊整个世界。更新 JAR 即可，RBZ 和核心保持 0.9.0 不变。

- 标题 < 按钮收起到屏幕左侧的 12 GUI 像素窄条，点击 > 展开，保持滚动位置与滑条值。
- 说明改为悬停约 0.4 秒后的提示，包括灰色撤销按钮；实际状态与操作进度仍显示。
- 按 K 打开/关闭，用工具右键空气打开；Esc 关闭面板，避免同一次 Esc 再打开暂停菜单。
- 鼠标在面板范围内时，键盘/鼠标只操作 UI，不操作游戏；滚轮翻页，Tab / Enter 和方向键操作控件。窄窗口或较大的 GUI 比例下内容可滚动，键盘焦点会自动滚入可见区域。
- 鼠标在面板范围外时，键盘和左右键进入原版游戏交互，滚轮切换快捷栏；视角仍按中心准星瞄准，点击不是自由鼠标射线拾取。此时需按住中键拖动才转动视角；中键不再拾取方块。沿用游戏鼠标灵敏度（与 FormaCraft 相同：保持 cursorLocked，仅切换 GLFW 光标模式，在 onCursorPos 消费 delta）。
- UI 内开始的滑条拖动，即使移出面板，也由 UI 持续接收直到释放，不变成攻击/放置。
- 鼠标移入面板会释放游戏按下状态。此前按住的键直到释放都不再发送游戏动作，移出后需重新按键，避免粘住移动/攻击。
- 打开背包、聊天等原版界面或离开世界时关闭侧栏。失去窗口焦点时保留面板并暂停接收游戏输入，游戏不因失焦暂停；关闭时恢复原来的失焦暂停设置。其他原版 Screen 优先。

交互参考 F:/development/formacraft-1.21.10 的 HUD InputRouter 和 MouseMixin 思路，按 Minecraft 26.3 的输入 API 独立实现。26.3 使用 SDL 的按钮/键码，未复制旧 GLFW 编号。布局沿 GUI 缩放坐标计算，在整除时四分之一、其余仅有像素取整误差。

实现文件：SyncPanelOverlay.java 管理生命周期和事件路由；PanelInputState.java 跟踪按下/释放归属；SyncScreen.java 仅作为控件容器，不传给 gui.setScreen；两个客户端 Mixin 拦截鼠标和键盘输入。客户端 Mixin 配置不加载至专用服务器。

开发验证命令（项目根目录）：

```powershell
javac -d .su2mc/panel-input-test mc-mod/src/client/java/com/su2mc/client/PanelInputState.java tools/PanelInputSmoke.java
java -cp .su2mc/panel-input-test PanelInputSmoke
cd mc-mod
.\gradlew.bat runPanelSmoke -I ../tools/panel-smoke/smoke.gradle
.\gradlew.bat runPanelGameTest -I ../tools/panel-smoke/smoke.gradle
```

运行目录分别为 .su2mc/panel-runtime 与 .su2mc/panel-gametest，测试模组不会进入发布 JAR。GameTest 创建独立临时单人世界并按 SDK 测试输入；不读取用户现有世界或连接核心。
