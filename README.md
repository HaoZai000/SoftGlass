# SoftGlass

Compose Multiplatform 的柔光玻璃渲染引擎：采样、折射、连续圆角几何、7 级模糊金字塔，Android / JVM / iOS 三端同一套画面。

- 不依赖任何第三方模糊 / 形状 / 玻璃库，只要求 `compose.foundation` + `compose.ui`
- 参数命名与逆向得到的 uniform 一一对应，每一档都能对回系统原值
- 能力探测内置：没有 AGSL 走 `RenderEffect`，再没有退化为实色底，调用方不写分支

> 效果绘制部分（倒角剖面、折射位移、方向光、背景处理）基于对 HyperOS 渲染层 shader 的逆向分析，
> 具体数值做过适配调整，不完全等同于系统原版。

---

## 一、平台

| 平台 | 后端 | 最低要求 |
|---|---|---|
| Android | AGSL `RuntimeShader`（API 33+）；`RenderEffect`（API 31+）；更低版本退化实色 | minSdk 26 |
| JVM / Desktop | Skiko SkSL | — |
| iOS | Skiko SkSL（Kotlin/Native，arm64 / simulatorArm64） | — |

## 二、安装

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.HaoZai000.SoftGlass:softglass:0.1.5")
}
```

JitPack 多模块坐标是 `com.github.<User>.<Repo>:<module>:<tag>`。`com.github.HaoZai000:SoftGlass` 只有聚合 POM，缺 KMP 变体元数据，KMP 工程会卡在 platform 变体匹配。

## 三、快速开始

玻璃读的是「它背后的像素」，所以先要有一个采样源，再接效果链和形状：

```kotlin
import com.haooz.softglass.backdrop.backdrops.rememberLayerBackdrop
import com.haooz.softglass.backdrop.backdrops.layerBackdrop
import com.haooz.softglass.backdrop.drawBackdrop
import com.haooz.softglass.backdrop.effects.blur
import com.haooz.softglass.backdrop.effects.colorControls
import com.haooz.softglass.shape.ContinuousRoundedRectangle

@Composable
fun GlassCard() {
    val backdrop = rememberLayerBackdrop()

    Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
        // 这一层会被录进采样源
        Image(wallpaper, contentDescription = null, modifier = Modifier.fillMaxSize())

        Box(
            Modifier
                .size(240.dp, 120.dp)
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { ContinuousRoundedRectangle(28.dp) },
                    effects = {
                        blur(12.dp.toPx())
                        colorControls(saturation = 1.4f)
                    },
                )
                .background(Color.White.copy(alpha = 0.18f))
        )
    }
}
```

`drawBackdrop` 按 `shape` 裁剪、在内容之下画采样结果，投影默认开启。上面只接了「模糊 + 调色」；要折射和方向光，在 `effects` 里再接一段 `runtimeShaderEffect`（见第五节 3）。

## 四、渲染分解

一块玻璃的观感由五层叠加而成，全部集中在 `SoftGlassStyle`：

| 层 | 做了什么 |
|---|---|
| **几何** | 连续圆角（G2 Continuity）+ SDF 倒角带；剖面固定 `smooth5_vertical`，再按 `edgePow` 收边 |
| **折射** | 按 `refractIOR` 与 `thickness` 沿法线偏移采样，越靠边位移越大 |
| **方向光** | 倒角面上的高光带，随 `lightDirection` 与 `lightAngleRange` 衰减 |
| **背景处理** | 饱和度、亮度、压暗（`darker`）、内阴影、底边提亮 |
| **模糊** | 7 级金字塔：基准 1024 边长、2×2 降采样、三趟盒式模糊，按半径选级 |

## 五、用法

### 1. 采样源

| 来源 | 适用 |
|---|---|
| `rememberLayerBackdrop()` | 常规：把一个布局节点录成位图，供其外部/兄弟节点采样 |
| `rememberCanvasBackdrop { … }` | 采样源不是 Compose 内容，而是一段自绘 |
| `rememberCombinedBackdrop(a, b)` | 多层叠加，按顺序合成 |
| `emptyBackdrop()` | 占位（如无壁纸），采样结果为空 |

```kotlin
@Composable
fun Screen() {
    val backdrop = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
        Content()                                  // 被录制
        GlassBar(backdrop)                         // 采样它，必须画在同一层之外
    }
}
```

`layerBackdrop` 的额外参数：

| 参数 | 作用 |
|---|---|
| `recordKey` | 被录制内容的指纹；未变时跳过重录，`null` 表示每帧都录 |
| `mustRecord` | 指纹稳定但滚动 / 动画仍在改像素时，强制重录的谓词 |
| `recordScale` | 录制分辨率比例（0.1–1），纯采样层可降到 1 以下省 blit 面积 |

### 2. 玻璃表面 `drawBackdrop`

```kotlin
fun Modifier.drawBackdrop(
    backdrop: GlassBackdrop,
    shape: () -> Shape,
    effects: GlassEffectScope.() -> Unit,
    shadow: (() -> Shadow?)? = { Shadow.Default },   // 传 null 关闭
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onDrawBackdrop: (DrawScope.(DrawScope.() -> Unit) -> Unit)? = null,
): Modifier
```

| 参数 | 说明 |
|---|---|
| `shape` | 裁剪与投影共用的唯一轮廓来源 |
| `effects` | 效果链，按书写顺序叠加 |
| `shadow` | 投影；`{ null }` 关闭 |
| `layerBlock` | 节点自身的图层变换，同时也作为采样层的逆变换依据 |
| `onDrawSurface` | 采样层之上的额外绘制（描边、渐变、按压高光） |
| `onDrawBackdrop` | 接管采样层的绘制：`{ drawSource -> …drawSource()… }`，可先做偏移 |

### 3. 效果链

`GlassEffectScope` 是 `Density`，可以直接 `dp.toPx()`；也带 `size`、`shape`、`downsampleScale`。

```kotlin
effects = {
    blur(12.dp.toPx())                              // 可传 edgeTreatment = TileMode.Decal 等
    colorControls(brightness = 0f, contrast = 1f, saturation = 1.4f)
    runtimeShaderEffect(                             // 折射 / 方向光这类自定义着色器
        key = "live_glass",
        shaderString = SOFT_GLASS_LIVE_SHADER,
        uniformShaderName = "content",
    ) {
        applySoftGlass(style, width = size.width, height = size.height, radiusPx = 28.dp.toPx())
    }
}
```

`runtimeShaderEffect` 的 `key` 是着色器程序的缓存键：同 key 同源码共用一份编译结果。不希望上层接管时，也可以直接用 `Modifier.softGlass(...)` 走壁纸金字塔路径（见第 9 节）。

### 4. 投影

默认一盏柔和投影（24dp / 黑 10% / y+4dp），由库自己画（离屏层 + 模糊轮廓挖空），形状与玻璃同源，三端一致。

```kotlin
import com.haooz.softglass.backdrop.shadow.Shadow

drawBackdrop(backdrop, shape, effects, shadow = { Shadow(alpha = 0.3f) })
drawBackdrop(backdrop, shape, effects, shadow = { null })          // 关掉
```

`Shadow(radius, offset, color, alpha, blendMode)`；`offset` 默认 `(0, radius / 6)`。

### 5. 形状

```kotlin
ContinuousRoundedRectangle(28.dp)                        // 四角同一半径
ContinuousRoundedRectangle(28.dp, 12.dp, 0.dp, 0.dp)     // 逐角
ContinuousRoundedRectangle(percent = 50)                 // 百分比半径
ContinuousCapsule()                                      // 连续胶囊
ContinuousRectangle()                                    // 直角
```

都是 `CornerBasedShape`，支持 `copy(...)`；圆角是 G2 连续性（`Continuity.Default`），不是普通圆弧。

### 6. 主题与材质档

```kotlin
import com.haooz.softglass.SoftGlassTheme
import com.haooz.softglass.GlassMaterialLevel
import com.haooz.softglass.GlassPreset

SoftGlassTheme(
    preset = GlassPreset.Default,
    level = GlassMaterialLevel.SOFT,
    isDark = isSystemInDarkTheme(),
) {
    App()
}
```

| 档 | 口径 |
|---|---|
| `SOFT`（默认） | 完整柔光：折射 + 方向光全开，模糊 6 / 面板 12 / 弹窗 12 |
| `LIQUID` | 液态玻璃：折射换位移场（`liquidRefraction` + `LiquidLens`），调色走 `liquidClear()`，模糊压低到 4 / 8 / 8 |
| `FROSTED` | 纯磨砂：关折射与方向光，不降底色 alpha，只留模糊 |
| `NONE` | 全关：玻璃退化实色（`surfaceAlpha` 返回 1f），效果链关闭 |

档位导出的全部口径在 `GlassTuning`（`blurDp` / `panelBlurDp` / `dialogBlurDp` / `surfaceAlphaDrop*` / `refractionScale` / `edgeHighlight` / `glassEffectsEnabled`），组件只读这一份，不要在组件里散着写 if。

### 7. 基调与填充

`GlassSpec = (style, tone, fill)`。`tone` 全量覆盖它负责的渲染字段，`fill` 决定玻璃本色的生成方式；两者都在 `style.copy` 之后生效。

| `GlassTone` | 基调 |
|---|---|
| `TokenTone`（默认） | 大面板：亮部压暗偏深紫黑 |
| `BrightTone` | 悬浮小控件：中性压暗 |
| `BrightLargeTone` | 悬浮大控件：倒角带更宽、折射更厚 |
| `RawTone` | 不改写，保留档位自己的参数 |

| `GlassFill` | 本色 |
|---|---|
| `NoneFill`（默认） | 不叠色膜 |
| `ThemeFill` / `BarFill` | 跟随深浅色的面板 / 底栏底色 |
| `CustomizeFill(color)` | 指定色 |

```kotlin
import com.haooz.softglass.glass.BarFill

val style: SoftGlassStyle = GlassPreset.Default.chromeStyle(
    level = GlassMaterialLevel.SOFT,
    isDark = true,
    fill = BarFill,
)
```

`chromeStyle` 会套上基调与填充，并在非柔光 / 非液态档把 `refractionScale` 与 `edgeHighlight` 关掉。

### 8. 系统原值档位

逆向得到的 13 档 HyperOS 玻璃档位：

```kotlin
val spec = GlassToken.BIONIC_MEDIUM_THIN.spec
SoftGlassTheme(preset = spec, level = GlassMaterialLevel.SOFT, isDark = true) { App() }
```

`BIONIC_MEDIUM_THIN` / `BIONIC_MEDIUM_NORMAL` / `BIONIC_MEDIUM_REGULAR` / `BIONIC_SEMIBOLD_MOTION` /
`COMMON_SMALL_REGULAR` / `COMMON_SMALL_BOLD` / `COMMON_MEDIUM_THIN_LOW` / `COMMON_MEDIUM_REGULAR_DARK` /
`COMMON_LARGE_REGULAR` / `COMMON_LARGE_DEMIBOLD` / `TINT_PURPLE` / `TINT_BLACK_REGULAR` / `TINT_BLACK_HEAVY`

每档只覆盖逆向表给出的列，其余字段从 `SoftGlassStyle()` 继承；`GlassPreset.of(token)` 等价于 `token.spec`。

### 9. 壁纸金字塔路径

给一张壁纸就能预先生成金字塔，之后每个面板只灌 uniform、不重编译：

```kotlin
val backdrop = prepareSoftGlassBackdrop(wallpaper) ?: return   // null 表示不支持，退实色

Box(
    Modifier
        .softGlass(
            backdrop = backdrop,
            styleProvider = { style },
            density = LocalDensity.current,
            origin = { originInTexture },   // 面板左上角在第 0 级纹理里的 texel 坐标
            texMapProvider = { texMap },    // 屏幕 → 纹理的仿射 (kx, ky, mx, my)
            radiusPx = 28.dp.toPx(),
        )
) {
    Content()
}
```

| 配套函数 | 作用 |
|---|---|
| `wallpaperTexMap(textureW, textureH, scale, offset, screenW, screenH)` | 生成 `texMap` 四元组，已处理居中 / cover / 缩放 |
| `untransformGlassOrigin(origin, scale, translationY, pivotX, pivotY)` | 把窗口坐标还原成壁纸层逻辑坐标（用于 `origin`） |
| `backdrop.levelPair(radiusInBaseTexels)` | 半径 → 相邻两级与混合权重 `(a, b, t)`，`softGlass` 内部就用它 |

`prepareSoftGlassBackdrop` 内部是 2×2 降采样 + 三趟盒式模糊。批量构建时可挂 `SoftGlassBackdropAccelerator.pyramidBuilder`（如 Android 侧 Rust/JNI 实现）替换内置实现：返回 `null` 或级数不符自动回退；开 `verify = true` 会逐像素对比内置结果，生产环境保持关闭。

## 六、参数

`SoftGlassStyle` 是全部可调量的唯一来源：

| 组 | 字段 |
|---|---|
| 几何 | `cornerRadius`、`edgeWidth`、`edgePow`、`slopeMode`、`thickness`、`reflectOffset` |
| 折射与反射 | `refractionScale`、`refractIOR`、`reflectionStrength`、`reflectionLighten`、`colorPow`、`liquidRefraction`、`liquidLens` |
| 方向光 | `lightDirection`、`lightAngleRange`、`lightIntensity`、`lightOppositeIntensity`、`edgeHighlight`、`edgeLightFalloff`、`usePowGate` |
| 颜色 | `glassColor`、`glassColorMix`、`alpha`、`unshade`、`bodyDensity`、`saturation`、`brightness`、`innerColorWhite`、`innerColorMix`、`innerBottom` |
| 背景处理 | `darker`、`darkerColor`、`darkerRange`、`burn`、`bgColorSaturation`、`bgColorBrightness`、`luminanceValues`、`luminanceAmount`、`luminanceCurveMode` |
| 采样 | `backdropGain`、`smallBlurRadius`、`bigBlurRadius` |
| 按压反馈 | `pressLightCenterFall`、`pressLightCenterStrength`、`pressLightCenterPeak`、`pressRingStrength` |
| 策略 | `fill`、`tone`、`hit`、`debugView` |

`LiquidLens(refractionHeight = 10.dp, refractionAmount = 42.dp, depthEffect = true, chromaticAberration = 0f)` 只在液态档生效。

`backdropGain` 是采样增益：调亮度只更新一个 uniform，不重建金字塔、不重编 shader —— 做「壁纸亮度滑杆」时用它，别去改 `brightness`。

## 七、使用约束

这五条踩过就会出画面问题：

1. **采样层不能采样自己。** 玻璃节点必须画在它所采样的 `layerBackdrop` 之外。包在同一层里就是自采样，直接崩或画面全黑。
2. **投影画在节点边界之外。** 祖先若有 `graphicsLayer { alpha }` 的进出场动画，必须设 `compositingStrategy = CompositingStrategy.ModulateAlpha`；默认 `Auto` 会走离屏合成并按 bounds 把整圈投影裁掉。
3. **形状只有一个真相。** 可见轮廓由 G2 Path 裁剪，shader 只按标准圆弧算光学距离。不要试图让 shader 复刻 G2 曲线，也不要把胶囊换回原生 `Outline.Rounded`。
4. **lambda 按引用比较。** `drawBackdrop` 的 `effects` / `layerBlock` / `onDrawSurface` / `onDrawBackdrop` 走引用相等：每次重组新建 lambda 会让节点每帧重录采样层、重跑采样，需要的地方用 `remember` 包住。`shape` 比较的是 lambda 产出的 `Shape` 值（`Continuous*` 实现了 `equals`），但比较时会调用一次 lambda，别在里面做重活。
5. **能力不足时自动退化。** 没有 `RuntimeShader` 走 `RenderEffect`，再没有走实色底 —— 调用方不用写分支，但要知道低版本设备看不到折射。

## 八、构建与测试

```bash
./gradlew jvmTest                        # 参数 golden / 形状 golden / shader 编译 / 投影离屏渲染
./gradlew publishToMavenLocal            # 本地验证产物
./gradlew build -Psoftglass.ios=false    # 跳过 Kotlin/Native，只编 Android + JVM
```

## 九、许可

效果绘制的参数与曲线来自对 HyperOS 系统渲染层 shader 的逆向分析，具体数值经过适配调整。
本项目与小米公司无关，不包含任何小米的私有代码或资源。

Apache License 2.0，见 [LICENSE](LICENSE)。
