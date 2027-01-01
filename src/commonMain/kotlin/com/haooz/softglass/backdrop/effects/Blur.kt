package com.haooz.softglass.backdrop.effects

import androidx.compose.ui.graphics.TileMode
import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.backdrop.GlassEffectScopeImpl
import com.haooz.softglass.platform.isRenderEffectSupported

/**
 * 模糊。采样层会按半径向外扩一圈（[padding]）：倒角带的折射、反射要往面板外面取样，
 * 采样层紧贴面板时这些取样只能截到贴边的那一行像素，滚动时那一行逐帧换色，边缘就跟着跳。
 */
fun GlassEffectScope.blur(radius: Float, edgeTreatment: TileMode = TileMode.Clamp) {
    if (!isRenderEffectSupported() || !radius.isFinite() || radius <= 0f) return

    if (radius > padding) padding = radius

    when (this) {
        is GlassEffectScopeImpl -> appendBlur(radius * downsampleScale, edgeTreatment)
    }
}
