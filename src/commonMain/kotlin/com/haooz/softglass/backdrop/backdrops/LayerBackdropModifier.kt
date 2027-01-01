package com.haooz.softglass.backdrop.backdrops

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.internal.recordLayer
import kotlin.math.roundToInt

/**
 * @param recordKey 被录制内容的指纹，值未变时跳过录制
 * @param mustRecord draw 阶段强制录制谓词，用于指纹稳定但滚动/动画仍在改像素的情况
 * @param alwaysRecord 每帧重录。[recordKey] / [mustRecord] 都表达不了的内容用
 */
fun Modifier.layerBackdrop(
    backdrop: LayerBackdrop,
    recordKey: Any? = null,
    mustRecord: (() -> Boolean)? = null,
    recordScale: Float = backdrop.recordScale,
    alwaysRecord: Boolean = false,
): Modifier = this then LayerBackdropElement(backdrop, recordKey, mustRecord, recordScale.normalizedScale(), alwaysRecord)

private class LayerBackdropElement(
    val backdrop: LayerBackdrop,
    val recordKey: Any? = null,
    val mustRecord: (() -> Boolean)? = null,
    val recordScale: Float = backdrop.recordScale,
    val alwaysRecord: Boolean = false,
) : ModifierNodeElement<LayerBackdropNode>() {

    override fun create(): LayerBackdropNode =
        LayerBackdropNode(backdrop, recordKey, mustRecord, recordScale, alwaysRecord)

    override fun update(node: LayerBackdropNode) {
        if (node.backdrop != backdrop) {
            node.backdrop.layerCoordinates = null
            node.backdrop = backdrop
        }
        node.recordKey = recordKey
        node.mustRecord = mustRecord
        node.alwaysRecord = alwaysRecord
        node.recordScale = recordScale
        node.markNeedsRecord()
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "layerBackdrop"
        properties["backdrop"] = backdrop
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LayerBackdropElement) return false
        if (backdrop != other.backdrop) return false
        if (recordKey != other.recordKey) return false
        if (recordScale != other.recordScale) return false
        if (mustRecord !== other.mustRecord) return false
        if (alwaysRecord != other.alwaysRecord) return false
        return true
    }

    override fun hashCode(): Int {
        var result = backdrop.hashCode()
        result = 31 * result + (recordKey?.hashCode() ?: 0)
        result = 31 * result + recordScale.hashCode()
        result = 31 * result + (mustRecord?.hashCode() ?: 0)
        result = 31 * result + alwaysRecord.hashCode()
        return result
    }
}

private class LayerBackdropNode(
    var backdrop: LayerBackdrop,
    var recordKey: Any? = null,
    var mustRecord: (() -> Boolean)? = null,
    var recordScale: Float = backdrop.recordScale,
    var alwaysRecord: Boolean = false,
) : DrawModifierNode, GlobalPositionAwareModifierNode, Modifier.Node() {

    private var needsRecord = true
    private var recordedW = 0
    private var recordedH = 0
    private val previous = Matrix()
    private val current = Matrix()

    fun markNeedsRecord() {
        needsRecord = true
    }

    override fun ContentDrawScope.draw() {
        val w = size.width.roundToInt()
        val h = size.height.roundToInt()
        val force = mustRecord?.invoke() == true
        val shouldRecord = alwaysRecord || force || needsRecord || recordedW != w || recordedH != h
        if (shouldRecord) {
            needsRecord = true
            val rs = recordScale
            val logicalSize = size
            val recordedSize = IntSize(
                (w * rs).roundToInt().coerceAtLeast(1),
                (h * rs).roundToInt().coerceAtLeast(1),
            )
            val sx = if (w > 0) recordedSize.width.toFloat() / w else 1f
            val sy = if (h > 0) recordedSize.height.toFloat() / h else 1f
            val recorded = recordLayer(
                this@LayerBackdropNode,
                backdrop.graphicsLayer,
                size = recordedSize,
            ) {
                val canvas = drawContext.canvas
                if (rs != 1f) {
                    // GraphicsLayer.record 已替换 DrawScope.size。只缩放画布，回调仍按布局尺寸绘制。
                    val previous = drawContext.size
                    canvas.save()
                    try {
                        drawContext.size = logicalSize
                        canvas.scale(sx, sy)
                        backdrop.onDraw(this@draw)
                    } finally {
                        drawContext.size = previous
                        canvas.restore()
                    }
                } else {
                    backdrop.onDraw(this@draw)
                }
            }
            if (recorded) {
                needsRecord = false
                recordedW = w
                recordedH = h
                backdrop.recordedScaleX = sx
                backdrop.recordedScaleY = sy
                // 录制端只负责发布版本。若订阅自己的写入，alwaysRecord 会在静止页面反复重录。
                Snapshot.withoutReadObservation { backdrop.contentVersion++ }
                if (backdrop.contentOnlyCapture && rs == 1f) {
                    drawLayer(backdrop.graphicsLayer)
                    return
                }
            }
        }
        drawContent()
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!isAttached || !coordinates.isAttached) return
        val replaced = backdrop.layerCoordinates !== coordinates
        if (replaced) backdrop.layerCoordinates = coordinates
        if (!coordinates.findRootCoordinates().readBackdropTransform(coordinates, current)) return
        if (!previous.values.contentEquals(current.values)) {
            previous.setFrom(current)
            if (!replaced) backdrop.moved()
        }
    }

    override fun onDetach() {
        backdrop.layerCoordinates = null
        needsRecord = true
    }
}
