package com.haooz.softglass.internal

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.DefaultCameraDistance
import androidx.compose.ui.graphics.DefaultShadowColor
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawTransform
import androidx.compose.ui.unit.Density
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 把采样层的 graphicsLayer 变换反解出来，供采样坐标对齐。 */
internal class InverseLayerScope : GraphicsLayerScope {

    override var size: Size = Size.Unspecified
    override var density: Float = 1f
    override var fontScale: Float = 1f

    override var scaleX: Float = 1f
    override var scaleY: Float = 1f
    override var alpha: Float = 0f
    override var translationX: Float = 0f
    override var translationY: Float = 0f
    override var shadowElevation: Float = 0f
    override var ambientShadowColor: Color = DefaultShadowColor
    override var spotShadowColor: Color = DefaultShadowColor
    override var rotationX: Float = 0f
    override var rotationY: Float = 0f
    override var rotationZ: Float = 0f
    override var cameraDistance: Float = DefaultCameraDistance
    override var transformOrigin: TransformOrigin = TransformOrigin.Center
    override var shape: Shape = RectangleShape
    override var clip: Boolean = false
    override var renderEffect: RenderEffect? = null
    override var blendMode: BlendMode = BlendMode.SrcOver
    override var colorFilter: ColorFilter? = null
    override var compositingStrategy: CompositingStrategy = CompositingStrategy.Auto

    private var matrix: Matrix? = null

    // 节点图层变换（scale / rotation）的逆，2×2 展开；[prepare] 里算一次
    private var inv00: Float = 1f
    private var inv01: Float = 0f
    private var inv10: Float = 0f
    private var inv11: Float = 1f

    /** 读入一次 [layerBlock]，算出节点图层变换的逆。每次采样前调用。 */
    fun prepare(nodeSize: Size, density: Density, layerBlock: GraphicsLayerScope.() -> Unit) {
        size = nodeSize
        this.density = density.density
        fontScale = density.fontScale

        layerBlock()
        updateInverse()
    }

    /** 在采样空间里抵消节点自身的图层变换。 */
    fun DrawTransform.applyInverseLayerTransform() {
        if (inv01 == 0f && inv10 == 0f) {
            if (inv00 != 1f || inv11 != 1f) scale(inv00, inv11, Offset.Zero)
            return
        }
        val matrix = matrix ?: Matrix().also { matrix = it }
        matrix[0, 0] = inv00
        matrix[0, 1] = inv01
        matrix[1, 0] = inv10
        matrix[1, 1] = inv11
        transform(matrix)
    }

    fun reset() {
        size = Size.Unspecified
        density = 1f
        fontScale = 1f
        scaleX = 1f
        scaleY = 1f
        alpha = 1f
        translationX = 0f
        translationY = 0f
        shadowElevation = 0f
        ambientShadowColor = DefaultShadowColor
        spotShadowColor = DefaultShadowColor
        rotationX = 0f
        rotationY = 0f
        rotationZ = 0f
        cameraDistance = DefaultCameraDistance
        transformOrigin = TransformOrigin.Center
        shape = RectangleShape
        clip = false
        renderEffect = null
        blendMode = BlendMode.SrcOver
        colorFilter = null
        compositingStrategy = CompositingStrategy.Auto
        matrix = null
        inv00 = 1f
        inv01 = 0f
        inv10 = 0f
        inv11 = 1f
    }

    private fun updateInverse() {
        if (rotationZ == 0f) {
            inv00 = if (scaleX != 0f) 1f / scaleX else 1f
            inv01 = 0f
            inv10 = 0f
            inv11 = if (scaleY != 0f) 1f / scaleY else 1f
            return
        }
        val rz = rotationZ * (PI / 180.0)
        val rsz = sin(rz).toFloat()
        val rcz = cos(rz).toFloat()
        val a00 = rcz * scaleX
        val a01 = rsz * scaleY
        val a10 = -rsz * scaleX
        val a11 = rcz * scaleY
        val det = a00 * a11 - a01 * a10
        if (det == 0f) {
            inv00 = 1f
            inv01 = 0f
            inv10 = 0f
            inv11 = 1f
            return
        }
        val invDet = 1f / det
        inv00 = a11 * invDet
        inv01 = -a01 * invDet
        inv10 = -a10 * invDet
        inv11 = a00 * invDet
    }
}
