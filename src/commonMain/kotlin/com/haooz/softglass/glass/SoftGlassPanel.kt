package com.haooz.softglass.glass

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.platform.GlassBlend
import com.haooz.softglass.platform.GlassShaderProgram
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 已编译程序 + 上一次灌入的 uniform 快照。
 *
 * 按采样源（[keyBackdrop]）分槽，不按尺寸分：程序只由 SkSL 源码决定，尺寸与圆角
 * 是逐绘制 uniform。同一页面的所有面板共用一份程序。
 */
private class SoftGlassProgramSlot(val keyBackdrop: SoftGlassBackdrop) {
    val program: GlassShaderProgram = GlassShaderProgram(SOFT_GLASS_BODY_SHADER)

    /** 上一次灌入的样式；为 null 表示还没灌过整套 uniform。 */
    var appliedStyle: SoftGlassStyle? = null
    var levelA = Int.MIN_VALUE
    var levelB = Int.MIN_VALUE
}

/**
 * 按采样源共享已编译程序。
 *
 * 早先按 `(宽, 高, 圆角)` 分键缓存，可是尺寸 / 圆角本来就是逐绘制的 uniform，
 * 程序与它们无关。键里带尺寸的代价是：任何「尺寸在动画中变化」的面板（拖拽落点
 * 高亮的弹簧、展开动效）每帧都取不到缓存 → 每帧编译一次 SkSL；而且 FIFO 淘汰会
 * 把整页卡片已编译的程序一起挤掉，动画结束后再集体重编译一轮。
 *
 * 现在尺寸 / 圆角走 [applySizeAndRadius] 逐帧写入。分槽键用采样源的**引用**：
 * 一个页面/一层浮层只有一份采样源，所以既不会跨页互相覆盖 uniform，也不会在
 * 动画期间新增槽位。
 */
private object SoftGlassPrograms {
    private const val MAX_SLOTS = 4
    private val slots = ArrayList<SoftGlassProgramSlot>(MAX_SLOTS)
    private var unavailable = false

    fun obtain(backdrop: SoftGlassBackdrop): SoftGlassProgramSlot? {
        if (unavailable) return null
        slots.firstOrNull { it.keyBackdrop === backdrop }?.let {
            // 命中时挪到末尾：策略上等价 LRU，避免活跃页面被新页面挤掉
            slots.remove(it)
            slots.add(it)
            return it
        }
        val slot = runCatching { SoftGlassProgramSlot(backdrop) }
            .onFailure { unavailable = true }
            .getOrNull()
            ?: return null
        if (slots.size >= MAX_SLOTS) slots.removeAt(0)
        slots.add(slot)
        return slot
    }
}

/** 为单个面板绘制柔光玻璃；逐帧只更新 `uOrigin` / `uTexMap` / `uBlendT`。 */
fun Modifier.softGlass(
    backdrop: SoftGlassBackdrop?,
    styleProvider: () -> SoftGlassStyle,
    density: Density,
    origin: () -> Offset,
    texMapProvider: () -> FloatArray,
    circle: Boolean = false,
    radiusPx: Float? = null,
    redraw: () -> Unit = {},
): Modifier = drawWithCache {
    val sizePx = IntSize(size.width.roundToInt(), size.height.roundToInt())
    val rawRadius = when {
        circle -> minOf(size.width, size.height) * 0.5f
        radiusPx != null -> radiusPx
        else -> styleProvider().cornerRadius.value * density.density
    }
    val glassRadius = rawRadius.coerceIn(0f, minOf(size.width, size.height) * 0.5f)
    val surfaceBackdrop = backdrop

    onDrawBehind {
        redraw()

        val slot = if (surfaceBackdrop != null && sizePx.width > 0) {
            SoftGlassPrograms.obtain(surfaceBackdrop)
        } else null

        if (slot == null || surfaceBackdrop == null) {
            drawRect(Color.White.copy(alpha = 0.14f))
            return@onDrawBehind
        }
        val style = styleProvider()
        val texMap = texMapProvider()
        val levels = surfaceBackdrop.levelPair(style.smallBlurRadius * texMap[0])
        val o = origin()

        // 逐绘制写入：面板尺寸/圆角随动画变化也不会引起任何重编译
        slot.program.applySizeAndRadius(sizePx, glassRadius)

        if (slot.appliedStyle != style ||
            slot.levelA != levels.a || slot.levelB != levels.b
        ) {
            val ok = runCatching {
                slot.program.applyBodyUniforms(
                    backdrop = surfaceBackdrop,
                    style = style,
                    levelA = levels.a,
                    levelB = levels.b,
                    density = density.density,
                )
            }.isSuccess
            if (!ok) {
                drawRect(Color.White.copy(alpha = 0.14f))
                return@onDrawBehind
            }
            slot.appliedStyle = style
            slot.levelA = levels.a
            slot.levelB = levels.b
        }
        slot.program.setFloat2("uOrigin", o.x, o.y)
        slot.program.setFloat4("uTexMap", texMap[0], texMap[1], texMap[2], texMap[3])
        slot.program.setFloat("uBlendT", levels.t)
        drawIntoCanvas { canvas ->
            slot.program.draw(canvas, size.width, size.height, GlassBlend.NORMAL)
        }
    }
}

/**
 * 逐绘制写入的几何 uniform。
 *
 * 单独拆出来是这套缓存能退化成单份程序的前提：尺寸与圆角随动画变化时只需重写
 * 这几个值，不必重新编译着色器。
 */
private fun GlassShaderProgram.applySizeAndRadius(
    panelSize: IntSize,
    radiusPx: Float,
) {
    setFloat2("uSize", panelSize.width.toFloat(), panelSize.height.toFloat())
    setFloat4("uCornerRadii", radiusPx, radiusPx, radiusPx, radiusPx)
}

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
    val a = levels[levelA.coerceIn(0, levels.lastIndex)]
    val b = levels[levelB.coerceIn(0, levels.lastIndex)]
    val coarse = levels.last()

    setSampler("uWallpaperA", a)
    setSampler("uWallpaperB", b)
    setSampler("uWallpaperCoarse", coarse)

    setFloat2("uTexSizeA", a.width.toFloat(), a.height.toFloat())
    setFloat2("uTexSizeB", b.width.toFloat(), b.height.toFloat())
    setFloat2("uTexSizeCoarse", coarse.width.toFloat(), coarse.height.toFloat())
    setFloat("uLevelScaleA", a.width / baseWidth)
    setFloat("uLevelScaleB", b.width / baseWidth)
    setFloat("uLevelScaleCoarse", coarse.width / baseWidth)
}

private fun GlassShaderProgram.applyBodyUniforms(
    backdrop: SoftGlassBackdrop,
    style: SoftGlassStyle,
    levelA: Int,
    levelB: Int,
    density: Float,
) {
    applyStyleUniforms(style)
    applySamplingUniforms(backdrop, levelA, levelB)

    val refractionScale = style.refractionScale.coerceAtLeast(0f)
    setFloat("uEdgePow", style.edgePow.coerceAtLeast(0.05f))
    setFloat("uThicknessPx", style.thickness * refractionScale)
    setFloat("uReflectOffsetPx", if (refractionScale > 0f) style.reflectOffset else 0f)
    // 液态玻璃：只换折射的位移场；lens 是 dp 口径，按 density 换成屏幕 px，带高封顶在 inner 边界内
    val lens = style.liquidLens
    val liquidOn = style.liquidRefraction && refractionScale > 0f
    val liquidInnerX = liquidBandLimitRatio(style.edgePow)
    setFloat("uLiquid", if (liquidOn) 1f else 0f)
    setFloat(
        "uLiquidHeightPx",
        (lens.refractionHeight.value * density)
            .coerceAtMost(liquidInnerX * style.edgeWidth)
            .coerceAtLeast(1f),
    )
    setFloat("uLiquidAmountPx", lens.refractionAmount.value * density * refractionScale)
    setFloat("uLiquidDepth", if (lens.depthEffect) 1f else 0f)
    setFloat("uLiquidDispersion", lens.chromaticAberration.coerceAtLeast(0f))
    setFloat("uLiquidInnerX", liquidInnerX)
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
