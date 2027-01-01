package com.haooz.softglass.backdrop.effects

import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_SHADER
import com.haooz.softglass.glass.softGlassLiveMeltShader
import com.haooz.softglass.internal.glassChain
import com.haooz.softglass.internal.glassRuntimeShaderEffect
import com.haooz.softglass.internal.LiveShaderBuildScope
import com.haooz.softglass.internal.LiveShaderVariant
import com.haooz.softglass.platform.GlassRuntimeShader
import com.haooz.softglass.platform.isRuntimeShaderEffectSupported

fun GlassEffectScope.runtimeShaderEffect(
    key: String,
    shaderString: String,
    uniformShaderName: String,
    block: GlassRuntimeShader.() -> Unit,
) {
    if (!isRuntimeShaderEffectSupported()) return
    val frame = LiveShaderBuildScope.meltFrame
    val needsMelt = frame != null && (frame.neighbors.isNotEmpty() || frame.drops.isNotEmpty())
    val variant = when {
        shaderString != SOFT_GLASS_LIVE_SHADER -> LiveShaderVariant.CUSTOM
        !needsMelt -> LiveShaderVariant.SELF_LIGHT
        frame.neighbors.isEmpty() -> LiveShaderVariant.DROPS
        frame.neighbors.size == 1 -> LiveShaderVariant.MELT_1
        frame.neighbors.size == 2 -> LiveShaderVariant.MELT_2
        else -> LiveShaderVariant.MELT_4
    }
    val source = when (variant) {
        LiveShaderVariant.SELF_LIGHT -> SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
        LiveShaderVariant.CUSTOM -> shaderString
        else -> softGlassLiveMeltShader(variant.neighborSlots)
    }
    // 按源码共享编译结果，创建 RenderEffect 时各节点都获得独立的 uniform 快照。
    // 建 shader 时记下当前外扩量，applySoftGlass 自己折算采样层尺寸，调用点不用传
    val shader = LiveShaderBuildScope.with(padding) {
        LiveShaderBuildScope.withShaderVariant(variant) {
            obtainShader(key, source).apply(block)
        }
    }
    renderEffect = renderEffect.glassChain(glassRuntimeShaderEffect(shader, uniformShaderName))
}
