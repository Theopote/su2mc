# v0.5.0 外部建议核查与 0.5.1 采纳结果

| 建议 | 当前事实与判断 | 处理 |
| --- | --- | --- |
| Observer 直接全量提取发送 | 原实现 Observer 只记录变化，0.35s 防抖，Fiber 导出和原生异步 HTTP；没有在观察者中发模型。仍存在每次全量提网格和按面数让出的问题 | 新增定义缓存、哈希缓存和约 4ms 时间片；局部几何失效，材料改色复用几何 |
| 固定 0.8s 防抖 | 防抖方向合理，但已有 0.35s，直接改 0.8s 会增加反馈延迟，不能解决单面耗时 | 保留现有间隔，加固耗时切片 |
| 把哈希写进组/组件属性 | 传输现按网格/颜色/实例哈希增量，但 SketchUp 为检测变化仍会让出式提取当前场景；属性会修改用户模型并增加持久状态 | 用本机内存定义 ID 缓存，不写模型属性 |
| 一个 tick 放置上万方块 | 已最多 256 项且约 2ms，单在途批次最多 512 项，并保留确认及所有权 | 保留现有有界队列，不替换为没有确认语义的简单 ConcurrentLinkedQueue；单次联动及日志 I/O 仍可能超过软预算 |
| 坐标不统一 | 已英寸→米(0.0254)，米制网格和矩阵平移，MC anchor + scale×[SU.x,SU.z,-SU.y]；组内坐标烘焙已有修正 | 保留并回归测试；MC 是方块网格，并非 API 强制米制 |
| 当前采用 RGB 欧氏距离 | 事实错误，当前是 sRGB/D65→CIELAB ΔE76，1,279 个候选和 RGB 匹配缓存 | 保留用户原定方案；OKLab/ΔE2000 可后续以视觉样例、染色准确度和耗时对比做可选模式，不直接宣称一定大幅改善 |
| WebSocket 死连接，PING/PONG | 事实错误，当前用 HTTP 请求/轮询。在线状态可能陈旧、SU 空闲不探测、场景请求缺少看门狗属实 | 新增 HTTP heartbeat、在线 lease、SU 空闲检测、所有请求超时取消，MC 可达状态与逻辑会话分离，保留批次重试 |
| Selection Sync 与 Anchor Marker | 已支持所选组/组件范围及工具右键方块设 SU 全局原点对应参考点 | 保留；选择集为绑定对象集合，不随每次临时点选自动切换，避免误删已同步场景 |
| 跨平台体验 | 当前目标明确为 Windows 单人世界；service.rb 仍有 Windows 专用路径与启动参数 | 不把未经测试的 macOS/其他平台标为支持，安装器另行开发 |

定义缓存按父定义 persistent_id 建键；Entities 包装对象不作为 Hash 键，以便不同 API 路径和观察者指向同一缓存。材料 RGB 变化采用 epoch 延迟重取三角形颜色，不调用 Face#mesh。撤销/重做、编辑路径、标签与文件夹变动保守失效；层级遍历和少数原生调用仍无法切片。

观察者与对象关系依据 [Entities.parent](https://ruby.sketchup.com/Sketchup/Entities.html#parent-instance_method)、[MaterialsObserver](https://ruby.sketchup.com/Sketchup/MaterialsObserver.html)、[LayersObserver](https://ruby.sketchup.com/Sketchup/LayersObserver.html) 官方文档核查；具体回调行为另以真实 SketchUp 2026 验证。

本次没有切换 WebSocket、没有添加 Python Worker/SQLite，也没有保证任何模型都不卡顿。后续性能工作应先量测大模型、单复杂面和 Minecraft 日志 I/O，再决定迁移计算/持久化队列。
