package com.haooz.softglass.backdrop.shadow

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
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
import com.haooz.softglass.glass.applyMeltGeometryUniforms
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
import androidx.compose.foundation.shape.CornerSize
import com.haooz.softglass.shape.ContinuousRoundedRectangle
import kotlin.math.max
import kotlin.math.min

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
 *
 * [additionalShadow] 用于与主体共享同一个融球遮罩的附加投影（例如搜索框右侧水滴）；
 * 它必须和主体投影绘制在同一层里，避免重复 `saveLayer` 以及附加影子被固定 padding 裁切。
 */
fun Modifier.glassShadow(
    binding: GlassMeltBinding?,
    glassShape: () -> Shape,
    shadowShape: (() -> Shape)? = null,
    radius: Dp,
    color: Color,
    offset: DpOffset = DpOffset.Zero,
    inset: Dp = 0.dp,
    spread: Dp = 0.dp,
    scaleX: (Size) -> Float = { 1f },
    scaleY: (Size) -> Float = { 1f },
    padding: Dp = 32.dp,
    bud: GlassBudState? = null,
    additionalShadow: (DrawScope.() -> Unit)? = null,
): Modifier {
    val outlineShape = shadowShape ?: glassShape
    return glassMeltShadow(binding, glassShape, padding, bud) {
        val insetPx = inset.toPx()
        val shadowSize = Size(
            (size.width - insetPx * 2f).coerceAtLeast(0f),
            (size.height - insetPx * 2f).coerceAtLeast(0f),
        )
        val shape = outlineShape()
        val outline = shape.createOutline(shadowSize, layoutDirection, this)
        val paint = Paint().apply {
            this.color = color
            blur(radius.toPx())
        }
        val spreadPx = spread.toPx()
        val expandedOutline = shape.g2ExpandedOutline(shadowSize, spreadPx, this)
        val pad = padding.toPx()
        val canvas = drawContext.canvas
        canvas.saveLayer(Rect(-pad, -pad, size.width + pad, size.height + pad), Paint())
        scale(scaleX(size), scaleY(size), pivot = center) {
            translate(offset.x.toPx() + insetPx, offset.y.toPx() + insetPx) {
                if (expandedOutline != null) {
                    translate(-spreadPx, -spreadPx) {
                        canvas.drawOutline(expandedOutline, paint)
                    }
                } else {
                    drawShadowOutline(outline, spreadPx, paint)
                }
            }
            // 与底栏 ShadowNode 一致：模糊完整轮廓后清掉原始轮廓内部。
            translate(insetPx, insetPx) {
                canvas.drawOutline(outline, glassShadowClearPaint)
            }
        }
        canvas.restore()
        additionalShadow?.invoke(this)
    }
}

private val glassShadowClearPaint = Paint().apply { blendMode = BlendMode.Clear }

/** G2 轮廓按真实圆角半径外扩后仍由 Continuity 重新生成，避免退化为标准圆角。 */
private fun Shape.g2ExpandedOutline(size: Size, spread: Float, density: Density): Outline? {
    if (spread <= 0f || this !is ContinuousRoundedRectangle) return null
    val expandedSize = Size(size.width + spread * 2f, size.height + spread * 2f)
    val maxRadius = min(expandedSize.width, expandedSize.height) * 0.5f
    fun CornerSize.expanded(axisSize: Size): CornerSize {
        val radius = toPx(axisSize, density).coerceIn(0f, min(axisSize.width, axisSize.height) * 0.5f)
        return CornerSize((radius + spread).coerceAtMost(maxRadius))
    }
    return ContinuousRoundedRectangle(
        topStart = topStart.expanded(size),
        topEnd = topEnd.expanded(size),
        bottomEnd = bottomEnd.expanded(size),
        bottomStart = bottomStart.expanded(size),
        continuity = continuity,
    ).createOutline(expandedSize, LayoutDirection.Ltr, density)
}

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
            val cull = maskCullRect(
                frame = frame,
                width = size.width,
                height = size.height,
                reach = activeBinding.registry.config.reach.value * density + 2f,
                feather = SHADOW_FEATHER,
                bounds = bounds,
            )
            if (cull != null) canvas.drawRect(cull, maskPaint)
        }
        canvas.restore()
        drawContent()
    }

    /**
     * 遮罩需要落笔的包围盒（节点本地 px）：主体矩形 ∪ 每个邻居的矩形 ∪ 每颗水滴的包围圆，
     * 各向外放宽 `k/4` 上限（k ≤ 2×reach → 最多鼓出 reach/2）与羽化带宽，再裁到阴影层 [bounds]。
     */
    private fun maskCullRect(
        frame: GlassMeltUniforms,
        width: Float,
        height: Float,
        reach: Float,
        feather: Float,
        bounds: Rect,
    ): Rect? {
        val margin = reach * 0.5f + feather + 2f
        var left = -margin
        var top = -margin
        var right = width + margin
        var bottom = height + margin
        val sx = max(frame.selfScaleX, 1e-3f)
        val sy = max(frame.selfScaleY, 1e-3f)
        val neighbors = frame.neighbors
        for (i in neighbors.indices) {
            val n = neighbors[i]
            val cx = width * 0.5f + n.centerX / sx
            val cy = height * 0.5f + n.centerY / sy
            val hx = n.halfWidth * n.scaleX / sx + margin
            val hy = n.halfHeight * n.scaleY / sy + margin
            left = min(left, cx - hx)
            top = min(top, cy - hy)
            right = max(right, cx + hx)
            bottom = max(bottom, cy + hy)
        }
        val drops = frame.drops
        for (i in drops.indices) {
            val d = drops[i]
            val cx = width * 0.5f + d.x
            val cy = height * 0.5f + d.y
            val r = max(max(d.radiusX, d.radiusY), d.radius) + margin
            left = min(left, cx - r)
            top = min(top, cy - r)
            right = max(right, cx + r)
            bottom = max(bottom, cy + r)
        }
        left = max(left, bounds.left)
        top = max(top, bounds.top)
        right = min(right, bounds.right)
        bottom = min(bottom, bounds.bottom)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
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
        shader.applyMeltGeometryUniforms(frame)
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
        shader.setFloatUniform("uShadowFeather", SHADOW_FEATHER)
        return shader
    }
}

private const val SHADOW_FEATHER = 0.75f

private const val GLASS_MELT_SHADOW_KEY = "softglass.glass-melt-shadow.v2"

private val GLASS_MELT_SHADOW_SHADER = GLASS_SDF + GLASS_MELT + """
uniform float4 uShadowRect;
uniform float uShadowReach;
uniform float uShadowFeather;

float glassShadowDropSd(float2 p, float4 drop, float4 radii) {
    float2 r = max(radii.xy, float2(1e-3));
    float2 q = p - drop.xy;
    return (length(q / r) - 1.0) * min(r.x, r.y);
}

// 与主体同一早退：d - sd >= k 时 smooth-min 恒等于 sd，先用包围圆下界跳过整颗水滴求值。
float glassShadowDropMelt(float2 p, float sd, float4 drop, float4 radii) {
    float k = max(drop.w, 1e-3);
    float2 r = max(radii.xy, float2(1e-3));
    float2 q = p - drop.xy;
    float thresh = sd + k + max(r.x, r.y);
    if (thresh <= 0.0 || dot(q, q) >= thresh * thresh) { return sd; }
    float d = glassShadowDropSd(p, drop, radii);
    return d - sd >= k ? sd : glassMelt(d, sd, k);
}

float glassShadowSelfSd(float2 p, float2 halfSize, float reach) {
    float2 ignored;
    float sd = glassSd(p, halfSize, reach, ignored);
    if (uDropCount > 0.5) sd = glassShadowDropMelt(p, sd, uDrop0, uDropR0);
    if (uDropCount > 1.5) sd = glassShadowDropMelt(p, sd, uDrop1, uDropR1);
    if (uDropCount > 2.5) sd = glassShadowDropMelt(p, sd, uDrop2, uDropR2);
    if (uDropCount > 3.5) sd = glassShadowDropMelt(p, sd, uDrop3, uDropR3);
    return sd;
}

float glassShadowNeighborSd(float2 P, float4 box, float4 xf,
        float4 ga, float4 gb, float4 gc, float4 gd, float4 ge, float4 gf, float4 gg,
        float reach) {
    float2 S = max(abs(xf.xy), float2(1e-3));
    float D = max(xf.z, 1e-3);
    float2 q = (P - box.xy) / S;
    float2 ignored;
    float sd = glassG2Sd(q, box.zw, reach / D,
        ga.xy,
        float4(ga.zw, gb.xy),
        float4(gb.zw, gc.xy),
        float4(gc.zw, gd.xy),
        float4(gd.zw, ge.xy),
        ge.z, ge.w, gg, gf.zw, gf.x, gf.y,
        ignored);
    return sd * D;
}

// 投影只需要并集标量距离；不求梯度、材质归属、灯光权重或外观混合。
float glassMeltShadowSd(float2 p, float2 halfSize, float reach) {
    float2 S = max(abs(uSelfXform.xy), float2(1e-3));
    float D = max(uSelfXform.z, 1e-3);
    float2 P = p * S;
    float sd = glassShadowSelfSd(p, halfSize, reach / D) * D;
    if (uMeltCount > 0.5) {
        float k = max(uMeltShape0.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox0.xy, uMeltBox0.zw * max(abs(uMeltXform0.xy), float2(1e-3)) + 1.0, 0.0);
        if (rough - sd < k + 12.0) {
            float d = glassShadowNeighborSd(P, uMeltBox0, uMeltXform0,
                uNearA0, uNearB0, uNearC0, uNearD0, uNearE0, uNearF0, uNearG0, reach);
            sd = glassMelt(d, sd, k);
        }
    }
    if (uMeltCount > 1.5) {
        float k = max(uMeltShape1.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox1.xy, uMeltBox1.zw * max(abs(uMeltXform1.xy), float2(1e-3)) + 1.0, 0.0);
        if (rough - sd < k + 12.0) {
            float d = glassShadowNeighborSd(P, uMeltBox1, uMeltXform1,
                uNearA1, uNearB1, uNearC1, uNearD1, uNearE1, uNearF1, uNearG1, reach);
            sd = glassMelt(d, sd, k);
        }
    }
    if (uMeltCount > 2.5) {
        float k = max(uMeltShape2.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox2.xy, uMeltBox2.zw * max(abs(uMeltXform2.xy), float2(1e-3)) + 1.0, 0.0);
        if (rough - sd < k + 12.0) {
            float d = glassShadowNeighborSd(P, uMeltBox2, uMeltXform2,
                uNearA2, uNearB2, uNearC2, uNearD2, uNearE2, uNearF2, uNearG2, reach);
            sd = glassMelt(d, sd, k);
        }
    }
    if (uMeltCount > 3.5) {
        float k = max(uMeltShape3.y, 1e-3);
        float rough = glassRoundBox(P - uMeltBox3.xy, uMeltBox3.zw * max(abs(uMeltXform3.xy), float2(1e-3)) + 1.0, 0.0);
        if (rough - sd < k + 12.0) {
            float d = glassShadowNeighborSd(P, uMeltBox3, uMeltXform3,
                uNearA3, uNearB3, uNearC3, uNearD3, uNearE3, uNearF3, uNearG3, reach);
            sd = glassMelt(d, sd, k);
        }
    }
    return sd / D;
}

half4 main(float2 fragCoord) {
    float2 shapeSize = max(uShadowRect.zw - uShadowRect.xy, float2(1.0));
    float2 p = fragCoord - (uShadowRect.xy + uShadowRect.zw) * 0.5;
    float sd = glassMeltShadowSd(p, shapeSize * 0.5, uShadowReach);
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
