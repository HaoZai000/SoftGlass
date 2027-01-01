# SoftGlass

Compose Multiplatform 的柔光玻璃渲染引擎：采样、折射、连续圆角几何、7 级模糊金字塔，Android / JVM / iOS 三端同一套画面。

- 不依赖任何第三方模糊 / 形状 / 玻璃库，只要求 `compose.foundation` + `compose.ui`
- 参数与逆向出的 uniform 同名同义；13 档 `GlassToken` 就是系统原值表
- 能力探测内置：没有 AGSL 就没有折射 / 方向光，没有 `RenderEffect` 就没有模糊 / 调色，
  各算子静默跳过，调用方不用写分支（代价见第七节第 5 条）

> 效果绘制部分（倒角剖面、折射位移、方向光、背景处理）基于对 HyperOS 渲染层 shader 的逆向分析，
> 具体数值做过适配调整，不完全等同于系统原版。

---

## 一、平台

| 平台 | 后端 | 最低要求 |
|---|---|---|
| Android | AGSL `RuntimeShader`（API 33+，折射 / 方向光）；`RenderEffect`（API 31+，模糊 / 调色） | minSdk 26 |
| JVM / Desktop | Skiko SkSL | — |
| iOS | Skiko SkSL（Kotlin/Native，arm64 / simulatorArm64） | — |

## 二、安装

通过 JitPack 引入 `0.1.16`。

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.HaoZai000.SoftGlass:softglass:0.1.16")
}
```

JitPack 多模块坐标是 `com.github.<User>.<Repo>:<module>:<tag>`。`com.github.HaoZai000:SoftGlass` 只有聚合 POM，没有 KMP 的变体元数据，KMP 工程直接用它解析不到 platform 变体。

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
    val shape = ContinuousRoundedRectangle(28.dp)

    Box(Modifier.fillMaxSize()) {
        // 被录制的那一层：玻璃必须画在它外面（自采样见第七节第 1 条）
        Box(Modifier.matchParentSize().layerBackdrop(backdrop)) {
            Image(wallpaper, contentDescription = null, modifier = Modifier.fillMaxSize())
        }

        Box(
            Modifier
                .size(240.dp, 120.dp)
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { shape },
                    effects = {
                        blur(12.dp.toPx())
                        colorControls(saturation = 1.4f)
                    },
                )
                .background(Color.White.copy(alpha = 0.18f), shape)
        )
    }
}
```

`drawBackdrop` 按 `shape` 裁剪、在内容之下画采样结果，投影默认开启。上面只接了「模糊 + 调色」；要折射和方向光，在 `effects` 里再接一段 `runtimeShaderEffect`（见第五节 3）。

## 四、渲染分解

一块玻璃的观感由五层叠加而成，参数都收敛在 `SoftGlassStyle`（圆角与尺寸也可由布局侧传入）：

| 层 | 做了什么 |
|---|---|
| **几何** | 连续圆角（G2 场）+ SDF 倒角带；剖面固定为 `smooth5Map(sqrt(x))` 的五次平滑，再按 `edgePow` 收束 |
| **折射** | 用 G2 场给的外法线做 Snell 折射，位移量取决于 `refractIOR` 与 `thickness`，倒角带内越靠边越大 |
| **方向光** | 倒角面上的高光带，随 `lightDirection` 与 `lightAngleRange` 衰减 |
| **背景处理** | 压暗（`darker`）、亮度曲线、调节折射色与大模糊底各自的饱和度 / 亮度、内区混入底色（`innerColorMix` / `innerColorWhite` / `bodyDensity`）、底边提亮（`innerBottom`） |
| **模糊** | 7 级金字塔：基准 1024 边长、2×2 降采样、三趟盒式模糊，按半径选级 |

## 五、用法

### 1. 采样源

| 来源 | 适用 |
|---|---|
| `rememberLayerBackdrop()` | 常规：把一个布局节点录进 `GraphicsLayer`，供其外部 / 兄弟节点采样 |
| `rememberCanvasBackdrop { … }` | 采样源不是 Compose 内容，而是一段自绘 |
| `rememberCombinedBackdrop(a, b)` | 多层叠加，按顺序合成 |
| `emptyBackdrop()` | 占位（如无壁纸），采样结果为空 |

```kotlin
@Composable
fun Screen() {
    val backdrop = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize()) {
        // 被录制的层
        Box(Modifier.matchParentSize().layerBackdrop(backdrop)) { Content() }
        // 玻璃是兄弟节点，画在录制层之外
        GlassBar(backdrop)
    }
}
```

`layerBackdrop` 的额外参数：

| 参数 | 作用 |
|---|---|
| `recordKey` | 内容指纹。默认 `null` 表示没有指纹，首次绘制、尺寸或修饰符参数变化时录制 |
| `mustRecord` | 指纹稳定但滚动 / 动画仍在改像素时，强制重录的谓词 |
| `recordScale` | 录制分辨率比例（0.1–1）。仅改变采样层的分辨率，回调和上屏内容仍使用布局尺寸 |
| `alwaysRecord` | 在每次绘制时重新录制。用于无法用指纹或谓词描述的动态内容，默认关闭 |

### 2. 玻璃表面 `drawBackdrop`

```kotlin
@Composable
fun Modifier.drawBackdrop(
    backdrop: GlassBackdrop,
    shape: () -> Shape,
    effects: GlassEffectScope.() -> Unit,
    shadow: (() -> Shadow?)? = { Shadow.Default },   // 传 null 关闭
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onDrawBackdrop: (DrawScope.(DrawScope.() -> Unit) -> Unit)? = null,
    melt: Boolean = false,                           // 默认关闭；需要融球的组件显式传 true
    bud: GlassBudState? = null,                      // 水滴链（见第 10 节）
    pressLight: GlassPressLightState? = LocalGlassPressLight.current, // 按压高光（见第 11 节）
    meltBinding: GlassMeltBinding? = null,            // 与 glassShadow 共用的融球句柄
): Modifier
```

`drawBackdrop` 是 `@Composable`（融球要读 `LocalGlassMeltRegistry`），只能在组合体内调用。

| 参数 | 说明 |
|---|---|
| `shape` | 裁剪与投影共用的唯一轮廓来源 |
| `effects` | 效果链，按书写顺序叠加 |
| `shadow` | 投影；`{ null }` 关闭 |
| `layerBlock` | 节点自身的图层变换。采样端用两个布局节点的相对变换还原背景位置 |
| `onDrawSurface` | 采样层之上的额外绘制（描边、渐变、按压高光） |
| `onDrawBackdrop` | 接管采样层的绘制：`{ drawSource -> …drawSource()… }`，可先做偏移 |
| `melt` | 是否参与融球（默认 false 关闭；需要融球的组件显式传 true） |
| `bud` | 水滴链状态，最多 4 颗圆水滴从面板末端冒出 |
| `pressLight` | 按压高光状态，默认取 `LocalGlassPressLight.current` |
| `meltBinding` | 与同一控件的 `glassShadow` 共用；传入后由调用方负责挂载生命周期 |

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

`runtimeShaderEffect` 在内置效果链中按着色器源码复用编译结果，每次生成渲染效果时保留当次参数。`key` 保留用于调用兼容，传固定的效果名即可，尺寸和外扩量通过 uniform 更新。静态壁纸可直接用 `Modifier.softGlass(...)` 走金字塔路径（见第 9 节）。

### 4. 投影

默认一盏柔和投影（24dp / 黑 10% / y+4dp），由库自己画（离屏层 + 模糊轮廓挖空），形状与玻璃同源，三端一致。

```kotlin
import com.haooz.softglass.backdrop.shadow.Shadow

drawBackdrop(backdrop, shape, effects, shadow = { Shadow(alpha = 0.3f) })
drawBackdrop(backdrop, shape, effects, shadow = { null })          // 关掉
```

`Shadow(radius, offset, color, alpha, blendMode)`；`offset` 默认 `(0, radius / 6)`。

需要融球 / 水滴感知的投影用公共入口 `glassShadow`（内部走 `glassMeltShadow`）：阴影轮廓默认与玻璃共用 G2 形状，支持 `spread`、`inset`、`offset`、`scaleX` / `scaleY` 以及水滴 `bud`；在融球组里会用同一并集场 `DstIn` 扣掉真实材质，邻居投影不会盖住桥面。`additionalShadow` 可在同一层里补画水滴等附加影子，避免重复 `saveLayer` 和被固定 padding 裁切。

```kotlin
import com.haooz.softglass.backdrop.shadow.glassShadow

IconButton(
    modifier = Modifier
        .glassShadow(
            binding = meltBinding,          // 与 drawBackdrop(melt = true, meltBinding = meltBinding) 共用
            glassShape = { ContinuousCapsule() },
            radius = 24.dp,
            color = Color.Black.copy(alpha = 0.1f),
            offset = DpOffset.Zero,
            spread = 2.dp,
            padding = 36.dp,
        )
        .drawBackdrop(backdrop, { ContinuousCapsule() }, effects, melt = true, meltBinding = meltBinding)
)
```

更底层的 `glassMeltShadow(binding, glassShape, padding, bud, drawShadow)` 允许自己提供 `drawShadow` 绘制体。

### 5. 形状

```kotlin
ContinuousRoundedRectangle(28.dp)                        // 四角同一半径
ContinuousRoundedRectangle(28.dp, 12.dp, 0.dp, 0.dp)     // 逐角：左上、右上、右下、左下
ContinuousRoundedRectangle(percent = 50)                 // 百分比半径
ContinuousCapsule()                                      // 连续胶囊
ContinuousRectangle()                                    // 直角
```

都是 `CornerBasedShape`，支持 `copy(...)`；圆角是 G2 连续性（`Continuity.Default`）—— 肩部三次贝塞尔接中间一段缩放圆弧、曲率连续，不是四分之一圆。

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
| `LIQUID` | 档位自己只把模糊压到 4 / 8 / 8。折射换位移场要调用方给 `style.liquidRefraction = true`（配 `LiquidLens`），调色改用 `style.liquidClear()` —— 这两步 `tuning()` 不做 |
| `FROSTED` | 纯磨砂：关折射与方向光，不降底色 alpha，只留模糊 |
| `NONE` | 全关：`surfaceAlpha` 一律返回 1f（实色），导出 `glassEffectsEnabled = false` 由组件决定不再挂效果链 |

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

每档覆盖逆向表给出的列，另带一组固定的光照方向 / 角度范围与亮度曲线；其余字段从 `SoftGlassStyle()` 继承，`tone` 固定 `RawTone`（不再被基调改写）。`GlassPreset.of(token)` 等价于 `token.spec`。

### 9. 壁纸金字塔路径

给一张壁纸就能预先生成金字塔，之后每个面板只灌 uniform、不重编译：

```kotlin
val backdrop = prepareSoftGlassBackdrop(wallpaper) ?: return   // null：尺寸非法或取不到像素，自己决定怎么兜底

Box(
    Modifier
        .softGlass(
            backdrop = backdrop,
            styleProvider = { style },
            density = LocalDensity.current,
            origin = { originInWindow },   // 面板左上角在壁纸层逻辑坐标里的位置（px，与 fragCoord 同空间）
            texMapProvider = { texMap },    // 屏幕 → 第 0 级 texel 的仿射 (kx, ky, mx, my)
            radiusPx = 28.dp.toPx(),
        )
) {
    Content()
}
```

| 配套函数 | 作用 |
|---|---|
| `wallpaperTexMap(textureW, textureH, scale, offset, screenW, screenH)` | 生成 `texMap` 四元组，已处理居中 / cover / 缩放 |
| `untransformGlassOrigin(origin, scale, translationY, pivotX, pivotY)` | 把窗口坐标还原成壁纸层逻辑坐标（用于 `origin`，含祖先图层缩放与位移） |
| `backdrop.levelPair(radiusInBaseTexels)` | 半径 → 相邻两级与混合权重 `(a, b, t)`，`softGlass` 内部就用它 |

`prepareSoftGlassBackdrop` 内部是 2×2 降采样 + 三趟盒式模糊。批量构建时可挂 `SoftGlassBackdropAccelerator.pyramidBuilder`（如 Android 侧 Rust/JNI 实现）替换内置实现：返回 `null` 或级数不符自动回退；开 `verify = true` 会逐像素对比内置结果，生产环境保持关闭。


### 10. 融球（metaball）与水滴链

**按需开启**：融球默认关闭，需要融球的柔光组件显式传 `melt = true`（`drawBackdrop`）或
`meltEnabled = true`（`softGlass`）。开启后，参与融球的组件间隙 **小于 `reach`（默认 8dp）** 时，
轮廓、倒角、折射与高光随距离连续过渡。孤立的玻璃沿用没有邻居的着色器与外扩量。

**每个叠放的页面或弹窗各用一个 `GlassMeltGroup`。** 遮住的控件仍可能保留布局坐标。
同组内部分重叠的控件可以融合，互相包含或交叠超过较小布局面积的 85% 时跳过。
例如引导页打开设置面板时，给两层分别分组可以防止上下两个返回键连在一起。

融球判定按**布局几何**（布局尺寸与还原掉缩放后的中心）算间隙，**不响应缩放**：整页被缩放到 0.5 时
按钮间距不会因为视觉压缩被误判为靠近；缩放只影响渲染形状随图层一起等比缩放。
拖拽位移的玻璃请用 **`Modifier.glassTransform { ... }`** 代替 `Modifier.graphicsLayer { ... }`：
图层块每次更新都会通知融球按实时几何重算，拉近另一颗玻璃时当帧就能融合。
`drawBackdrop` 的 `layerBlock` 与 `softGlass` 已自动接入，无需额外处理。

```kotlin
// 什么都不用包：两块靠近的玻璃自动融球
Pill(Modifier.offset(x = 40.dp))
Pill(Modifier.offset(x = 160.dp))     // 间隙 < 8dp 时成桥（≤ 0.9×reach 时桥最粗）
```

需要「圈定一组 + 换配置」或关掉某棵子树的融球时再用 `GlassMeltGroup`：

```kotlin
GlassMeltGroup(config = GlassMeltConfig(reach = 28.dp)) { ... }
GlassMeltGroup(config = GlassMeltConfig(enabled = false)) { ... }   // 子树内不融球
```

| 配置 / 函数 | 说明 |
|---|---|
| `GlassMeltConfig(enabled, reach = 8.dp, maxNeighbors = 4)` | 间隙 `< reach`（默认 8dp，按 density 换算 px）才触发融球；最近的最多 4 个邻居参与融合 |
| `GlassMeltGroup(modifier, config, content)` | 覆盖子树使用的注册表（不包时用全局共享注册表） |
| `rememberGlassMeltBinding(enabled = true)` | 显式句柄：进入组合加入所在组 / 全局注册表，离开摘除 |
| `Modifier.softGlass(..., melt, bud, meltEnabled)` | 壁纸路径 `meltEnabled` 默认 false，传 true 才参与融球（内部用 `composed` 取句柄），`melt` 可显式传入；`bud` 为水滴链 |
| `Modifier.glassTransform { ... }` | 同 `graphicsLayer`，但通知融球几何重算（拖拽位移必须用它；缩放不参与判定） |

玻璃表面的绘制过程

- 按公共祖先坐标下的布局间隙筛选邻居。按压缩放不改变触发范围，实际桥面会跟随位移和缩放。计算视觉边界时忽略祖先裁剪，滚到屏幕边缘的控件仍保留原本的中心和大小。
- 每块玻璃在自身局部坐标中计算 G2 距离，再换算到根坐标。先按包围盒估计距离下界，可能影响轮廓、颜色或高光的像素才精算。最近的四个邻居按稳定顺序合并，拖动改变远近排序时不会突然改变合并顺序。
- 主体、水滴与邻居以 smooth-min 求并集。间隙不超过 `0.9 × reach` 时软度 `k` 取最大值，随后平滑降到零。颈部两侧的法线相抵时保留渐变的实际长度，折射与高光随之变平。
- 相邻表面在分界带内交叉淡入，底层按上层覆盖率补偿透明度。实时玻璃还将不同的底色、局部纵向渐变和按压光斑过渡到邻居，接近阈值时逐步减小影响。
- 采样层保留模糊所需的边距。输出范围根据每次合并最多外扩 `k/4` 的上界、交界羽化和水滴实际长短轴计算。右侧水滴只增大必要的宽度，远离连接的像素沿用面板原有的取样范围。
- 同组移动会重新检查邻居。仅当本节点的几何、邻居参数、光源、水滴或效果输入改变时，才需要重建实时效果链。投影节点按需缓存自己的遮罩程序，释放节点时一并释放。

**水滴链**（搜索框末端冒出的圆水滴）：

```kotlin
val bud = rememberGlassBudState(
    expanded = expanded,          // false → true 时依次冒出，收回时逐颗融回
    count = 3,                    // 0..4
    panelWidthPx = 200f,
    panelHeightPx = 56f,          // 水滴直径与面板等高
)
Box(
    Modifier.size(200.dp, 56.dp)
        .drawBackdrop(backdrop, shape, effects, bud = bud)
)
// 水滴里的图标 / 内容挂到对应停靠位：
Icon(..., Modifier.glassBudRide(bud, index = 0))
```

弹簧用闭式解（`stepSpring`，阻尼 / 欠阻尼两分支 + 收敛阈值），参数与 liquid-glass 的搜索框一致：
主体让位 `ω=9, ζ=0.6`，水滴出 `ω=10.8, ζ=0.75` / 回 `ω=31.46, ζ=1`，依次延迟 `0.117s` 起步、间隔 `0.05s`；
每颗水滴的软度按冒出进度 `smooth(0,0.15,d)·(1-smooth(0.8,1,d))` 衰减，停稳后与主体分开成独立圆球（与参考实现一致）。

#### 无材质融球

从 `0.1.16` 开始，实色控件可单独使用 `solidMeltSurface`。下面两个控件相距 4dp，共用默认触发范围 8dp。

```kotlin
import com.haooz.softglass.melt.GlassMeltGroup
import com.haooz.softglass.melt.solidMeltSurface

@Composable
fun SolidActions() {
    GlassMeltGroup {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(96.dp, 48.dp).solidMeltSurface(Color(0xFF285DA8)))
            Box(Modifier.size(48.dp).solidMeltSurface(Color(0xFF137D72)))
        }
    }
}
```

实色路径沿原有 G2 轮廓补画矢量连接，不读取背景，也不需要运行时着色器。同色不透明的相邻控件由一侧绘制连接。不透明的大底面保持原色，小控件在连接处向底色过渡。需要双侧分色时，沿共同分界线做透明度补偿。组内其他控件移动时，几何和颜色未变的连接沿用上次的路径和画笔。实色与玻璃各自配对，`melt = false` 可让单个控件退出。传入 `bud` 可沿用水滴链，`budColor` 默认为主体色。单独的背景层可用 `clipContent = false` 省去内容裁剪。

同时支持两种材质的控件可调用 `com.haooz.softglass.backdrop.drawMeltSurface`。传入 `solidColor = Color.Unspecified` 使用玻璃，传入实际颜色就会跳过背景采样和效果链。该入口默认开启融球，原有 `drawBackdrop` 的默认值保持关闭。外部使用 `glassShadow` 时，两层应共享同一个 `rememberGlassMeltBinding()` 并关闭自带投影。

### 11. 按压高光

按压光斑状态由 `GlassPressLightState` 表示（`update(active, x, y, radius, intensity, ...)` / `clear()`），由上层组件通过 `ProvideGlassPressLight` 注入 `LocalGlassPressLight`，或直接把同一实例传给 `drawBackdrop(pressLight = ...)`。实时玻璃 shader 会同时读取自身与融球邻居的光斑，按归属权重混合后做一次 Overlay，高光因此能连续铺过颈部，而不是只在单个控件里硬切。没有实时 shader 的材质档由组件侧继续画独立的 Overlay 高光层。

## 六、参数

`SoftGlassStyle` 是光学参数的唯一来源（模糊的 dp 口径、降级开关在 `GlassTuning`，圆角与尺寸由布局侧给）：

| 组 | 字段 |
|---|---|
| 几何 | `cornerRadius`、`edgeWidth`、`edgePow`、`slopeMode`、`thickness`、`reflectOffset` |
| 折射与反射 | `refractionScale`、`refractIOR`、`reflectionStrength`、`reflectionLighten`、`liquidRefraction`、`liquidLens` |
| 方向光 | `lightDirection`、`lightAngleRange`、`lightIntensity`、`lightOppositeIntensity`、`edgeHighlight`、`edgeLightFalloff` |
| 颜色 | `glassColor`、`glassColorMix`、`colorPow`、`usePowGate`、`alpha`、`unshade`、`bodyDensity`、`saturation`、`brightness`、`innerColorWhite`、`innerColorMix`、`innerBottom` |
| 背景处理 | `darker`、`darkerColor`、`darkerRange`、`burn`、`bgColorSaturation`、`bgColorBrightness`、`luminanceValues`、`luminanceAmount`、`luminanceCurveMode` |
| 采样 | `backdropGain`、`smallBlurRadius`（决定选哪级）、`bigBlurRadius`（未接线，见下） |
| 按压反馈 | `pressLightCenterFall`、`pressLightCenterStrength`、`pressLightCenterPeak`、`pressRingStrength`（保留位，均未接线；按压高光走 `GlassPressLightState`，接入实时 shader） |
| 策略 | `fill`、`tone`、`hit`、`debugView` |

> 有一批字段是**保留位**：`slopeMode`、`luminanceCurveMode`、`bigBlurRadius`、`pressLightCenter*`、`pressRingStrength`。它们跟着档位一起存、golden 测试盯着默认值，但当前两套 shader 都不读——改它们不会改画面。大模糊底色固定取金字塔最末一级（与 `bigBlurRadius` 无关）。按压高光由 `GlassPressLightState` 驱动（经 `LocalGlassPressLight` / `drawBackdrop(pressLight = ...)` 注入），在实时 shader 的并集场里绘制；无材质档仍可在组件侧用独立的 Overlay 高光层。

`LiquidLens(refractionHeight = 10.dp, refractionAmount = 42.dp, depthEffect = true, chromaticAberration = 0f)` 只在 `style.liquidRefraction = true`（且 `refractionScale > 0`）时生效；带高会被封顶在 `inner` 边界内。

`backdropGain` 是采样增益：只乘在金字塔采样色上（含反射），不重建金字塔、不重编 shader。做「壁纸亮度滑杆」时用它，别去改 `brightness`（那会连倒角光照与调色一起变）。注意改它会让样式对象变，整组 uniform 重灌一次——仍然只是重灌，不重录、不重编译。

## 七、使用约束

这五条踩过就会出画面问题：

1. **采样层不能采样自己。** 玻璃节点必须画在它所采样的 `layerBackdrop` 之外（同级兄弟或更外层）。包进被录制的那棵子树，录制时玻璃会采到正在录的这一层，画面变成自反馈的糊团或全黑；`recordLayer` 只 `runCatching` 吞异常，**不会报错**，所以症状是画面对不上而不是崩溃。
2. **投影画在节点边界之外。** 祖先若有 `graphicsLayer { alpha }` 的进出场动画，必须设 `compositingStrategy = CompositingStrategy.ModulateAlpha`；默认 `Auto` 会走离屏合成并按 bounds 把整圈投影裁掉。
3. **几何只有一个来源：G2 场。** 裁剪用的 Path、shader 里的距离场（`glassSd`：角部解三次贝塞尔最近点，胶囊端头走 `capsuleEndSd`）、倒角带宽度与法线、折射位移、方向光高光带、`continuousBorder` 的描边，全部由同一套 G2 参数给出——角部是「肩部贝塞尔 → 圆弧 → 肩部贝塞尔」，不是把圆角当标准圆弧近似。所以要守的是三件事：
   - 两条渲染路径必须传同一个半径与尺寸：纯模糊按形状裁剪。玻璃着色器已计算同一 G2 边缘时会跳过第二次裁剪，参数不一致就会在边界露出一圈。
   - `Modifier.softGlass` 的场固定按 `Continuity.Default` 求（`G2FieldCache` 不接自定义 continuity），自定义 `Continuity` 只在 Path / 裁剪侧生效。
   - 别把胶囊换回原生 `Outline.Rounded`：半径吃满短边时轮廓是「肩部贝塞尔 + 90° 圆弧」，原生给的是半圆，两者不重合。
4. **lambda 按引用比较。** `drawBackdrop` 的 `effects` / `layerBlock` / `onDrawSurface` / `onDrawBackdrop` 走引用相等：每次重组新建 lambda 都会被判定为变更新，进而 `invalidateDrawCache()` 重建效果链（`RenderEffect` 重新组装、`runtimeShaderEffect` 重灌 uniform）；`layerBackdrop` 的 `mustRecord` 是引用比较，一变就 `markNeedsRecord()` 重录采样层。需要的地方用 `remember` 包住。`shape` 比的是 lambda 产出的 `Shape` 值（`Continuous*` 实现了 `equals`），但 `equals` 与 `hashCode` 都会再调一次 lambda，别在里面做重活。
5. **能力不足时静默降级，两条路不一样。** `blur` / `colorControls` 依赖 `RenderEffect`，不支持时整条链 no-op（画面就是没模糊的采样）；`runtimeShaderEffect` 依赖 `RuntimeShader`，不支持时折射与方向光不出现；`Modifier.softGlass` 拿不到程序时退回 14% 白底。调用方不用写分支，但要知道 API 31 以下连模糊都没有，31–32 有模糊没有折射。

## 八、构建与测试

```bash
./gradlew jvmTest                        # 参数 golden / 形状 golden / shader 编译 / 投影离屏渲染
./gradlew publishToMavenLocal            # 本地验证产物
./gradlew build -Psoftglass.ios=false    # 跳过 Kotlin/Native，只编 Android + JVM
```

iOS 变体（`iosArm64` / `iosSimulatorArm64`）随 NexioUI 仓库的 `maven-repo` 分支一起发布，坐标不变（`com.github.HaoZai000.SoftGlass:softglass:<version>`）：

```kotlin
maven("https://cdn.jsdelivr.net/gh/HaoZai000/NexioUI@maven-repo") {
    content { includeGroup("com.github.HaoZai000.SoftGlass") }
}
```

发版流程：同步 `build.gradle.kts` 的 `softglass.version` 默认值、`CHANGELOG.md`、本 README 坐标；提交 `chore(release): SoftGlass <version>` 并打同名轻量 tag 推送；iOS 变体需把 `group` 临时改成 `com.github.HaoZai000.SoftGlass`，`./gradlew publishToMavenLocal -Dmaven.repo.local=<临时目录> -Psoftglass.wasm=false`，再连同 NexioUI 的新制品一起推到 `HaoZai000/NexioUI` 仓库的 `maven-repo` 分支（完整步骤见 NexioUI 的 `AGENT.md` §16）。

## 九、许可

效果绘制的参数与曲线来自对 HyperOS 系统渲染层 shader 的逆向分析，具体数值经过适配调整。
本项目与小米公司无关，不包含任何小米的私有代码或资源。

Apache License 2.0，见 [LICENSE](LICENSE)。
