# 0.5.0 完整原版方块颜色映射

## 候选范围

从本地 Minecraft 1.21.10 客户端资源导出 1,166 个方块。模型继承、默认 blockstate、multipart、纹理引用和动画纹理分析后保留 1,159 个可见颜色候选作为完整目录资料；同步生成再收紧为 280 个安全建筑方块。这里只包含该版本原版方块，其他模组和资源包尚未扫描。

从 26.3 调色板迁移至 1.21.10 后，已删除 26.3 专属方块和本轮额外排除项；颜色来源分类可能从模型纹理变为地图色近似，但安全白名单内建筑方块的 RGB 用回归测试锁定。

安全候选分类可以重叠：全部建筑方块 280，另有石材/矿石、木材、地表、陶瓦、金属/宝石、玻璃和三种 16 色家族。植物、发光、功能、非完整、液体/重力类不参与同步白名单。协议允许多分类并集，SU 面板当前一次选择一个分类。

默认选择稳定完整方块。安全白名单统一排除非完整碰撞形状、重力、液体/含水、随机 tick、发光和特殊机制方块；材质名精确映射也使用同一白名单。形状与颜色是两种约束，纯色匹配不保证模型轮廓。所有类别使用默认方块状态，不自动调整朝向、连接形状和属性。

场景协议保留可选 `exclude: ["falling","fluid"]` 兼容字段；安全白名单已始终排除这些方块。SU 面板默认勾选两项，但不再通过取消勾选把危险方块重新放回生成候选。

SketchUp 插件首次启用时，会把 **stable** 纯色色板安装到用户材质库目录 `Materials/SU2MC/Stable/`（280 个安全建筑方块，材质名 = `minecraft:…` block id）。用这些库材质上色时，场景 `colors` 发送方块 id 字符串，核心 **精确放置**该方块（不经 CIELAB，也不受当前 palette/exclude 裁剪，但仍受白名单约束）。其它材质仍发 RGB 并做颜色近似。色板为纯色 swatch，不重分发官方纹理。

## 颜色来源

构建步骤：在 mc-mod 执行 gradlew.bat exportBlockCatalog，然后运行 tools/generate_palette.py <本地 1.21.10 minecraft-client.jar>。catalog 源集为独立构建工具，既不是 JUnit 测试，也不打进模组主 JAR。导出器逐项核验接收器许可列表与注册表一致。生成的 palette.py 只包含 RGB/分类/特性和来源事实，不重分发纹理；构建时需要 Pillow，运行时核心只用标准库。

普通方块解析默认状态模型和父模型，按面面积平均纹理代表色；像素按 alpha 加权，动画帧整体求平均，暂不按每个面的 UV 区域裁剪。箱子、床、旗帜等使用特殊纹理或粒子纹理近似；不能完全还原实体渲染。生物群系染色使用固定参考色近似：树叶采用游戏常量，草类采用参考草色表，红石默认 power=0。无纹理但有地图色的方块回退至地图色。来源字段明确标为 model_textures / special_texture_approx / texture_tint_approx / map_color_approx。

[Fabric 模型与 tintindex 文档](https://docs.fabricmc.net/develop/blocks/block-models)说明颜色提供器会改变纹理颜色，因此直接把所有纹理当最终颜色不准确。运行世界的生物群系、光照和资源包外观不在本版计算范围内。

## 匹配与增量

SU 面正面显式材质 → 背面显式材质 → 最近组/组件继承材质 → 默认方块。共享组件几何保留面颜色，继承颜色放在实例上。面按 persistent_id 排序，一个体素命中多个面取第一个相交三角形；不同实例按稳定 ID 排序，后者覆盖。这不是面积加权的体素颜色混合。

把 SU RGB 视为 sRGB，逆伽马转线性 RGB，再转换 XYZ 和 D65 CIELAB，使用 ΔE76 欧氏距离。颜色距离相同则优先稳定完整方块、完整形状、直接模型纹理，最后按 block_id 排序；例如石头与虫蚀石头同色时优先普通石头。公式参照 [W3C sRGB](https://www.w3.org/Graphics/Color/srgb)。

SU 颜色提取：纯色材质用 [Material.color](https://ruby.sketchup.com/Sketchup/Material.html#color-instance_method)；带纹理材质优先 [Texture#average_color](https://ruby.sketchup.com/Sketchup/Texture.html#average_color-instance_method)，着色纹理再对 colorized `ImageRep` 做 UV 网格平均。此前若只用 Material#color，未着色纹理常为白色，会导致整模映射成同一种浅色方块。

颜色候选类别（互有重叠，面板一次选一类）：

| id | 含义 |
|---|---|
| stable | 稳定完整方块（默认）：完整碰撞、非重力、非默认含水、无 random tick，并排除 TNT/刷怪笼/虫蚀等 |
| full_cube | 一切完整立方体（可含透明、重力、树叶） |
| all | 全部安全建筑候选（280） |
| concrete / wool / glazed_terracotta | 对应 16 色家族 |
| stone / wood / earth / terracotta / glass / metal / plants / lighting / functional / partial / fluids | 按名称与方块事实标签归类 |

只改面颜色发送 mesh_colors，只改继承颜色发送 instance；切换分类复用 cell→triangle 几何缓存。核心重新合成颜色，只提交与已确认世界状态不同的方块。高级设置显示 RGB、block_id、ΔE，状态包含候选数量与来源。切换输出模式或候选时会抬高 material_epoch，强制按当前算法重取颜色。

后续可增加组合类别 UI、更多自定义包含/排除、手工材质覆盖、资源包/模组 palette、真实 UV 区域采样和完整方块状态同步。
