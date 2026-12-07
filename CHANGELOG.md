# Changelog

本项目的所有重要变更都会记录在这里。版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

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
