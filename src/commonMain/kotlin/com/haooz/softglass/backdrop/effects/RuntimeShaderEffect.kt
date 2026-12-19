package com.haooz.softglass.backdrop.effects

import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.glass.SOFT_GLASS_LIVE_PLAIN_SHADER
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
    val variant = when {
        shaderString != SOFT_GLASS_LIVE_SHADER -> LiveShaderVariant.CUSTOM
        frame == null -> LiveShaderVariant.PLAIN
        frame.neighbors.isEmpty() && frame.drops.isEmpty() && frame.selfLight != null ->
            LiveShaderVariant.SELF_LIGHT
        frame.neighbors.isEmpty() && frame.drops.isEmpty() && frame.selfLight == null ->
            LiveShaderVariant.PLAIN
        else -> when (frame.neighbors.size.coerceIn(1, 4)) {
            1 -> LiveShaderVariant.MELT_1
            2 -> LiveShaderVariant.MELT_2
            3 -> LiveShaderVariant.MELT_3
            else -> LiveShaderVariant.MELT_4
        }
    }
    val source = when (variant) {
        LiveShaderVariant.PLAIN -> SOFT_GLASS_LIVE_PLAIN_SHADER
        LiveShaderVariant.SELF_LIGHT -> SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
        LiveShaderVariant.CUSTOM -> shaderString
        else -> softGlassLiveMeltShader(variant.neighborSlots)
    }
    // 不同变体与邻居槽数必须使用不同的缓存键；否则节点升到两邻居时会命中单邻居程序。
    val variantSuffix = when (variant) {
        LiveShaderVariant.PLAIN -> ":plain"
        LiveShaderVariant.SELF_LIGHT -> ":light"
        LiveShaderVariant.CUSTOM -> ""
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
