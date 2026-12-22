package com.haooz.softglass.backdrop.effects

import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_SHADER
import com.haooz.softglass.glass.softGlassLiveMeltShader
import com.haooz.softglass.internal.LiveShaderBuildScope
import com.haooz.softglass.internal.LiveShaderVariant
import com.haooz.softglass.internal.glassChain
import com.haooz.softglass.internal.glassRuntimeShaderEffect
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
        frame.neighbors.size <= 2 -> LiveShaderVariant.MELT_2
        else -> LiveShaderVariant.MELT_4
    }
    val source = when (variant) {
        LiveShaderVariant.SELF_LIGHT -> SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
        LiveShaderVariant.CUSTOM -> shaderString
        else -> softGlassLiveMeltShader(variant.neighborSlots)
    }
    // 缓存键按邻居槽数区分：2 槽与 4 槽是两份独立的 GPU 程序。
    val variantSuffix = when (variant) {
        LiveShaderVariant.SELF_LIGHT -> ":light"
        LiveShaderVariant.CUSTOM -> ""
        LiveShaderVariant.DROPS -> ":drops"
        else -> ":melt${variant.neighborSlots}"
    }
    val scopedKey = LiveShaderBuildScope.scopedKey(key + variantSuffix)
    // 建 shader 时记下当前外扩量，applySoftGlass 自己折算采样层尺寸，调用点不用传
    val shader = LiveShaderBuildScope.with(padding) {
        LiveShaderBuildScope.withShaderVariant(variant) {
            obtainShader(scopedKey, source).apply(block)
        }
    }
    renderEffect = renderEffect.glassChain(glassRuntimeShaderEffect(shader, uniformShaderName))
}
