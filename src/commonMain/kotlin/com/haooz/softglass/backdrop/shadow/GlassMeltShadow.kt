package com.haooz.softglass.backdrop.shadow

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.haooz.softglass.glass.GLASS_MELT
import com.haooz.softglass.glass.GLASS_SDF
import com.haooz.softglass.glass.GlassMeltUniforms
import com.haooz.softglass.glass.applyMeltUniforms
import com.haooz.softglass.internal.blur
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.meltCornerRadiusPx
import com.haooz.softglass.melt.nextGlassMeltToken
import com.haooz.softglass.melt.packNeighborGeometry
import com.haooz.softglass.platform.GlassRuntimeShader
import com.haooz.softglass.platform.GlassShaderRegistry
import com.haooz.softglass.platform.asComposeShader
import com.haooz.softglass.platform.isRuntimeShaderSupported

/**
 * 融球感知的玻璃投影入口。
 *
 * 没有邻居 / 水滴时直接调用 [drawShadow]，与改造前的 `drawBehind` 逐笔一致。
 * 参与融球时把阴影单独录一层，再用玻璃本体相同的 G2 + smooth-min 场通过 `DstIn` 扣掉真实材质，
 * 因此邻居、桥面都不会被后画的阴影盖住，也不会越过材质轮廓产生白圈。
 */
fun Modifier.glassMeltShadow(
    binding: GlassMeltBinding?,
    glassShape: () -> Shape,
    padding: Dp = 32.dp,
    bud: GlassBudState? = null,
    drawShadow: DrawScope.() -> Unit,
): Modifier = this then GlassMeltShadowElement(binding, glassShape, padding, bud, drawShadow)

/**
 * 声明式玻璃投影：阴影形状默认跟随玻璃，也可单独传入旧投影使用的形状。
 * 绘制位置与原来的 `drawBehind` 相同，因此不改变控件的缩放、透明度与动画时序。
 */
fun Modifier.glassShadow(
    binding: GlassMeltBinding?,
    glassShape: () -> Shape,
    shadowShape: (() -> Shape)? = null,
    radius: Dp,
    color: Color,
    offset: DpOffset = DpOffset.Zero,
    inset: Dp = 0.dp,
    cornerRadius: Dp? = null,
    spread: Dp = 0.dp,
    scaleX: (Size) -> Float = { 1f },
    scaleY: (Size) -> Float = { 1f },
    padding: Dp = 32.dp,
    bud: GlassBudState? = null,
): Modifier {
    val roundedShape = cornerRadius?.let { radius -> { InsetRoundedRectShape(inset, radius) } }
    val outlineShape = shadowShape ?: roundedShape ?: glassShape
    return glassMeltShadow(binding, glassShape, padding, bud) {
        val outline = outlineShape().createOutline(size, layoutDirection, this)
        val paint = Paint().apply {
            this.color = color
            blur(radius.toPx())
        }
        val spreadPx = spread.toPx()
        val pad = padding.toPx()
        val canvas = drawContext.canvas
        canvas.saveLayer(Rect(-pad, -pad, size.width + pad, size.height + pad), Paint())
        scale(scaleX(size), scaleY(size), pivot = center) {
            translate(offset.x.toPx(), offset.y.toPx()) {
                drawShadowOutline(outline, spreadPx, paint)
            }
            // 与底栏 ShadowNode 一致：模糊完整轮廓后清掉原始轮廓内部。
            canvas.drawOutline(outline, glassShadowClearPaint)
        }
        canvas.restore()
    }
}

private val glassShadowClearPaint = Paint().apply { blendMode = BlendMode.Clear }

/** 外扩用于恢复出现动画的扩散感；圆角与矩形都在原轮廓基础上同步扩。 */
private fun DrawScope.drawShadowOutline(outline: Outline, spread: Float, paint: Paint) {
    if (spread <= 0f) {
        drawContext.canvas.drawOutline(outline, paint)
        return
    }
    when (outline) {
        is Outline.Rounded -> {
            val r = outline.roundRect
            drawContext.canvas.drawRoundRect(
                r.left - spread,
                r.top - spread,
                r.right + spread,
                r.bottom + spread,
                r.topLeftCornerRadius.x + spread,
                r.topLeftCornerRadius.y + spread,
                paint,
            )
        }

        is Outline.Rectangle -> {
            val r = outline.rect
            drawContext.canvas.drawRoundRect(
                r.left - spread,
                r.top - spread,
                r.right + spread,
                r.bottom + spread,
                spread,
                spread,
                paint,
            )
        }

        is Outline.Generic -> drawContext.canvas.drawOutline(outline, paint)
    }
}

private data class InsetRoundedRectShape(
    val inset: Dp,
    val radius: Dp,
) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val pad = with(density) { inset.toPx() }
        val left = pad.coerceAtMost(size.width * 0.5f)
        val top = pad.coerceAtMost(size.height * 0.5f)
        val rect = Rect(left, top, (size.width - left).coerceAtLeast(left), (size.height - top).coerceAtLeast(top))
        val r = with(density) { radius.toPx() }.coerceIn(0f, minOf(rect.width, rect.height) * 0.5f)
        return Outline.Rounded(RoundRect(rect, CornerRadius(r, r)))
    }
}

private data class GlassMeltShadowElement(
    val binding: GlassMeltBinding?,
    val glassShape: () -> Shape,
    val padding: Dp,
    val bud: GlassBudState?,
    val drawShadow: DrawScope.() -> Unit,
) : ModifierNodeElement<GlassMeltShadowNode>() {
    override fun create() = GlassMeltShadowNode(binding, glassShape, padding, bud, drawShadow)

    override fun update(node: GlassMeltShadowNode) {
        node.binding = binding
        node.glassShape = glassShape
        node.padding = padding
        node.bud = bud
        node.drawShadow = drawShadow
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "glassMeltShadow"
        properties["binding"] = binding
        properties["padding"] = padding
    }
}

private class GlassMeltShadowNode(
    var binding: GlassMeltBinding?,
    var glassShape: () -> Shape,
    var padding: Dp,
    var bud: GlassBudState?,
    var drawShadow: DrawScope.() -> Unit,
) : DrawModifierNode, Modifier.Node() {

    private val token = nextGlassMeltToken()
    private var maskShader: GlassRuntimeShader? = null
    private val layerPaint = Paint()
    private val maskPaint = Paint().apply { blendMode = BlendMode.DstIn }

    override fun ContentDrawScope.draw() {
        val activeBinding = binding
        val frame = if (activeBinding != null && isRuntimeShaderSupported()) {
            buildMaskFrame(activeBinding, size)
        } else {
            null
        }
        if (frame == null) {
            drawShadow(this)
            drawContent()
            return
        }

        val density = density
        val pad = padding.toPx()
        val bounds = Rect(-pad, -pad, size.width + pad, size.height + pad)
        val canvas = drawContext.canvas
        canvas.saveLayer(bounds, layerPaint)
        drawShadow(this)

        val rect = activeBinding!!.entry.currentRect()
        val glassWidth = (rect?.localHx ?: 0f) * 2f
        val glassHeight = (rect?.localHy ?: 0f) * 2f
        if (rect != null && glassWidth > 1f && glassHeight > 1f) {
            val glassLeft = (size.width - glassWidth) * 0.5f
            val glassTop = (size.height - glassHeight) * 0.5f
            val shader = configureShader(activeBinding, frame, density, glassWidth, glassHeight, glassLeft, glassTop)
            maskPaint.shader = shader.asComposeShader()
            canvas.drawRect(bounds, maskPaint)
        }
        canvas.restore()
        drawContent()
    }

    private fun ContentDrawScope.buildMaskFrame(binding: GlassMeltBinding, size: Size): GlassMeltUniforms? {
        if (!(size.width > 0f) || !(size.height > 0f)) return null
        val rect = binding.entry.currentRect() ?: return null
        val neighbors = binding.neighbors(rect, density)
        val drops = bud?.frameDrops().orEmpty()
        if (neighbors.isEmpty() && drops.isEmpty()) return null
        return GlassMeltUniforms(
            neighbors = neighbors,
            drops = drops,
            fadePx = 1.5f * density,
            selfScaleX = rect.sx,
            selfScaleY = rect.sy,
            selfDistScale = 0.5f * (rect.sx + rect.sy),
        )
    }

    private fun configureShader(
        binding: GlassMeltBinding,
        frame: GlassMeltUniforms,
        density: Float,
        glassWidth: Float,
        glassHeight: Float,
        left: Float,
        top: Float,
    ): GlassRuntimeShader {
        val shader = maskShader ?: GlassShaderRegistry.obtain(
            "$GLASS_MELT_SHADOW_KEY#$token",
            GLASS_MELT_SHADOW_SHADER,
        ).also { maskShader = it }
        shader.applyMeltUniforms(frame, bleedPx = 0f)
        val radius = glassShape().meltCornerRadiusPx(
            Size(glassWidth, glassHeight),
            Density(density),
        )
        shader.uploadSelfGeometry(radius, glassWidth, glassHeight)
        shader.setFloatUniform("uShadowRect", left, top, left + glassWidth, top + glassHeight)
        shader.setFloatUniform(
            "uShadowReach",
            (binding.registry.config.reach.value * density) + 2f,
        )
        shader.setFloatUniform("uShadowFeather", 0.75f)
        return shader
    }
}

private const val GLASS_MELT_SHADOW_KEY = "softglass.glass-melt-shadow.v1"

private val GLASS_MELT_SHADOW_SHADER = GLASS_SDF + GLASS_MELT + """
uniform float4 uShadowRect;
uniform float uShadowReach;
uniform float uShadowFeather;

half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShadowRect.zw - uShadowRect.xy, float2(1.0));
    float2 p = fragCoord - (uShadowRect.xy + uShadowRect.zw) * 0.5;
    float2 nrm;
    float sd;
    if (uMeltCount > 0.5 || uDropCount > 0.5) {
        float4 aw;
        float selfSd;
        float4 nearSide;
        float lightWs;
        float4 lightAw;
        sd = glassMeltField(p, shapeSize * 0.5, uShadowReach, nrm, aw, selfSd, nearSide, lightWs, lightAw);
    } else {
        sd = glassSd(p, shapeSize * 0.5, uShadowReach, nrm);
    }
    float outside = smoothstep(-uShadowFeather, uShadowFeather, sd);
    return half4(0.0, 0.0, 0.0, outside);
}
"""

private fun GlassRuntimeShader.uploadSelfGeometry(radius: Float, width: Float, height: Float) {
    val g = packNeighborGeometry(radius, width, height)
    setFloatUniform("uExt", g[0], g[1])
    setFloatUniform("uBezA", g[2], g[3], g[4], g[5])
    setFloatUniform("uBezB", g[6], g[7], g[8], g[9])
    setFloatUniform("uEnds", g[10], g[11], g[12], g[13])
    setFloatUniform("uArc", g[14], g[15], g[16], g[17])
    setFloatUniform("uCapsule", g[18])
    setFloatUniform("uCapEdge", g[19])
    setFloatUniform("uCapR", g[20])
    setFloatUniform("uCapAxis", g[21])
    setFloatUniform("uCapA", g[22], g[23])
    setFloatUniform("uCapBez", g[24], g[25], g[26], g[27])
}
