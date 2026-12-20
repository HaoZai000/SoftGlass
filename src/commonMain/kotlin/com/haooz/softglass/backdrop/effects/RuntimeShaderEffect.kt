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
    // 普通态也走带自高光的程序：uSelfLight 静默时直接原样返回颜色，画面与 PLAIN 一致。
    // 这样首次按压只改 uniform，不再额外编译第二份 GPU pipeline。
    val needsMelt = frame != null && (frame.neighbors.isNotEmpty() || frame.drops.isNotEmpty())
    val variant = when {
        shaderString != SOFT_GLASS_LIVE_SHADER -> LiveShaderVariant.CUSTOM
        needsMelt -> LiveShaderVariant.MELT_4
        else -> LiveShaderVariant.SELF_LIGHT
    }
    val source = when (variant) {
        LiveShaderVariant.SELF_LIGHT -> SOFT_GLASS_LIVE_SELF_LIGHT_SHADER
        LiveShaderVariant.CUSTOM -> shaderString
        else -> softGlassLiveMeltShader(variant.neighborSlots)
    }
    // 融球固定用四槽超集：1→2→3→4 个邻居只改 uMeltCount，不因邻居数换程序再编译。
    val variantSuffix = when (variant) {
        LiveShaderVariant.SELF_LIGHT -> ":light"
        LiveShaderVariant.CUSTOM -> ""
        else -> ":melt4"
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
