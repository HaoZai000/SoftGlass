# Changelog

本项目的所有重要变更都会记录在这里。版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [0.1.16] - 2027-01-01

### 新增

- `Modifier.solidMeltSurface` 绘制无材质的 G2 实色表面、连接和水滴。`Modifier.drawMeltSurface` 在玻璃与实色之间切换，两类表面独立配对。
- 实色路径支持异色过渡、半透明、非等比拉伸和共享投影遮罩。不等高的控件重叠时保留长边，投影按原轮廓和水滴连接挖空。

### 修复

- 修复实色按钮靠近胶囊端部时单侧连接变成直角、伸缩过程中局部缺口、异色渐变污染远端及淡入时连接突现。

- 修复 Android 13 部分驱动无法编译融球着色器的问题。纯模糊按真实轮廓裁剪，匹配的 G2 玻璃边缘只做一次抗锯齿。
- 修复降分辨率录制的重复缩放、奇数尺寸偏移、旋转和跨窗口采样错位。Skiko 的 ARGB 输入保留非预乘透明度。
- 修复模糊层级切换、过阈值时远端纹理跳动、纵向连接的亮线和水滴中途反向的跳变。静态玻璃缺图或映射无效时保留圆角。
- 修复纯圆弧轮廓的零除、圆心距离场退化和 G2 表面边缘重复裁剪。

### 性能

- 复用同一录制版本和相对变换的采样层、首个模糊滤镜及按尺寸缓存的几何。按邻居数量构建着色器，限制融球和水滴的绘制范围。
- 实色控件按邻居和相对位置的变化重绘，孤立按钮的位移直接复用平台图层。内置投影也按实色连接和水滴轮廓挖空。
- 几何、颜色未变的邻居复用上次的连接参数、实色路径和画笔。按压高光只通知光源与实际相邻的玻璃。
- 复用已缩放的独立壁纸，优化 2×2 降采样和三趟盒式模糊。加速器返回空值、维度不符或抛出异常时回退 Kotlin 实现。

## [0.1.15] - 2026-12-29

### 修复

- Android 12 / 12L 上，启用融球、水滴或按压光的控件按自身轮廓裁剪模糊背景，避免磨砂越过圆角。

## [0.1.14] - 2026-12-28

### 修复

- **`continuousBorder` 描边外轮廓**：`DstIn` 只会在路径覆盖的片元上混合，描边外半侧不会被清除，导致描边被方角边界裁切、圆角外侧出现厚块；改为偶奇规则的外部路径 `Clear`，描边完整落在 G2 形状内侧，圆角内外轮廓一致。

## [0.1.13] - 2026-12-28

### 新增

- **任意连续圆角描边**：`Modifier.continuousBorder` 新增 `shape: ContinuousRoundedRectangle` 重载（含动态 `width` / `color` lambda 版本），圆形、胶囊与非对称四角均可沿与裁剪一致的 G2 轮廓描边，线宽完整落在形状内。

### 性能

- **离屏图层复用**：带 `RenderEffect` 的玻璃节点启用 `CompositingStrategy.Offscreen`，窗口其他区域重绘时直接复用已算好的模糊与折射纹理，仅在重新采样时运行着色器；不支持 `RenderEffect` 或卸载时复位为 `Auto`。
- **整体平移跳过重采样**：`LocalGlassInTransit` 场景下玻璃节点与采样层同步平移且相对位置不变时，跳过无变化的采样与重定位。
- **采样层录制健壮性**：`LayerBackdrop` 记录实际录制缩放（`normalizedScale`）并按它还原绘制，`layerBackdrop` 变更 `recordScale` 或录制失败后保留重录标记，`onDraw` 异常时正确恢复画布缩放。

### 修复

- **G2 描边圆角抗锯齿**：`continuousBorder` 改用离屏层 + `DstIn` 形状遮罩，圆角内外缘的覆盖率与形状填充一致，不再因 `clipPath` 硬裁切出现锯齿或轮廓不一致。
- **节点状态与坐标防护**：detach 后跳过定位回调，`localPositionOf` 异常与非有限坐标直接忽略；`compositingStrategy` 与 `renderEffect` 同步清理。

## [0.1.12] - 2026-12-22

### 性能

- **采样层绘制裁剪**：`drawBackdrop` 的采样层只在节点外扩区域（滤镜外扩 + 32px 安全边，水滴链按主体与水滴包围盒）内绘制，Skia 不再把整页视口作为滤镜边界；结果与原整层绘制逐像素一致。
- **融球着色器按邻居数特化**：标准效果链按场景选 `DROPS`（仅水滴，零邻居 uniform）/ `MELT_2`（1～2 邻居）/ `MELT_4`（3 个及以上），并用 `uMeltLookSame` 在外观一致时直接读自身材质；邻居外观权重混合只在桥面带内做，带外用哨兵跳过覆盖系数里的场求值。
- **融球场与阴影裁剪**：水滴/阴影水滴增加包围圆下界早退，远处像素不再做椭圆距离场与 smooth-min；阴影遮罩按主体、邻居、水滴包围盒裁剪绘制区域。
- **G2 距离场**：胶囊直边中段走解析解，跳过端头贝塞尔的牛顿迭代（与端头场逐位一致）；角部三次贝塞尔求根改为幂基 Horner，牛顿迭代 6 轮降为 4 轮。
- **按压光源早退与保护**：普通态与融球主函数在光源强度全为 0 时整块跳过光源叠加；单侧光源按半径平方距离先判是否在光斑内。

## [0.1.11] - 2026-12-20

### 性能

- **shader 管线合并与精简**：普通态与按压高光共用 `SELF_LIGHT` 程序，融球统一为四槽超集；普通静态卡分出独立的 `SoftGlassBodyShader`，减少程序分支与切换开销。
- **RuntimeShader 复用**：效果按源码共享 builder，避免同一程序按视图重复生成 GPU pipeline。
- **实时玻璃内部像素复用中心采样**：内部区域不再逐像素重复调用 `sampleColorRGBA`，直接复用 `centerSample`。
- **融球邻居提前剔除**：按与光源距离先剔除不会产生有效高光的邻居，减少无效 uniform 与计算。
- **静态玻璃卡内部快路径**：静态卡内部像素走简化分支，降低逐像素开销。

## [0.1.10] - 2026-12-20

### 新增

- **融球（metaball）**：**按需开启**（`drawBackdrop(melt = true)` / `softGlass(meltEnabled = true)`）——参与融球的柔光组件间隙小于 `GlassMeltConfig.reach`（默认 8dp，最近 4 个邻居）时轮廓、倒角、折射与高光融成一个身体，分开时拉丝断开；不需要包 `GlassMeltGroup`，重叠的层（弹窗盖面板、按钮嵌卡片）不参与，孤立玻璃无邻居时零额外开销。`GlassMeltGroup` 用来圈定一组 / 换配置 / `enabled = false` 关闭子树。`softGlass` 未传 `melt` 时自动接入（`composed` 取句柄）。smin 混梯度保持原长不归一化，消除颈部鞍点的折射尖折痕；并集场统一在 root 像素系计算，节点按实时 `boundsInRoot()` 几何与缩放参与（`graphicsLayer` 按压拉伸 / 拖拽位移不再错位），新增 `Modifier.glassTransform` 在图层变换时通知融球重算，`drawBackdrop` 的 `layerBlock` 自动接入。两套 shader（`SOFT_GLASS_LIVE_SHADER` / 主体 shader）都把自身 G2 场、水滴圆与邻居玻璃场做 smooth-min 并集，法线按同一权重混合；邻居用与自己完全相同的 G2 几何（每邻居 28 个 float，`uNearA..G`）而不是圆角矩形近似，桥面分界带里没有颜色缝；绘制层按 `reach/2 + 4px` 外扩、采样层放开 clamp 让桥面采到面板外内容；每个融球节点独立 shader 实例避免 uniform 互相覆盖。`softGlass` 用 `rememberGlassMeltBinding()` 传 `melt`。
- **水滴链**：`rememberGlassBudState` + `Modifier.drawBackdrop(..., bud = ...)` / `Modifier.softGlass(..., bud = ...)`，最多 4 颗圆水滴从面板末端依次冒出、收回时融回，软度随冒出进度衰减；弹簧为闭式解 `stepSpring`（与 liquid-glass 搜索框同参数），`Modifier.glassBudRide(state, index)` 让水滴里的图标 / 内容跟着走。
- **按压高光接入柔光材质**：新增 `GlassPressLightState` / `LocalGlassPressLight` 与 `drawBackdrop(pressLight = ...)`；按压光斑快照由 shader 在融球并集场里连续绘制，自己与邻居按归属权重混合，高光可以顺着颈部铺过去，无材质档仍走独立的 Overlay 高光层。
- **公共玻璃投影入口**：新增 `Modifier.glassShadow(...)` / `Modifier.glassMeltShadow(...)`。阴影形状默认跟随玻璃的 G2 轮廓，支持 `spread` / `inset` / `offset` / `scaleX` / `scaleY`，`additionalShadow` 可让水滴等附加投影复用同一遮罩（不重复 `saveLayer`、不被固定 padding 裁切）；参与融球时阴影用同一并集场通过 `DstIn` 扣掉真实材质，邻居与桥面不会被后画阴影盖住。

### 变更

- `Modifier.drawBackdrop` 变为 `@Composable`，新增 `melt: Boolean = false`（默认关闭，参与融球需显式传 `true`）、`bud: GlassBudState? = null`、`pressLight: GlassPressLightState? = LocalGlassPressLight.current` 与 `meltBinding: GlassMeltBinding? = null` 参数；`softGlass` 新增 `meltEnabled: Boolean = false`，以及 `melt: GlassMeltBinding? = null`、`bud: GlassBudState? = null`；`GlassMeltGroup(config = GlassMeltConfig(enabled = false))` 可关闭子树融球。
- `Modifier.softGlass` 投影层在融球时会把邻居轮廓一起挖空，避免邻居投影盖住桥面。

### 修复

- **效果链不随快照状态重算**：`DrawBackdropNode` 首次拿到有效尺寸后改为在 `observeReads` 里求值效果链。此前 `onAttach` 时尺寸还是 0，`updateEffects` 提前返回、没有注册 `effects` 里的快照读取；后续只重绘不重算效果链，像液态滑块那样按 `pressProgress` 驱动折射 / 色散的 shader 会一直停在初始值（`progress = 0`）。

### 性能

- **融球着色器与几何失效降载**：实时 shader 按场景拆成 `PLAIN` / `SELF_LIGHT` / `MELT_1..4` 变体（不同变体用独立缓存键），按需上传邻居 / 光斑 / 水滴 uniform；融球节点与邻居几何按 `(version, geometryEpoch)` 记忆化，`glassTransform` 只通知自身绑定或所在组；`UniformCache` 跳过重复 uniform 写入。
- `Modifier.continuousSurface` 的 G2 连续曲率圆角由 `clip(shape)` 改为「离屏层 + `DstIn` 路径遮罩」：HWUI 对复杂路径 `clip` 每帧退化为软件裁切遮罩（滚动时单页可达上百次），改后录制指令并集里不再出现 `Threaded SW Clip Mask Render`，卡片上挂的 ripple 等子内容也仍按圆角裁切。`continuousClip` 保持 `clip(shape)`（用于「裁剪 + 外部 background」写法时 `DstIn` 遮不住层外背景）。三处圆角形状改用 `remember` 缓存，零圆角时 `continuousSurface` / `continuousClip` 直接跳过遮罩与裁剪。

## [0.1.9] - 2026-12-14

### 新增

- `wasmJs` 目标（Web / Wasm）：`wasmJsMain` 继承 `skikoMain`，Skiko 那套 `RuntimeEffect` / `Image.makeRaster` / `asSkiaBitmap` 实现零改动直接编成浏览器制品，供 NexioUI 的组件画廊在 Web 上原生绘制玻璃。默认开启，`-Psoftglass.wasm=false` 可关（JitPack 发布即关）。

### 构建

- **依赖跟宿主同批升级**：Kotlin `2.5.0`、Compose Multiplatform `1.13.0`；`compileSdk` 提到 `37.1`（1.13 的 AAR 元数据要求），`android { withHostTest {} }` 消掉「commonTest 存在但没开宿主测试」的告警。
- `compose.foundation` / `compose.ui` / `compose.desktop.currentOs` 在 1.13 全部标废弃：改写成带 `composeVersion` 的显式坐标（jvmTest 用 `ui` + `foundation` 顶替 `desktop.currentOs`，同样带全平台 skiko 二进制）。
- `PaintBlur.android.kt`：`Paint.asFrameworkPaint()` 在 1.13 提为废弃错误，改用官方等价扩展 `nativePaint`（`ReplaceWith` 指向它），不再需要压废弃告警；`GlassShaderProgram.skiko.kt` 上多余的 `skiaCanvas` 抑制同步删掉。
- **AGP `9.5.3` / Gradle `9.9.3`**：与宿主同一批；AGP 9.5 默认要 NDK `28.2.13676358`，缺了会跳过所有 .so 的 strip。
- **jvmTest 补图形后端**：显式坐标不带 skiko 原生库，测试一旦碰到 `ColorMatrixColorFilter` 就抛「No Compose UI graphics implementation is registered」——1.13 起后端要宿主显式注册。`jvmTest` 补 `skiko-awt-runtime-all`（版本见 `gradle.properties` 的 `skiko.version`），并把 `effectChainBuildsBlurAndColorControls` 从 `commonTest` 挪到 `jvmTest`，用例开头调一次 `registerSkikoComposeImplementation()`（幂等）。
- `Test` 任务加 `--enable-native-access=ALL-UNNAMED`，消掉 skiko 在 JDK 24+ 的 restricted-method 警告。

## [0.1.8] - 2026-12-13

### 新增

- `Modifier.layerBackdrop` 新增 `alwaysRecord` 开关：`recordKey == null` 不再等价于「每帧重录」，空键只表示「没有指纹」，仅在首次挂载、尺寸变化与元素更新时录一次；确实需要每帧重录的场景显式传 `alwaysRecord = true`。

### 修复

- 采样层记录键为空时自激空转：录完 `contentVersion++` 又在绘制期被读到，下一帧判失效再录，静止页面也一直空转。

## [0.1.7] - 2026-12-08

### 修复

- 卡片、浮层滚动时边缘跳闪：上下移动闪上下两条边，左右移动闪左右两条边。倒角带的折射和反射要往
  面板外面取样，采样层贴着面板时只能截到贴边的那一行像素，滚动时逐帧换色就跳。`blur` 现在一律
  按半径把采样层外扩一圈，面板外面有真实内容可采。
- 材质整体偏向左上、右下被节点裁掉，圆按钮和胶囊直接变成缺角的怪块：`applySoftGlass` 现在自己
  按面板尺寸 + 外扩量折算采样层尺寸和面板矩形，调用点不用再传。
- 展开浮层的卡片右侧一条暗带：边缘的折射、反射取到了外扩那一圈的面板外侧内容。采样限制回面板
  矩形，外扩那一圈只服务模糊。
- 卡片滑出屏幕时边缘一条黑条：采样层的空白处被当成纯黑填进了边缘。取色退到当前像素脚下的内容，
  真没内容的地方交给覆盖度收掉。
- 采样层外扩时 `layerBlock` 读到的是节点尺寸，与节点自身的图层变换一致，底栏、胶囊这类带动画的
  玻璃不再错位。

## [0.1.6] - 2026-12-07

### 新增

- `GlassTuning.sheetBlurDp`：底部弹层背景的采样模糊档，柔光 24dp / 液态 20dp / 无材质 0dp；同步下发 `LocalGlassSheetBlurDp`。
- `SheetFill`：底部弹层专用本色，比面板实一档（暗 #1E1E1E / 亮 #F2F2F2，unshade 0.72 / 0.78）。
- `GlassRuntimeShader.applySoftGlassLive(...)`：按面板尺寸与效果外扩直接折算采样层尺寸和面板矩形；`applySoftGlass` 新增 `shapeRectPx` 入参。

### 调整

- `GlassTuning.dialogBlurDp` 默认 12 → 16，液态档 8 → 12。

### 修复

- 实时采样 shader 的大范围取色半径与底部渐变改以面板矩形为基准，带外扩的采样层不再把边缘误判为面板边缘（重影 / 拉丝）。

## [0.1.5] - 2026-12-06

### 新增

- `SoftGlassStyle.backdropGain`：采样增益，调整壁纸亮度只更新 uniform，不重建模糊金字塔与 shader 程序。
- `drawBackdrop(onDrawBackdrop = …)`：采样层的绘制可由调用方接管，不传时行为不变。

### 调整

- G2 角场拆分为公共 SDF 与圆角 / 胶囊场，玻璃与液态折射改用精确 G2 法线并覆盖胶囊端头；修正肩部贝塞尔与圆弧交界的曲率连续性。

### 性能

- 柔光玻璃 shader 程序缓存，金字塔模糊缓冲复用。
- 角部 / 端头几何缓存，避免每帧重算。

### 构建

- 升级 Gradle 9.9.2、AGP 9.4.0。
