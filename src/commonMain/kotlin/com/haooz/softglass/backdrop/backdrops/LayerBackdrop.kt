package com.haooz.softglass.backdrop.backdrops

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.Stable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import com.haooz.softglass.backdrop.GlassBackdrop

private val DefaultOnDraw: ContentDrawScope.() -> Unit = { drawContent() }

/** @param recordScale 采样层录制分辨率比例；纯采样层可降到 1 以下省 blit 面积，上屏层不要降。 */
@Composable
fun rememberLayerBackdrop(
    graphicsLayer: GraphicsLayer = rememberGraphicsLayer(),
    recordScale: Float = 1f,
    onDraw: ContentDrawScope.() -> Unit = DefaultOnDraw,
): LayerBackdrop = remember(graphicsLayer, recordScale, onDraw) {
    LayerBackdrop(graphicsLayer, recordScale, onDraw)
}

@Stable
class LayerBackdrop internal constructor(
    val graphicsLayer: GraphicsLayer,
    val recordScale: Float = 1f,
    internal val onDraw: ContentDrawScope.() -> Unit,
) : GlassBackdrop {

    internal var recordedScaleX = recordScale.normalizedScale()
    internal var recordedScaleY = recordedScaleX
    internal val contentOnlyCapture: Boolean = onDraw === DefaultOnDraw

    override val isCoordinatesDependent: Boolean = true

    /**
     * 录制版本号。
     *
     * 做成快照状态：采样节点在 draw 期读它，任何一层重录（滚动、翻页、切主 tab 后按
     * recordKey 重录）都会让玻璃重新采样——采样节点自己位置不变的场景（底栏 / 顶栏 /
     * 设置按钮）否则会一直停在旧像素上。
     */
    override var contentVersion: Int
        get() = contentVersionState.intValue
        internal set(value) {
            contentVersionState.intValue = value
        }

    private val contentVersionState = mutableIntStateOf(0)

    internal var layerCoordinates: LayoutCoordinates? by mutableStateOf(null)

    // LayoutCoordinates 可以原地更新。单独通知采样方重算映射，不修改录制版本。
    private var transformVersion by mutableIntStateOf(0)

    internal fun moved() {
        Snapshot.withoutReadObservation { transformVersion++ }
    }

    private val transform = Matrix()

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        if (updateTransform(coordinates, transform)) drawAt(transform)
    }

    /** 从录制层到采样节点的完整坐标变换，包含父层、源层和控件自身的缩放、旋转与位移。 */
    internal fun updateTransform(target: LayoutCoordinates?, result: Matrix): Boolean {
        transformVersion
        if (target == null || !target.isAttached) return false
        val source = layerCoordinates?.takeIf { it.isAttached } ?: return false
        return target.readBackdropTransform(source, result)
    }

    internal fun DrawScope.drawAt(mapping: Matrix) {
        withTransform({
            transform(mapping)
            if (recordedScaleX != 1f || recordedScaleY != 1f) {
                scale(1f / recordedScaleX, 1f / recordedScaleY, Offset.Zero)
            }
        }) {
            drawLayer(graphicsLayer)
        }
    }
}

internal fun LayoutCoordinates.readBackdropTransform(source: LayoutCoordinates, result: Matrix): Boolean {
    try {
        transformFrom(source, result)
    } catch (_: Exception) {
        // Popup / Dialog 可能分属两个窗口，用屏幕上的三个点还原平面变换。
        try {
            val o = screenToLocal(source.localToScreen(Offset.Zero))
            val x = screenToLocal(source.localToScreen(Offset(64f, 0f))) - o
            val y = screenToLocal(source.localToScreen(Offset(0f, 64f))) - o
            result.reset()
            result[0, 0] = x.x / 64f
            result[0, 1] = x.y / 64f
            result[1, 0] = y.x / 64f
            result[1, 1] = y.y / 64f
            result[3, 0] = o.x
            result[3, 1] = o.y
        } catch (_: Exception) {
            return false
        }
    }
    return result.values.all { it.isFinite() }
}

internal fun Float.normalizedScale(): Float = if (isNaN()) 1f else coerceIn(0.1f, 1f)
