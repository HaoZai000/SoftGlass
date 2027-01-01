package com.haooz.softglass.glass

import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.isFinite
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.glassMeltGeometry
import com.haooz.softglass.melt.rememberGlassMeltBinding
import com.haooz.softglass.platform.GlassBlend
import com.haooz.softglass.platform.GlassShaderProgram
import com.haooz.softglass.shape.Continuity
import com.haooz.softglass.shape.G2CapsuleField
import com.haooz.softglass.shape.G2CornerField
import com.haooz.softglass.shape.G2FieldCache
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 静态壁纸的着色器按实际需要的邻居槽数编译。程序源码共享，纹理绑定只在同一壁纸内共享。 */
internal enum class SoftGlassBodyProgram(val capacity: Int) {
    PLAIN(0), LIQUID_OR_DROPS(0), ONE(1), TWO(2), FULL(4);

    val source: String by lazy {
        when (this) {
            PLAIN -> SOFT_GLASS_BODY_PLAIN_SHADER
            FULL -> SOFT_GLASS_BODY_SHADER
            else -> buildBodyShader(capacity)
        }
    }
}

internal class SoftGlassProgramSlot(bodyProgram: SoftGlassBodyProgram) {
    val program = GlassShaderProgram(bodyProgram.source)
    val capacity = bodyProgram.capacity

    /** 上一次灌入的样式；为 null 表示还没灌过整套 uniform。 */
    var appliedStyle: SoftGlassStyle? = null
    var appliedDensity = Float.NaN
    var levelA = Int.MIN_VALUE
    var levelB = Int.MIN_VALUE

    /** 上一次真正灌入的尺寸 / 圆角：同面板连续绘制不再重复写 G2 uniform。 */
    var sizeWidth = Float.NaN
    var sizeHeight = Float.NaN
    var sizeRadius = Float.NaN

    /** 融球 uniform 已处于无邻居 / 无水滴默认态时，可以整段跳过重灌。 */
    var meltUniformsDefaulted = false

    /** 每个邻居槽上次灌入的 G2 几何数组引用。 */
    val neighborGeometryRefs = arrayOfNulls<FloatArray>(capacity)

    /** 邻居 / 水滴活动槽位掩码：只重置上一次真正用过的槽。 */
    var neighborInitialized = false
    var neighborActiveMask = 0
    var dropInitialized = false
    var dropActiveMask = 0
}

// 含采样器的程序与壁纸一起释放。某一档编译失败时，仍可使用另一档。
internal class SoftGlassPrograms {
    private val slots = Array(SoftGlassBodyProgram.entries.size) { i ->
        lazy { runCatching { SoftGlassProgramSlot(SoftGlassBodyProgram.entries[i]) }.getOrNull() }
    }

    fun obtain(mode: SoftGlassBodyProgram): SoftGlassProgramSlot? = slots[mode.ordinal].value
}

/**
 * 为单个面板绘制柔光玻璃；逐帧只更新 `uOrigin` / `uTexMap` / `uBlendT` 与融球帧。
 *
 * 融球显式开启：[meltEnabled] 为 true 或传入 [melt] 时，自动挂到所在
 * [com.haooz.softglass.melt.GlassMeltGroup]；不在组里则挂到全局共享注册表，重叠层不参与。
 *
 * @param melt 显式融球句柄（`rememberGlassMeltBinding()`）；默认 null 不参与
 * @param bud 水滴链状态：最多 4 颗圆水滴从面板末端冒出
 */
fun Modifier.softGlass(
    backdrop: SoftGlassBackdrop?,
    styleProvider: () -> SoftGlassStyle,
    density: Density,
    origin: () -> Offset,
    texMapProvider: () -> FloatArray,
    circle: Boolean = false,
    radiusPx: Float? = null,
    redraw: () -> Unit = {},
    melt: GlassMeltBinding? = null,
    bud: GlassBudState? = null,
    /** 是否参与融球；默认 false 保持普通柔光玻璃，需要融球的组件显式传 true。 */
    meltEnabled: Boolean = false,
): Modifier {
    if (melt != null) {
        return softGlassImpl(
            backdrop, styleProvider, density, origin, texMapProvider,
            circle, radiusPx, redraw, melt, bud,
        )
    }
    if (!meltEnabled) {
        return softGlassImpl(
            backdrop, styleProvider, density, origin, texMapProvider,
            circle, radiusPx, redraw, null, bud,
        )
    }
    // 非 composable 入口：用 composed 借一次 remember 拿自动融球句柄（全局注册表或外层 GlassMeltGroup）
    return composed {
        val auto = rememberGlassMeltBinding()
        Modifier.softGlassImpl(
            backdrop, styleProvider, density, origin, texMapProvider,
            circle, radiusPx, redraw, auto, bud,
        )
    }
}

@Suppress("ComposableModifierFactory", "ModifierFactoryUnreferencedReceiver")
private fun Modifier.softGlassImpl(
    backdrop: SoftGlassBackdrop?,
    styleProvider: () -> SoftGlassStyle,
    density: Density,
    origin: () -> Offset,
    texMapProvider: () -> FloatArray,
    circle: Boolean,
    radiusPx: Float?,
    redraw: () -> Unit,
    melt: GlassMeltBinding?,
    bud: GlassBudState?,
): Modifier {
    val positioned = if (melt != null) glassMeltGeometry(melt) else this
    return positioned.drawWithCache {
        val sizePx = IntSize(size.width.roundToInt(), size.height.roundToInt())
        val rawRadius = when {
            circle -> minOf(size.width, size.height) * 0.5f
            radiusPx != null -> radiusPx
            else -> styleProvider().cornerRadius.value * density.density
        }
        val glassRadius = if (rawRadius.isFinite()) rawRadius.coerceIn(0f, size.minDimension * 0.5f) else 0f
        // 纹理尚未就绪或平台缺少着色器时，降级底色仍沿同一条 G2 边缘。
        val fallback by lazy(LazyThreadSafetyMode.NONE) {
            Continuity.Default.createRoundedRectangleOutline(size, glassRadius, glassRadius, glassRadius, glassRadius)
        }
        fun DrawScope.drawFallback() = drawOutline(fallback, Color.White.copy(alpha = 0.14f))
        val surfaceBackdrop = backdrop
        onDrawBehind {
            redraw()
            val style = styleProvider()

            // 先读融球状态决定程序档位：普通静态卡不加载邻居 / 水滴 / 液态折射代码。
            val binding = melt
            val budState = bud
            binding?.entry?.updateRadius(glassRadius)
            val meltFrame = if (binding != null || budState != null) {
                val rect = binding?.entry?.currentRect()
                val neighbors = if (binding != null && rect != null && sizePx.width > 0) {
                    binding.neighbors(rect, density.density)
                } else emptyList()
                val drops = budState?.frameDrops() ?: emptyList()
                if (neighbors.isEmpty() && drops.isEmpty()) null
                else {
                    val sx = rect?.sx ?: 1f
                    val sy = rect?.sy ?: 1f
                    GlassMeltUniforms(
                        neighbors = neighbors,
                        drops = drops,
                        fadePx = 3f * density.density,
                        selfScaleX = sx,
                        selfScaleY = sy,
                        selfDistScale = 0.5f * (sx + sy),
                    )
                }
            } else null
            val bodyProgram = when (meltFrame?.neighbors?.size ?: 0) {
                0 -> if (meltFrame != null || style.liquidRefraction) SoftGlassBodyProgram.LIQUID_OR_DROPS
                    else SoftGlassBodyProgram.PLAIN
                1 -> SoftGlassBodyProgram.ONE
                2 -> SoftGlassBodyProgram.TWO
                else -> SoftGlassBodyProgram.FULL
            }
            val slot = if (surfaceBackdrop != null && surfaceBackdrop.levels.isNotEmpty() &&
                sizePx.width > 0 && sizePx.height > 0
            ) {
                surfaceBackdrop.programs.obtain(bodyProgram)
            } else null
            if (slot == null || surfaceBackdrop == null) {
                drawFallback()
                return@onDrawBehind
            }
            val texMap = texMapProvider()
            val o = origin()
            if (!o.isFinite || texMap.size < 4 || (0..3).any { !texMap[it].isFinite() }) {
                drawFallback()
                return@onDrawBehind
            }
            val levels = surfaceBackdrop.levelPair(style.smallBlurRadius * texMap[0])

            // 逐绘制写入：尺寸/圆角随动画变化不触发重编译；值不变时跳过重复写参
            if (slot.sizeWidth != sizePx.width.toFloat() ||
                slot.sizeHeight != sizePx.height.toFloat() ||
                slot.sizeRadius != glassRadius
            ) {
                slot.program.applySizeAndRadius(sizePx, glassRadius)
                slot.sizeWidth = sizePx.width.toFloat()
                slot.sizeHeight = sizePx.height.toFloat()
                slot.sizeRadius = glassRadius
            }
            // 色调和密度变化不会改变纹理；重绑采样器会在 Android 上反复创建 BitmapShader。
            val levelsChanged = slot.levelA != levels.a || slot.levelB != levels.b
            val styleChanged = slot.appliedStyle != style || slot.appliedDensity != density.density
            if (levelsChanged || styleChanged) {
                try {
                    if (levelsChanged) {
                        slot.program.applySamplingUniforms(surfaceBackdrop, levels.a, levels.b)
                        slot.levelA = levels.a
                        slot.levelB = levels.b
                    }
                    if (styleChanged) {
                        slot.program.applyBodyUniforms(style, density.density, bodyProgram != SoftGlassBodyProgram.PLAIN)
                        slot.appliedStyle = style
                        slot.appliedDensity = density.density
                    }
                } catch (_: Exception) {
                    // 半途失败的写入不能当作上一套有效参数。
                    slot.appliedStyle = null
                    slot.levelA = Int.MIN_VALUE
                    drawFallback()
                    return@onDrawBehind
                }
            }

            val bounds = meltFrame?.drawBounds(size)
            if (bodyProgram != SoftGlassBodyProgram.PLAIN &&
                (meltFrame != null || !slot.meltUniformsDefaulted)
            ) {
                slot.program.applyMeltProgramUniforms(meltFrame, slot)
                slot.meltUniformsDefaulted = meltFrame == null
            }
            slot.program.setFloat4("uTexMap", texMap[0], texMap[1], texMap[2], texMap[3])
            slot.program.setFloat("uBlendT", levels.t)
            drawIntoCanvas { canvas ->
                if (bounds != null) {
                    canvas.save()
                    try {
                        canvas.translate(bounds.left, bounds.top)
                        slot.program.setFloat2(
                            "uPanelCenter", size.width * 0.5f - bounds.left, size.height * 0.5f - bounds.top,
                        )
                        slot.program.setFloat2("uOrigin", o.x + bounds.left, o.y + bounds.top)
                        slot.program.draw(canvas, bounds.width, bounds.height, GlassBlend.NORMAL)
                    } finally {
                        canvas.restore()
                    }
                } else {
                    slot.program.setFloat2("uPanelCenter", size.width * 0.5f, size.height * 0.5f)
                    slot.program.setFloat2("uOrigin", o.x, o.y)
                    slot.program.draw(canvas, size.width, size.height, GlassBlend.NORMAL)
                }
            }
        }
    }
}

/**
 * 逐绘制写入的几何 uniform。
 *
 * 尺寸与圆角随动画变化时只重写这些值，无需重编译着色器。
 * 角部控制点由 [G2CornerField] 按 `radiusPx` 与面板尺寸算出，与裁剪 Path 同源。
 */
private fun GlassShaderProgram.applySizeAndRadius(
    panelSize: IntSize,
    radiusPx: Float,
) {
    val w = panelSize.width.toFloat()
    val h = panelSize.height.toFloat()
    setFloat2("uSize", w, h)
    // 默认面板正好铺满绘制层；融球外扩时由 onDrawBehind 按外扩量覆盖
    setFloat2("uPanelCenter", w * 0.5f, h * 0.5f)
    setFloat("uCapsule", if (isCapsule(radiusPx, w, h)) 1f else 0f)
    val geom = G2FieldCache.corner(radiusPx, w, h)
    setFloat2("uExt", geom.extentH.toFloat(), geom.extentV.toFloat())
    geom.bezierAUniform.let { setFloat4("uBezA", it[0], it[1], it[2], it[3]) }
    geom.bezierBUniform.let { setFloat4("uBezB", it[0], it[1], it[2], it[3]) }
    geom.endsUniform.let { setFloat4("uEnds", it[0], it[1], it[2], it[3]) }
    geom.arcUniform.let { setFloat4("uArc", it[0], it[1], it[2], it[3]) }
    // 胶囊端头：同一套剖面参数给出「肩部贝塞尔 + 90° 圆弧」，非半圆近似
    val cap = G2FieldCache.capsule(w, h)
    setFloat("uCapEdge", cap.edgeUniform)
    setFloat("uCapR", cap.radiusUniform)
    setFloat("uCapAxis", cap.axisUniform)
    cap.bezierUniform.let { setFloat4("uCapBez", it[0], it[1], it[2], it[3]) }
    cap.arcStartUniform.let { setFloat2("uCapA", it[0], it[1]) }
}

/**
 * 主体（静态壁纸）路径的融球 uniform。
 *
 * 与实时路径的 [applyMeltUniforms] 同一套命名，只是这边是强类型 program 接口。
 * 主体 shader 不做采样钳制，没有 uMeltBleed 这个 uniform（会被 SkSL 当死代码裁掉，不能灌）。
 */
private fun GlassShaderProgram.applyMeltProgramUniforms(
    frame: GlassMeltUniforms?,
    slot: SoftGlassProgramSlot,
) {
    val neighbors = frame?.neighbors
    val count = (neighbors?.size ?: 0).coerceAtMost(slot.capacity)
    setFloat("uMeltCount", count.toFloat())
    setFloat4(
        "uSelfXform",
        frame?.selfScaleX ?: 1f,
        frame?.selfScaleY ?: 1f,
        frame?.selfDistScale ?: 1f,
        0f,
    )
    val activeMask = (1 shl count) - 1
    if (!slot.neighborInitialized || activeMask != 0 || slot.neighborActiveMask != 0) {
        val prevMask = slot.neighborActiveMask
        val initialized = slot.neighborInitialized
        for (i in 0 until slot.capacity) {
            val n = neighbors?.getOrNull(i)
            if (i < count && n != null) {
                setFloat4(meltBoxUniformNames[i], n.centerX, n.centerY, n.halfWidth, n.halfHeight)
                setFloat4(
                    meltShapeUniformNames[i],
                    n.cornerRadius.coerceAtLeast(0f),
                    n.softness.coerceAtLeast(1e-3f),
                    if (n.above) 1f else 0f,
                    n.engagement,
                )
                setFloat4(meltXformUniformNames[i], n.scaleX, n.scaleY, n.distScale, 0f)
                val g = n.geometry
                if (g.size >= 28 && slot.neighborGeometryRefs[i] !== g) {
                    setFloat4(nearAUniformNames[i], g[0], g[1], g[2], g[3])
                    setFloat4(nearBUniformNames[i], g[4], g[5], g[6], g[7])
                    setFloat4(nearCUniformNames[i], g[8], g[9], g[10], g[11])
                    setFloat4(nearDUniformNames[i], g[12], g[13], g[14], g[15])
                    setFloat4(nearEUniformNames[i], g[16], g[17], g[18], g[19])
                    setFloat4(nearFUniformNames[i], g[20], g[21], g[22], g[23])
                    setFloat4(nearGUniformNames[i], g[24], g[25], g[26], g[27])
                    slot.neighborGeometryRefs[i] = g
                }
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                setFloat4(meltBoxUniformNames[i], 0f, 0f, 1f, 1f)
                setFloat4(meltShapeUniformNames[i], 0f, 1f, 0f, 0f)
                setFloat4(meltXformUniformNames[i], 1f, 1f, 1f, 0f)
            }
        }
        slot.neighborInitialized = true
        slot.neighborActiveMask = activeMask
    }
    val drops = frame?.drops
    val dropCount = (drops?.size ?: 0).coerceAtMost(4)
    setFloat("uDropCount", dropCount.toFloat())
    val dropMask = (1 shl dropCount) - 1
    if (!slot.dropInitialized || dropMask != 0 || slot.dropActiveMask != 0) {
        val prevMask = slot.dropActiveMask
        val initialized = slot.dropInitialized
        for (i in 0 until 4) {
            val d = drops?.getOrNull(i)
            if (i < dropCount && d != null) {
                setFloat4(
                    dropUniformNames[i],
                    d.x,
                    d.y,
                    d.radius.coerceAtLeast(0f),
                    d.softness.coerceAtLeast(1e-3f),
                )
                setFloat4(
                    dropRUniformNames[i],
                    d.radiusX.coerceAtLeast(0f),
                    d.radiusY.coerceAtLeast(0f),
                    0f,
                    0f,
                )
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                setFloat4(dropUniformNames[i], 0f, 0f, 0f, 0f)
                setFloat4(dropRUniformNames[i], 0f, 0f, 0f, 0f)
            }
        }
        slot.dropInitialized = true
        slot.dropActiveMask = dropMask
    }
    if (slot.capacity > 0) setFloat("uMeltFade", frame?.fadePx ?: 0f)
}

/**
 * 半径吃掉短边一半时走胶囊拓扑（见 [Continuity.createRoundedRectanglePathSegments]），
 * 端头不是四个角，光学层改用 [G2CapsuleField] 的端头场。
 */
internal fun isCapsule(radiusPx: Float, width: Float, height: Float): Boolean =
    radiusPx > 0f && radiusPx * 2f >= minOf(width, height) - 0.01f

/** 样式派生的 uniform；只在样式对象变化时重灌。 */
private fun GlassShaderProgram.applyStyleUniforms(style: SoftGlassStyle) {
    val edgePx = style.edgeWidth
    setFloat("uEdgePx", edgePx)
    setFloat("uInvEdgePow", 1f / style.edgePow.coerceAtLeast(0.05f))
    val ld = style.lightDirection
    setFloat3("uLightDir", ld.first, ld.second, ld.third)
    val cosA = cos(style.lightAngleRange * PI.toFloat() * 0.5f)
    setFloat("uAngleK", 0.5f / sqrt((1f - cosA).coerceAtLeast(1e-6f)))
    setFloat("uLightIntensity", style.lightIntensity)
    setFloat("uLightOpposite", style.lightOppositeIntensity)
    setFloat("uBackdropGain", style.backdropGain)
    setFloat("uColorPow", style.colorPow)
    setFloat("uAlpha", style.alpha)
}

private fun GlassShaderProgram.applySamplingUniforms(
    backdrop: SoftGlassBackdrop,
    levelA: Int,
    levelB: Int,
) {
    val levels = backdrop.levels
    val baseWidth = levels[0].width.toFloat().coerceAtLeast(1f)
    val baseHeight = levels[0].height.toFloat().coerceAtLeast(1f)
    val a = levels[levelA.coerceIn(0, levels.lastIndex)]
    val b = levels[levelB.coerceIn(0, levels.lastIndex)]
    val coarse = levels.last()
    setSampler("uWallpaperA", a)
    setSampler("uWallpaperB", b)
    setSampler("uWallpaperCoarse", coarse)
    setFloat2("uTexSizeA", a.width.toFloat(), a.height.toFloat())
    setFloat2("uTexSizeB", b.width.toFloat(), b.height.toFloat())
    setFloat2("uTexSizeCoarse", coarse.width.toFloat(), coarse.height.toFloat())
    setFloat2("uLevelScaleA", a.width / baseWidth, a.height / baseHeight)
    setFloat2("uLevelScaleB", b.width / baseWidth, b.height / baseHeight)
    setFloat2("uLevelScaleCoarse", coarse.width / baseWidth, coarse.height / baseHeight)
}

private fun GlassShaderProgram.applyBodyUniforms(
    style: SoftGlassStyle,
    density: Float,
    liquid: Boolean,
) {
    applyStyleUniforms(style)
    val refractionScale = style.refractionScale.coerceAtLeast(0f)
    setFloat("uEdgePow", style.edgePow.coerceAtLeast(0.05f))
    setFloat("uThicknessPx", style.thickness * refractionScale)
    setFloat("uReflectOffsetPx", if (refractionScale > 0f) style.reflectOffset else 0f)
    if (liquid) {
        // 液态玻璃只替换折射位移场；lens 以 dp 计，按 density 换算 px，带高封顶在 inner 边界内
        val lens = style.liquidLens
        val liquidOn = style.liquidRefraction && refractionScale > 0f
        val liquidInnerX = if (liquidOn) liquidBandLimitRatio(style.edgePow) else 0f
        val liquidHeight = (lens.refractionHeight.value * density)
            .coerceAtMost(liquidInnerX * style.edgeWidth)
            .coerceAtLeast(1f)
        setFloat4(
            "uLiquid0",
            if (liquidOn) 1f else 0f,
            liquidHeight,
            lens.refractionAmount.value * density * refractionScale,
            if (lens.depthEffect) 1f else 0f,
        )
        setFloat4(
            "uLiquid1",
            lens.chromaticAberration.coerceAtLeast(0f),
            liquidInnerX,
            0f,
            0f,
        )
    }
    setFloat("uIOR", style.refractIOR)
    setFloat("uReflStrength", style.reflectionStrength)
    setFloat("uReflLighten", style.reflectionLighten)
    setFloat("uInnerBottom", style.innerBottom)
    setFloat("uEdgeHighlight", if (style.edgeHighlight) 1f else 0f)
    setFloat("uLightFalloff", style.edgeLightFalloff.coerceIn(0f, 1f))
    setFloat("uUnshade", style.unshade)
    setFloat("uUsePowGate", if (style.usePowGate) 1f else 0f)
    val edgePx = style.edgeWidth.coerceAtLeast(1f)
    setFloat("uNmlZAAThreshold", smooth5Vertical(3f / edgePx))
    setFloat("uHit", if (style.hit) 1f else 0f)
    val gc = style.glassColor
    setFloat4("uGlassColor", gc.red, gc.green, gc.blue, style.glassColorMix)
    setFloat("uDebug", style.debugView.toFloat())
    setFloat("uDarker", style.darker)
    val dc = style.darkerColor
    setFloat3("uDarkerColor", dc.red, dc.green, dc.blue)
    setFloat2("uDarkerRange", style.darkerRange.first, style.darkerRange.second)
    val lc = style.luminanceValues
    setFloat4(
        "uLuminance",
        lc.getOrElse(0) { 0f },
        lc.getOrElse(1) { 0f },
        lc.getOrElse(2) { 0f },
        lc.getOrElse(3) { 1f },
    )
    setFloat("uLuminanceAmount", style.luminanceAmount)
    setFloat("uSaturation", style.saturation)
    setFloat("uBrightness", style.brightness)
    setFloat("uBgSat", style.bgColorSaturation)
    setFloat("uBgBri", style.bgColorBrightness)
    setFloat("uInnerWhite", style.innerColorWhite)
    setFloat("uInnerMix", style.innerColorMix)
    setFloat("uBodyDensity", style.bodyDensity.coerceIn(0f, 1f))
    setFloat("uBurn", style.burn)
}
