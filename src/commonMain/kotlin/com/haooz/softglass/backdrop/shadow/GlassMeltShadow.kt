package com.haooz.softglass.backdrop.shadow

import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import com.haooz.softglass.glass.applyMeltGeometryUniforms
import com.haooz.softglass.glass.buildGlassMeltShader
import com.haooz.softglass.glass.drawBounds
import com.haooz.softglass.glass.GLASS_SDF
import com.haooz.softglass.glass.GlassMeltUniforms
import com.haooz.softglass.glass.MeltPass
import com.haooz.softglass.internal.blur
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassDrop
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.GlassMeltNeighbor
import com.haooz.softglass.melt.MeltRect
import com.haooz.softglass.melt.meltCornerRadiusPx
import com.haooz.softglass.melt.SolidMeltPath
import com.haooz.softglass.melt.solidOutline
import com.haooz.softglass.platform.asComposeShader
import com.haooz.softglass.platform.createGlassRuntimeShader
import com.haooz.softglass.platform.GlassRuntimeShader
import com.haooz.softglass.platform.isRuntimeShaderSupported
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
    if (color.alpha <= 0f && additionalShadow == null) return this
    val outlineShape = shadowShape ?: glassShape
    val paint = Paint().apply { this.color = color }
    var blurPx = Float.NaN
    val draw: DrawScope.() -> Unit = {
        val insetPx = inset.toPx()
        val shadowSize = Size(
            (size.width - insetPx * 2f).coerceAtLeast(0f),
            (size.height - insetPx * 2f).coerceAtLeast(0f),
        )
        val shape = outlineShape()
        val outline = shape.createOutline(shadowSize, layoutDirection, this)
        val sigma = radius.toPx()
        if (sigma != blurPx) {
            paint.blur(sigma)
            blurPx = sigma
        }
        val spreadPx = spread.toPx()
        val expandedOutline = shape.g2ExpandedOutline(shadowSize, spreadPx, this)
        val canvas = drawContext.canvas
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
        additionalShadow?.invoke(this)
    }
    // 内部挖空和融球遮罩共用一次离屏合成。
    return this then GlassMeltShadowElement(binding, glassShape, padding, bud, draw, isolate = true)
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
    val isolate: Boolean = false,
) : ModifierNodeElement<GlassMeltShadowNode>() {
    override fun create() = GlassMeltShadowNode(binding, glassShape, padding, bud, drawShadow, isolate)

    override fun update(node: GlassMeltShadowNode) {
        node.binding = binding
        node.glassShape = glassShape
        node.padding = padding
        node.bud = bud
        node.isolate = isolate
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
    var isolate: Boolean,
) : DrawModifierNode, Modifier.Node() {

    private var solidBridge: SolidMeltPath? = null
    private var maskShaders: Array<GlassRuntimeShader?>? = null
    private val layerPaint = Paint()
    private val maskPaint = Paint().apply { blendMode = BlendMode.DstIn }

    override fun onDetach() {
        maskPaint.shader = null
        maskShaders = null
        solidBridge = null
    }

    override fun ContentDrawScope.draw() {
        val active = binding
        val solid = active != null && active.entry.solidColor != Color.Unspecified
        val frame = if (active != null && (solid || isRuntimeShaderSupported())) {
            buildMaskFrame(active, size)
        } else null
        if (frame == null && !isolate) {
            drawShadow(this)
            drawContent()
            return
        }

        val pad = padding.toPx()
        val bounds = if (frame != null && frame.drops.isNotEmpty()) {
            frame.drawBounds(size).inflate(pad)
        } else Rect(-pad, -pad, size.width + pad, size.height + pad)
        val canvas = drawContext.canvas
        canvas.saveLayer(bounds, layerPaint)
        try {
            drawShadow(this)
            if (active != null && frame != null) {
                if (solid) clearSolidMask(active, frame)
                else clearGlassMask(active, frame, bounds)
            }
        } finally {
            canvas.restore()
        }
        drawContent()
    }

    private fun ContentDrawScope.clearGlassMask(
        active: GlassMeltBinding,
        frame: GlassMeltUniforms,
        bounds: Rect,
    ) {
        val rect = active.entry.currentRect() ?: return
        val glassWidth = rect.localHx * 2f
        val glassHeight = rect.localHy * 2f
        val left = (size.width - glassWidth) * 0.5f
        val top = (size.height - glassHeight) * 0.5f
        val cull = maskCullRect(
            frame = frame,
            width = size.width,
            height = size.height,
            reach = active.registry.config.reach.value * density + 2f,
            feather = SHADOW_FEATHER,
            bounds = bounds,
        ) ?: return
        val shader = configureShader(active, frame, density, glassWidth, glassHeight, left, top)
        maskPaint.shader = shader.asComposeShader()
        drawContext.canvas.drawRect(cull, maskPaint)
    }

    private fun ContentDrawScope.clearSolidMask(active: GlassMeltBinding, frame: GlassMeltUniforms) {
        val rect = active.entry.currentRect() ?: return
        val link = solidBridge ?: SolidMeltPath().also { solidBridge = it }
        val canvas = drawContext.canvas
        val ownSize = Size(rect.localHx * 2f, rect.localHy * 2f)
        val ownOutline = glassShape().createOutline(ownSize, layoutDirection, this)
        translate(center.x - rect.localHx, center.y - rect.localHy) {
            canvas.drawOutline(ownOutline, glassShadowClearPaint)
            clearSolidExtensions(link, Offset(rect.localHx, rect.localHy), rect, rect.radius, frame.neighbors, frame.drops)
        }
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
        val capacity = shadowCapacity(frame.neighbors.size)
        // 邻居数在阈值两侧反复变化时复用已编译档位，可变 shader 随节点释放。
        val shaders = maskShaders ?: arrayOfNulls<GlassRuntimeShader>(5).also { maskShaders = it }
        val shader = shaders[capacity] ?: createGlassRuntimeShader(shadowShaderSource(capacity))
            .also { shaders[capacity] = it }
        shader.applyMeltGeometryUniforms(frame, capacity)
        val radius = glassShape().meltCornerRadiusPx(Size(glassWidth, glassHeight), Density(density))
        shader.uploadSelfGeometry(binding.entry.packedGeometry(radius, glassWidth, glassHeight))
        shader.setFloatUniform("uShadowRect", left, top, left + glassWidth, top + glassHeight)
        shader.setFloatUniform(
            "uShadowReach",
            (binding.registry.config.reach.value * density) + 2f,
        )
        shader.setFloatUniform("uShadowFeather", SHADOW_FEATHER)
        return shader
    }
}

/** 以实色控件左上角为原点。录制投影时 DrawScope.size 含补边，不能取它的中心。 */
internal fun DrawScope.clearSolidExtensions(
    link: SolidMeltPath,
    center: Offset,
    rect: MeltRect?,
    radius: Float,
    neighbors: List<GlassMeltNeighbor>,
    drops: List<GlassDrop>,
) {
    val canvas = drawContext.canvas
    if (rect != null) for (i in neighbors.indices) {
        val n = neighbors[i]
        val sx = n.scaleX / rect.sx
        val sy = n.scaleY / rect.sy
        val hx = n.halfWidth * sx
        val hy = n.halfHeight * sy
        val target = center + Offset(n.centerX / rect.sx, n.centerY / rect.sy)
        // 按两个轴分别变换原始 G2 轮廓，伸缩后的圆形仍是椭圆。
        translate(target.x - hx, target.y - hy) {
            scale(sx, sy, Offset.Zero) { canvas.drawOutline(n.solidOutline(), glassShadowClearPaint) }
        }
        if (link.buildNeighbor(center, rect, n)) canvas.drawPath(link.path, glassShadowClearPaint)
    }
    for (i in drops.indices) {
        val d = drops[i]
        if (link.buildDrop(center, radius, drops.getOrNull(i - 1), d)) {
            canvas.drawPath(link.path, glassShadowClearPaint)
        }
        drawOval(
            Color.Black, center + Offset(d.x - d.radiusX, d.y - d.radiusY),
            Size(d.radiusX * 2f, d.radiusY * 2f), blendMode = BlendMode.Clear,
        )
    }
}

private const val SHADOW_FEATHER = 0.75f

private fun shadowCapacity(neighbors: Int) = if (neighbors <= 2) neighbors else 4
private val shadowSources = arrayOfNulls<String>(5)

private fun shadowShaderSource(capacity: Int): String = shadowSources[capacity] ?: buildString {
    append(GLASS_SDF)
    append(buildGlassMeltShader(capacity, MeltPass.SHADOW))
    append(
        """
uniform float4 uShadowRect;
uniform float uShadowReach;
uniform float uShadowFeather;

float glassMeltShadowSd(float2 p, float2 halfSize, float reach) {
    float2 S = max(abs(uSelfXform.xy), float2(1e-3));
    float D = max(uSelfXform.z, 1e-3);
    float2 P = p * S;
    float2 ignored;
    float sd = glassMeltSelf(p, halfSize, reach / D, ignored) * D;
"""
    )
    for (i in 0 until capacity) {
        append(
            """
    if (uMeltCount > ${i}.5) {
        float k = max(uMeltShape$i.y, 1e-3);
        float rough = glassNeighborBound(P, uMeltBox$i, uMeltXform$i);
        if (rough - sd < k) {
            float d = glassNeighborSd(P, uMeltBox$i, uMeltShape$i, uMeltXform$i,
                uNearA$i, uNearB$i, uNearC$i, uNearD$i, uNearE$i, uNearF$i, uNearG$i, reach, ignored);
            sd = glassMelt(d, sd, k);
        }
    }
"""
        )
    }
    append(
        """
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
    )
}.also { shadowSources[capacity] = it }

private fun GlassRuntimeShader.uploadSelfGeometry(g: FloatArray) {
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
