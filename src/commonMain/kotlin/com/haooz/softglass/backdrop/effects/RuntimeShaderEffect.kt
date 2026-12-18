package com.haooz.softglass.backdrop.effects

import com.haooz.softglass.backdrop.GlassEffectScope
import com.haooz.softglass.internal.LiveShaderBuildScope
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
    // 融球节点用独立缓存键拿独立 shader 实例，其余节点仍按 key 共享
    val scopedKey = LiveShaderBuildScope.scopedKey(key)
    // 建 shader 时记下当前外扩量，applySoftGlass 自己折算采样层尺寸，调用点不用传
    val shader = LiveShaderBuildScope.with(padding) {
        obtainShader(scopedKey, shaderString).apply(block)
    }
    renderEffect = renderEffect.glassChain(glassRuntimeShaderEffect(shader, uniformShaderName))
}
