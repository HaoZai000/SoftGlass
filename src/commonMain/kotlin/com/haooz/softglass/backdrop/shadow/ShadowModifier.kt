package com.haooz.softglass.backdrop.shadow

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.internal.blur
import com.haooz.softglass.internal.recordLayer
import com.haooz.softglass.internal.ShapeProvider
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.GlassMeltNeighbor
import com.haooz.softglass.melt.meltCornerRadiusPx
import com.haooz.softglass.melt.NeighborBox
import com.haooz.softglass.melt.SolidMeltPath
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 投影绘制节点：按形状录一层模糊轮廓，再用 Clear 挖掉内部，只留外圈落在玻璃下方。
 *
 * 形状与玻璃共用同一个 [ShapeProvider]，轮廓永远贴着玻璃边，不需要调用方另传形状。
 * 实色模式还需要清掉连接和水滴，否则两块半透明控件相接的地方会叠两层阴影。
 */
internal class ShadowElement(
    val shapeProvider: ShapeProvider,
    val shadow: () -> Shadow?,
    val meltBinding: GlassMeltBinding? = null,
    val solidBud: GlassBudState? = null,
) : ModifierNodeElement<ShadowNode>() {

    override fun create(): ShadowNode = ShadowNode(shapeProvider, shadow, meltBinding, solidBud)

    override fun update(node: ShadowNode) {
        node.shapeProvider = shapeProvider
        node.shadow = shadow
        node.meltBinding = meltBinding
        node.solidBud = solidBud
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "shadow"
        properties["shapeProvider"] = shapeProvider
        properties["shadow"] = shadow
        properties["meltBinding"] = meltBinding
        properties["solidBud"] = solidBud
    }

    // 与 drawBackdrop 一致按形状值比较：每次组合都会新建 ShapeProvider 实例，
    // 比引用会让每个玻璃件每帧重录投影层。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ShadowElement) return false
        if (shapeProvider.innerShape != other.shapeProvider.innerShape) return false
        if (shadow != other.shadow) return false
        if (meltBinding !== other.meltBinding) return false
        if (solidBud !== other.solidBud) return false
        return true
    }

    override fun hashCode(): Int {
        var result = shapeProvider.innerShape.hashCode()
        result = 31 * result + shadow.hashCode()
        result = 31 * result + (meltBinding?.hashCode() ?: 0)
        result = 31 * result + (solidBud?.hashCode() ?: 0)
        return result
    }
}

internal class ShadowNode(
    var shapeProvider: ShapeProvider,
    var shadow: () -> Shadow?,
    var meltBinding: GlassMeltBinding? = null,
    var solidBud: GlassBudState? = null,
) : DrawModifierNode, Modifier.Node() {

    // 投影自带一层离屏录制的图层，不需要框架再帮忙无效化。
    override val shouldAutoInvalidate: Boolean = false

    private var shadowLayer: GraphicsLayer? = null

    private val paint = Paint()

    private var needsRecord = true
    private var recordedOutline: Outline? = null
    private var recordedSize = IntSize.Zero
    private var recordedRadius = Float.NaN
    private var recordedOffsetX = Float.NaN
    private var recordedOffsetY = Float.NaN
    private var recordedColor: Color? = null
    private var recordedNeighborBoxes: List<NeighborBox> = emptyList()
    private var solidBridge: SolidMeltPath? = null
    private var recordedSolidNeighbors: List<GlassMeltNeighbor> = emptyList()
    private var recordedScale = Offset(1f, 1f)
    private var recordedBud: GlassBudState? = null
    private var recordedBudVersion = 0

    override fun ContentDrawScope.draw() {
        val shadow = shadow() ?: return drawContent()

        val layer = shadowLayer
        if (layer != null) {
            val density: Density = this
            val radius = shadow.radius.toPx()
            val offsetX = shadow.offset.x.toPx()
            val offsetY = shadow.offset.y.toPx()
            if (!radius.isFinite() || radius < 0f || !offsetX.isFinite() || !offsetY.isFinite()) return drawContent()
            if (shadow.alpha <= 0f || shadow.color.alpha <= 0f) return drawContent()
            // 负偏移也要为落影留出空间，内部挖空仍按主体坐标。
            val originX = radius * 2f + (-offsetX).coerceAtLeast(0f)
            val originY = radius * 2f + (-offsetY).coerceAtLeast(0f)
            val shadowSize = IntSize(
                ceil(size.width + radius * 4f + abs(offsetX)).toInt(),
                ceil(size.height + radius * 4f + abs(offsetY)).toInt(),
            )
            val outline = shapeProvider.shape.createOutline(size, layoutDirection, density)
            val binding = meltBinding
            val solid = binding != null && binding.entry.solidColor != Color.Unspecified
            // 内置投影与实色表面共用绘制层，由表面在邻居变化时失效，避免投影再次订阅全组。
            val rect = if (solid) Snapshot.withoutReadObservation { binding.entry.currentRect() } else null
            val neighbors = if (solid && rect != null) {
                Snapshot.withoutReadObservation { binding.neighbors(rect, density.density) }
            } else emptyList()
            // 只有邻居要从根坐标换算到本地。独立按钮的按压缩放直接复用投影层。
            val scale = if (rect == null || neighbors.isEmpty()) Offset(1f, 1f) else Offset(rect.sx, rect.sy)
            val bud = solidBud
            val budVersion = bud?.version ?: 0
            val neighborBoxes = if (solid || binding == null) {
                emptyList()
            } else {
                binding.neighborBoxesLocal(size.width, size.height, density.density)
            }

            val changed = needsRecord ||
                outline !== recordedOutline ||
                shadowSize != recordedSize ||
                radius != recordedRadius ||
                offsetX != recordedOffsetX ||
                offsetY != recordedOffsetY ||
                shadow.color != recordedColor ||
                neighborBoxes != recordedNeighborBoxes ||
                neighbors !== recordedSolidNeighbors ||
                scale != recordedScale ||
                bud !== recordedBud ||
                budVersion != recordedBudVersion

            if (changed) {
                recordedOutline = outline
                recordedSize = shadowSize
                recordedRadius = radius
                recordedOffsetX = offsetX
                recordedOffsetY = offsetY
                recordedColor = shadow.color
                recordedNeighborBoxes = neighborBoxes
                recordedSolidNeighbors = neighbors
                recordedScale = scale
                recordedBud = bud
                recordedBudVersion = budVersion

                configurePaint(shadow)
                val bodyCenter = center
                val drops = bud?.frameDrops().orEmpty()
                val corner = when {
                    drops.isEmpty() -> 0f
                    rect != null -> rect.radius
                    else -> shapeProvider.innerShape.meltCornerRadiusPx(size, this)
                }

                needsRecord = !recordLayer(this@ShadowNode, layer, shadowSize) {
                    translate(originX + offsetX, originY + offsetY) {
                        val canvas = drawContext.canvas
                        canvas.drawOutline(outline, paint)
                        canvas.translate(-offsetX, -offsetY)
                        canvas.drawOutline(outline, shadowMaskPaint)
                        // 融球：邻居所在区域也挖空，后画的投影不会盖到前一块的桥面
                        for (b in neighborBoxes) {
                            canvas.drawRoundRect(b.left, b.top, b.right, b.bottom, b.radius, b.radius, shadowMaskPaint)
                        }
                        if (neighbors.isNotEmpty() || drops.isNotEmpty()) {
                            val link = solidBridge ?: SolidMeltPath().also { solidBridge = it }
                            clearSolidExtensions(link, bodyCenter, rect, corner, neighbors, drops)
                        }
                        canvas.translate(offsetX, offsetY)
                    }
                }
            }

            if (needsRecord) return drawContent()
            layer.alpha = shadow.alpha
            layer.blendMode = shadow.blendMode

            translate(-originX, -originY) {
                drawLayer(layer)
            }
        }

        drawContent()
    }

    override fun onAttach() {
        shadowLayer = requireGraphicsContext().createGraphicsLayer().apply {
            // Clear 挖空要求离屏合成。
            compositingStrategy = CompositingStrategy.Offscreen
        }
        // 新图层是空的，必须放弃上一轮（同节点重挂）的缓存判据。
        needsRecord = true
    }

    override fun onDetach() {
        shadowLayer?.let { layer ->
            requireGraphicsContext().releaseGraphicsLayer(layer)
            shadowLayer = null
        }
        needsRecord = true
        recordedOutline = null
        recordedSize = IntSize.Zero
        recordedColor = null
        recordedNeighborBoxes = emptyList()
        recordedSolidNeighbors = emptyList()
        recordedBud = null
        solidBridge = null
    }

    private fun DrawScope.configurePaint(shadow: Shadow) {
        paint.color = shadow.color
        paint.blur(shadow.radius.toPx())
    }
}

/** 挖掉投影中间的原始轮廓，只留模糊外圈。 */
private val shadowMaskPaint = Paint().apply {
    blendMode = BlendMode.Clear
}
