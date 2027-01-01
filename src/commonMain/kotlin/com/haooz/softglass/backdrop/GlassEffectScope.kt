package com.haooz.softglass.backdrop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.haooz.softglass.platform.GlassRuntimeShader
import com.haooz.softglass.platform.GlassShaderRegistry

/** 效果链作用域，算子在 [applyEffects] 的 lambda 里按顺序叠加。 */
sealed interface GlassEffectScope : Density {
    val size: Size
    val downsampleScale: Float
    val layoutDirection: LayoutDirection
    val shape: Shape
    var padding: Float
    var renderEffect: RenderEffect?

    fun obtainShader(key: String, source: String): GlassRuntimeShader
}

internal abstract class GlassEffectScopeImpl : GlassEffectScope {
    override var density: Float = 1f
    override var fontScale: Float = 1f
    override var size: Size = Size.Unspecified
    override var layoutDirection: LayoutDirection = LayoutDirection.Ltr
    private var minimumPadding: Float = 0f
    override var padding: Float = 0f
        set(value) {
            // Mirror 模糊可主动取消自己的外扩，融球和水滴仍需要独立的采样空间。
            field = if (value.isFinite()) value.coerceAtLeast(minimumPadding) else minimumPadding
        }
    override var renderEffect: RenderEffect? = null
    override val downsampleScale: Float = 1f

    // 按压和拖动会重建末端的 shader。只复用不依赖上游输入的首个滤镜，避免复用旧链。
    private var blurHead: RenderEffect? = null
    private var blurRadius = Float.NaN
    private var blurEdge = TileMode.Clamp

    internal fun appendBlur(radius: Float, edge: TileMode) {
        val input = renderEffect
        if (input != null) {
            renderEffect = BlurEffect(input, radius, radius, edge)
            return
        }
        if (blurHead == null || radius != blurRadius || edge != blurEdge) {
            blurHead = BlurEffect(null, radius, radius, edge)
            blurRadius = radius
            blurEdge = edge
        }
        renderEffect = blurHead
    }

    override fun obtainShader(key: String, source: String): GlassRuntimeShader =
        GlassShaderRegistry.obtainShared(source)

    fun update(scope: DrawScope): Boolean {
        val changed = scope.density != density || scope.fontScale != fontScale ||
            scope.size != size || scope.layoutDirection != layoutDirection
        if (changed) {
            density = scope.density
            fontScale = scope.fontScale
            size = scope.size
            layoutDirection = scope.layoutDirection
        }
        return changed
    }

    /**
     * 求值效果链。basePadding 是调用方预置的外扩（融球采样层要多铺出桥面 / 水滴的空间），
     * blur 等效果只会把它撑大、不会把它缩回去。
     */
    fun applyEffects(basePadding: Float = 0f, effects: GlassEffectScope.() -> Unit) {
        minimumPadding = basePadding.coerceAtLeast(0f)
        padding = minimumPadding
        renderEffect = null
        effects()
    }

    fun reset() {
        blurHead = null
        density = 1f
        fontScale = 1f
        size = Size.Unspecified
        layoutDirection = LayoutDirection.Ltr
        minimumPadding = 0f
        padding = 0f
        renderEffect = null
    }
}
