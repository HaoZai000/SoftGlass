package com.haooz.softglass.glass

import com.haooz.softglass.GlassEnvironment
import com.haooz.softglass.internal.LiveShaderBuildScope
import com.haooz.softglass.internal.LiveShaderVariant
import com.haooz.softglass.platform.GlassRuntimeShader
import com.haooz.softglass.shape.G2FieldCache
import kotlin.math.cos
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sqrt

/** σ（屏幕 px）→ Compose BlurEffect 半径；两条采样路的模糊量单位不同。 */
fun glassBlurRadiusForSigma(sigmaPx: Float): Float =
    if (!sigmaPx.isFinite() || sigmaPx <= 0.5f) 0f else (sigmaPx - 0.5f) / 0.57735f

internal fun smooth5Vertical(x: Float): Float {
    var t = 0.5f + 0.5f * sqrt(x.coerceIn(0f, 1f))
    t = t.coerceIn(0f, 1f)
    t = t * t * t * (t * (t * 6f - 15f) + 10f)
    return (t - 0.5f) * 2f
}

/**
 * 折射带允许的最大深度（占 `edgeWidth` 的比例），即 shader 中 `inner` 的切换点。
 *
 * `inner` 判定为 `pow(1 - circle, edgePow) <= 1e-6`，edgePow = 4 时约 x = 0.564。
 * 液态带越过此点会被切到内区分支，边界留下折射硬边，带高须卡在此距离内。
 */
internal fun liquidBandLimitRatio(edgePow: Float): Float {
    val exponent = -6.0 / edgePow.coerceAtLeast(0.05f).toDouble()
    val aInner = 10.0.pow(exponent).toFloat()
    val target = 1f - aInner
    var lo = 0f
    var hi = 1f
    repeat(24) {
        val mid = (lo + hi) * 0.5f
        if (smooth5Vertical(mid) < target) lo = mid else hi = mid
    }
    return ((lo + hi) * 0.5f).coerceAtMost(0.85f)
}

/** 把样式灌入实时录制版 shader；尺寸与圆角由调用方按当前布局传入。
 *
 * @param width 面板（节点）宽度。
 * @param height 面板（节点）高度，同 [width]。
 * @param shapeRectPx 面板在采样层里的矩形；省略即按 [width]/[height] + [padding] 推出来。
 * @param padding 效果链外扩量。效果链带模糊时采样层会比节点大一圈。
 */
fun GlassRuntimeShader.applySoftGlass(
    style: SoftGlassStyle,
    width: Float,
    height: Float,
    radiusPx: Float? = null,
    shapeRectPx: FloatArray? = null,
    density: Float = GlassEnvironment.density,
    padding: Float = LiveShaderBuildScope.panelPadding,
) {
    if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return
    // 外扩按整像素落地，与 DrawBackdrop 里建采样层时同一口径
    val pad = padding.coerceAtLeast(0f).toInt().toFloat()
    // 面板在采样层里的矩形：没外扩时就是整层，外扩后贴在中间
    val rect = shapeRectPx?.takeIf { it.size >= 4 }
    val shapeLeft = rect?.get(0) ?: pad
    val shapeTop = rect?.get(1) ?: pad
    val shapeRight = rect?.get(2) ?: (pad + width)
    val shapeBottom = rect?.get(3) ?: (pad + height)
    val half = minOf(shapeRight - shapeLeft, shapeBottom - shapeTop).coerceAtLeast(1f) * 0.5f
    val edgePx = style.edgeWidth
    val refractionOn = style.refractionScale > 0f

    setFloatUniform("uShapeRect", shapeLeft, shapeTop, shapeRight, shapeBottom)
    val r = (radiusPx ?: half).coerceIn(0f, half)
    // 记下 shader 实际用的 G2 圆角：融球时邻居要拿同一份几何，字段数值才能逐位一致
    LiveShaderBuildScope.recordAppliedRadius(r)
    val shapeW = shapeRight - shapeLeft
    val shapeH = shapeBottom - shapeTop
    // 角部控制点与裁剪 Path 同源，shader 只读这组数，不自带圆角定义
    setFloatUniform("uCapsule", if (isCapsule(r, shapeW, shapeH)) 1f else 0f)
    val geom = G2FieldCache.corner(r, shapeW, shapeH)
    setFloatUniform("uExt", geom.extentUniform)
    setFloatUniform("uBezA", geom.bezierAUniform)
    setFloatUniform("uBezB", geom.bezierBUniform)
    setFloatUniform("uEnds", geom.endsUniform)
    setFloatUniform("uArc", geom.arcUniform)
    val cap = G2FieldCache.capsule(shapeW, shapeH)
    setFloatUniform("uCapEdge", cap.edgeUniform)
    setFloatUniform("uCapR", cap.radiusUniform)
    setFloatUniform("uCapAxis", cap.axisUniform)
    setFloatUniform("uCapBez", cap.bezierUniform)
    setFloatUniform("uCapA", cap.arcStartUniform)

    // 液态玻璃只替换折射位移场；lens 以 dp 计，按 density 换算 px，带高封顶在 inner 边界内。
    // 标量配置合并进 uCfg0..6 / uLiquid0..1：Android RuntimeShader 的 uniform 数有上限。
    val lens = style.liquidLens
    val liquidOn = style.liquidRefraction && refractionOn
    val liquidInnerX = if (liquidOn) liquidBandLimitRatio(style.edgePow) else 0f
    val liquidHeight = (lens.refractionHeight.value * density)
        .coerceAtMost(liquidInnerX * style.edgeWidth)
        .coerceAtLeast(1f)
    val liquidAmount = lens.refractionAmount.value * density * style.refractionScale.coerceAtLeast(0f)
    setFloatUniform(
        "uLiquid0",
        if (liquidOn) 1f else 0f,
        liquidHeight,
        liquidAmount,
        if (lens.depthEffect) 1f else 0f,
    )
    setFloatUniform(
        "uLiquid1",
        lens.chromaticAberration.coerceAtLeast(0f),
        liquidInnerX,
        0f,
        0f,
    )
    setFloatUniform(
        "uCfg0",
        edgePx,
        style.edgePow,
        1f / style.edgePow.coerceAtLeast(0.05f),
        style.thickness * style.refractionScale,
    )
    setFloatUniform(
        "uCfg1",
        if (refractionOn) style.reflectOffset else 0f,
        style.refractIOR,
        style.reflectionStrength,
        style.reflectionLighten,
    )
    setFloatUniform(
        "uCfg2",
        style.colorPow,
        style.alpha,
        style.innerBottom,
        if (style.edgeHighlight) 1f else 0f,
    )
    val ld = style.lightDirection
    setFloatUniform("uLightDir", ld.first, ld.second, ld.third)
    val cosA = cos(style.lightAngleRange * PI.toFloat() * 0.5f)
    val angleK = 0.5f / sqrt((1f - cosA).coerceAtLeast(1e-6f))
    setFloatUniform(
        "uCfg3",
        style.edgeLightFalloff.coerceIn(0f, 1f),
        angleK,
        style.lightIntensity,
        style.lightOppositeIntensity,
    )
    setFloatUniform(
        "uCfg4",
        smooth5Vertical(3f / edgePx.coerceAtLeast(1f)),
        style.darker,
        style.luminanceAmount,
        style.saturation,
    )
    setFloatUniform(
        "uCfg5",
        style.brightness,
        style.bgColorSaturation,
        style.bgColorBrightness,
        style.innerColorWhite,
    )
    setFloatUniform(
        "uCfg6",
        style.innerColorMix,
        style.burn,
        style.unshade,
        if (style.usePowGate) 1f else 0f,
    )
    setFloatUniform("uDarkerColor", style.darkerColor.red, style.darkerColor.green, style.darkerColor.blue)
    setFloatUniform("uDarkerRange", style.darkerRange.first, style.darkerRange.second)
    val lc = style.luminanceValues
    setFloatUniform(
        "uLuminance",
        lc.getOrElse(0) { 0f },
        lc.getOrElse(1) { 0f },
        lc.getOrElse(2) { 0f },
        lc.getOrElse(3) { 1f },
    )
    setFloatUniform("uBodyDensity", style.bodyDensity.coerceIn(0f, 1f))
    val gc = style.glassColor
    setFloatUniform("uGlassColor", gc.red, gc.green, gc.blue, style.glassColorMix)

    val appearance = if (LiveShaderBuildScope.shareAppearance) style.toGlassMeltAppearance() else null
    if (appearance != null) LiveShaderBuildScope.recordAppliedAppearance(appearance)

    // 融球：不在融球组且没有水滴时 frame 为 null，uniform 全部归零，shader 走原路径。
    // 融球开启时 uMeltBleed = 采样层外扩量，允许桥面 / 水滴采到面板外那一圈真实内容。
    val shaderVariant = LiveShaderBuildScope.shaderVariant
    when (shaderVariant) {
        LiveShaderVariant.PLAIN -> applyPlainGlassUniforms()
        LiveShaderVariant.SELF_LIGHT -> applySelfLightUniforms(LiveShaderBuildScope.meltFrame?.selfLight)
        else -> {
            val meltFrame = LiveShaderBuildScope.meltFrame
            applyMeltUniforms(
                meltFrame,
                bleedPx = if (meltFrame != null) pad else 0f,
                selfAppearance = appearance,
                neighborCapacity = shaderVariant.neighborSlots,
                supportsLookSame = shaderVariant != LiveShaderVariant.CUSTOM,
            )
        }
    }
}

/**
 * 实时路径的常规入口
 *
 * @param panelWidth 面板宽（节点尺寸）
 * @param panelHeight 面板高（节点尺寸）
 * @param padding 效果链算出的外扩，直接传 `GlassEffectScope.padding`
 */
fun GlassRuntimeShader.applySoftGlassLive(
    style: SoftGlassStyle,
    panelWidth: Float,
    panelHeight: Float,
    padding: Float,
    radiusPx: Float? = null,
    density: Float = GlassEnvironment.density,
) {
    applySoftGlass(
        style = style,
        width = panelWidth,
        height = panelHeight,
        radiusPx = radiusPx,
        density = density,
        padding = padding,
    )
}
