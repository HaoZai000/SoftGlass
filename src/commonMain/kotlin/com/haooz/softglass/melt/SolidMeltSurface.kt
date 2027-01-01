package com.haooz.softglass.melt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.LayoutDirection
import com.haooz.softglass.shape.ContinuousCapsule
import kotlin.math.min

/**
 * 无材质表面。只画实色轮廓、水滴和相邻实色控件的连接，不采样背景，不创建玻璃效果链。
 * 与 [GlassMeltGroup] 共用间隙、变换和隔离规则。单独的背景层可关闭 [clipContent]。
 */
@Composable
fun Modifier.solidMeltSurface(
    color: Color,
    shape: Shape = ContinuousCapsule,
    meltBinding: GlassMeltBinding? = null,
    melt: Boolean = true,
    bud: GlassBudState? = null,
    budColor: Color = color,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    clipContent: Boolean = true,
): Modifier {
    val binding = if (melt && color != Color.Unspecified && color.alpha > 0f) {
        meltBinding ?: rememberGlassMeltBinding()
    } else null
    val transformed = when {
        layerBlock == null -> this
        binding != null -> glassTransform(binding, layerBlock)
        else -> graphicsLayer(layerBlock)
    }
    val observed = if (binding != null) transformed.glassMeltGeometry(binding, color, shape) else transformed
    val surface = observed.then(SolidMeltElement(color, shape, binding, bud, budColor))
    return if (clipContent) surface.clip(shape) else surface
}

private data class SolidMeltElement(
    val color: Color,
    val shape: Shape,
    val binding: GlassMeltBinding?,
    val bud: GlassBudState?,
    val budColor: Color,
) : ModifierNodeElement<SolidMeltNode>() {
    override fun create() = SolidMeltNode(this)
    override fun update(node: SolidMeltNode) = node.update(this)
    override fun InspectorInfo.inspectableProperties() {
        name = "solidMeltSurface"
        properties["color"] = color
        properties["shape"] = shape
    }
}

private class SolidMeltNode(
    private var surface: SolidMeltElement,
) : Modifier.Node(), DrawModifierNode, ObserverModifierNode {
    private var outline: Outline? = null
    private var lastSize = Size.Unspecified
    private var lastDensity = Float.NaN
    private var lastDirection = LayoutDirection.Ltr
    private var bridge: SolidMeltPath? = null
    private var merged: Path? = null
    private var links: Path? = null
    private var fill: Path? = null
    private var brush: Brush? = null
    private var fillAlpha = 1f
    private var underlayAlpha = 0f
    private var underlay: Brush? = null
    private var lastNeighbors: List<GlassMeltNeighbor>? = null
    private var lastScaleX = 1f
    private var lastScaleY = 1f

    // 邻居扫描与实际重绘分开。孤立控件只需重新判断间距，图层继续由平台平移。
    private var observing = false
    private var observedRect: MeltRect? = null
    private var observedNeighbors: List<GlassMeltNeighbor> = emptyList()

    private fun refreshGeometry() {
        val binding = surface.binding
        if (binding == null || !binding.registry.meltActive) {
            observedRect = null
            observedNeighbors = emptyList()
            return
        }
        if (!observing) {
            // 首次绘制可能还没拿到坐标，仍须订阅挂载和定位变化。
            observeReads {
                binding.registry.version
                binding.entry.geometryCacheKey()
            }
            observing = true
        }
        // 位置和变换由上面的时钟统一通知，无需在扫描时反复订阅每个邻居。
        Snapshot.withoutReadObservation {
            val frame = binding.entry.currentRect()
            observedRect = frame
            observedNeighbors = if (frame != null) binding.neighbors(frame, lastDensity) else emptyList()
        }
    }

    override fun onObservedReadsChanged() {
        observing = false
        if (!isAttached || surface.binding == null) return
        val rect = observedRect
        val neighbors = observedNeighbors
        refreshGeometry()
        val bodyChanged = rect?.sx != observedRect?.sx || rect?.sy != observedRect?.sy ||
            rect?.radius != observedRect?.radius
        if (neighbors !== observedNeighbors || (neighbors.isNotEmpty() && bodyChanged)) invalidateDraw()
    }

    fun update(value: SolidMeltElement) {
        if (surface.binding !== value.binding) observing = false
        if (surface.shape != value.shape) outline = null
        lastNeighbors = null
        surface = value
    }

    override fun onDetach() {
        observing = false
        observedRect = null
        observedNeighbors = emptyList()
        outline = null
        bridge = null
        merged = null
        links = null
        fill = null
        brush = null
        underlay = null
        lastNeighbors = null
    }

    override fun ContentDrawScope.draw() {
        val spec = surface
        if (outline == null || size != lastSize || density != lastDensity || layoutDirection != lastDirection) {
            outline = spec.shape.createOutline(size, layoutDirection, this)
            lastSize = size
            lastDensity = density
            lastDirection = layoutDirection
            lastNeighbors = null
        }
        if (spec.color == Color.Unspecified || (spec.color.alpha <= 0f && spec.budColor.alpha <= 0f)) return drawContent()
        refreshGeometry()
        val rect = observedRect
        val neighbors = observedNeighbors
        val drops = spec.bud?.frameDrops().orEmpty()
        if (neighbors.isEmpty() && drops.isEmpty()) {
            lastNeighbors = null
            brush = null
            drawOutline(outline!!, spec.color)
            return drawContent()
        }
        val sx = rect?.sx ?: 1f
        val sy = rect?.sy ?: 1f
        // 邻居列表在几何与颜色相同时保持身份。水滴列表原地更新，动画中逐帧求值。
        if (drops.isNotEmpty() || neighbors !== lastNeighbors || sx != lastScaleX || sy != lastScaleY) {
            prepare(rect, neighbors, drops)
            lastNeighbors = if (drops.isEmpty()) neighbors else null
            lastScaleX = sx
            lastScaleY = sy
        }
        if (underlayAlpha > 0f && fill?.isEmpty == false) {
            val base = underlay
            if (base == null) drawOutline(outline!!, spec.color.copy(alpha = underlayAlpha))
            else drawOutline(outline!!, base, alpha = underlayAlpha)
        }
        links?.let { if (!it.isEmpty) drawPath(it, spec.color) }
        val path = fill
        val paint = brush
        if (path == null || path.isEmpty) drawOutline(outline!!, spec.color)
        else if (paint == null) drawPath(path, spec.color)
        else drawPath(path, paint, alpha = fillAlpha)
        drawContent()
    }

    private fun ContentDrawScope.prepare(
        rect: MeltRect?,
        neighbors: List<GlassMeltNeighbor>,
        drops: List<GlassDrop>,
    ) {
        val spec = surface
        underlay = null
        underlayAlpha = 0f
        var ink = spec.color
        var body: Path? = null
        var gradient: Brush? = null
        var ownership: Brush? = null
        links?.rewind()
        if (rect != null) {
            for (i in neighbors.indices) {
                val n = neighbors[i]
                val split = spec.color.alpha < 1f || spec.color != n.solidColor
                // 同色不透明控件只在上层画一次连接。若一侧是不透明的大底面，保留原有底色和内容，
                // 由小控件独自画颈部。否则整块底面的远端也会被同一条线性渐变染色。
                if (!split && n.above) continue
                val area = rect.localHx * rect.localHy
                val otherArea = n.halfWidth * n.halfHeight
                if (split && spec.color.alpha == 1f && area >= 2f * otherArea) continue
                val opaqueBase = split && n.solidColor.alpha == 1f && otherArea >= 2f * area
                val link = bridge ?: SolidMeltPath().also { bridge = it }
                // 深度相交的直边可能没有外鼓，重叠部分仍需分色，避免重复累积透明度。
                if (!link.buildNeighbor(center, rect, n, split, opaqueBase) && !link.overlap) continue
                if (split) {
                    if (body == null) body = startFill()
                    link.mergeNeighbor(body, center, rect, n, opaqueBase)
                    var other = n.solidColor
                    if (neighbors.size == 1 && drops.isEmpty() && ink.alpha != other.alpha) {
                        // 连接只共享双方都有的覆盖率。高透明度一侧刚出现时，不能切掉另一侧的原始轮廓。
                        val a = ink.alpha
                        val b = other.alpha
                        if (a > b) {
                            underlayAlpha = (a - b) / (1f - b)
                            val full = ink.copy(alpha = 1f)
                            val tint = lerp(full, other.copy(alpha = 1f), b)
                            underlay = blend(null, full, tint, link.start, link.end)
                            ink = ink.copy(alpha = b)
                        } else {
                            other = other.copy(alpha = a)
                        }
                    }
                    if (!opaqueBase) {
                        val mask = boundary(link, n.above, (ink.alpha + other.alpha) * 0.5f)
                        ownership = if (ownership == null) mask else Brush.composite(ownership, mask, BlendMode.DstIn)
                    }
                    if (ink != other) {
                        gradient = blend(gradient, ink, other, link.start, link.end)
                    }
                } else {
                    val paths = links ?: Path().also { links = it }
                    paths.addPath(link.path)
                }
            }
        }
        if (drops.isNotEmpty()) {
            val radius = rect?.radius ?: spec.shape.meltCornerRadiusPx(size, this)
            val link = bridge ?: SolidMeltPath().also { bridge = it }
            // 半透明和异色水滴与主体只填充一次，重叠处不累积 alpha。
            val combine = spec.color.alpha < 1f || spec.color != spec.budColor
            val dropFill = if (combine) body ?: startFill().also { body = it } else null
            if (spec.color != spec.budColor) {
                val width = min(drops[0].radiusX, drops[0].softness * 0.25f).coerceAtLeast(0.5f)
                val edge = Offset(size.width, center.y)
                val delta = Offset(width, 0f)
                gradient = blend(gradient, spec.color, spec.budColor, edge - delta, edge + delta)
            }
            for (i in drops.indices) {
                val d = drops[i]
                val pos = center + Offset(d.x, d.y)
                val radii = Offset(d.radiusX, d.radiusY)
                if (link.buildDrop(center, radius, drops.getOrNull(i - 1), d)) {
                    if (dropFill != null) link.mergeInto(dropFill) else drawPath(link.path, spec.color)
                }
                if (dropFill != null) {
                    link.path.rewind()
                    link.path.addOval(Rect(pos - radii, pos + radii))
                    link.mergeInto(dropFill)
                } else {
                    drawOval(spec.color, pos - radii, Size(2f * d.radiusX, 2f * d.radiusY))
                }
            }
        }
        fill = body
        fillAlpha = if (ownership != null && gradient == null) ink.alpha else 1f
        brush = when {
            ownership == null -> gradient
            gradient == null -> ownership
            else -> Brush.composite(gradient, ownership, BlendMode.DstIn)
        }
    }

    private fun startFill(): Path {
        val fill = merged ?: Path().also { merged = it }
        fill.rewind()
        fill.addOutline(outline!!)
        return fill
    }

    private fun boundary(link: SolidMeltPath, above: Boolean, alpha: Float): Brush {
        val ink = surface.color.copy(alpha = 1f)
        val transparent = ink.copy(alpha = 0f)
        // 两侧局部坐标不同，硬切分界可能因浮点舍入漏画或叠画一个像素。
        val width = link.fade
        val lo = 0.5f - width
        val hi = 0.5f + width
        if (!above) return Brush.linearGradient(
            lo to transparent, hi to ink, start = link.end, end = link.start,
        )
        // 上层覆盖 t 时，下层覆盖 (1-t)/(1-alpha*t)，两层 SrcOver 后仍是一次填充的透明度。
        if (alpha == 1f) return Brush.linearGradient(hi to ink, hi to transparent, start = link.start, end = link.end)
        fun stop(t: Float) = (lo + 2f * width * t) to ink.copy(alpha = (1f - t) / (1f - alpha * t))
        return Brush.linearGradient(
            lo to ink, stop(0.25f), stop(0.5f), stop(0.7f), stop(0.85f), stop(0.93f),
            stop(0.97f), stop(0.99f), hi to transparent,
            start = link.start, end = link.end,
        )
    }

    private fun blend(current: Brush?, self: Color, other: Color, start: Offset, end: Offset): Brush {
        fun ramp(from: Color, to: Color) = Brush.linearGradient(listOf(from, to), start, end)
        if (current == null) return ramp(self, other)
        // 多个方向的颜色分别按距离插值。预乘色相加时先按同一权重淡出旧值，保留实际透明度。
        val fade = ramp(Color.Transparent, Color.Black)
        val rest = Brush.composite(current, fade, BlendMode.DstOut)
        return Brush.composite(rest, ramp(other.copy(alpha = 0f), other), BlendMode.Plus)
    }
}
