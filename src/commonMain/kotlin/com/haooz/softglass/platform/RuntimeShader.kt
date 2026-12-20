package com.haooz.softglass.platform

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shader

/** 平台运行时 shader 的统一 uniform 接口。 */
interface GlassRuntimeShader {
    fun setFloatUniform(name: String, value: Float)
    fun setFloatUniform(name: String, value1: Float, value2: Float)
    fun setFloatUniform(name: String, value1: Float, value2: Float, value3: Float)
    fun setFloatUniform(name: String, value1: Float, value2: Float, value3: Float, value4: Float)
    fun setFloatUniform(name: String, values: FloatArray)
    fun setIntUniform(name: String, value: Int)
    fun setIntUniform(name: String, value1: Int, value2: Int)
    fun setIntUniform(name: String, value1: Int, value2: Int, value3: Int)
    fun setIntUniform(name: String, value1: Int, value2: Int, value3: Int, value4: Int)
    fun setIntUniform(name: String, values: IntArray)
    fun setColorUniform(name: String, color: Color)
}

expect fun createGlassRuntimeShader(source: String): GlassRuntimeShader

expect fun GlassRuntimeShader.asComposeShader(): Shader

/** 进程级共享编译程序池。 */
object GlassShaderRegistry {
    private val keyed = mutableMapOf<String, GlassRuntimeShader>()
    private val bySource = mutableMapOf<String, GlassRuntimeShader>()

    /** 每节点独占：uniform 在两次效果创建之间持续可变，适合融球投影这类持有实例的调用方。 */
    fun obtain(key: String, source: String): GlassRuntimeShader =
        keyed.getOrPut(key) { createGlassRuntimeShader(source) }

    /**
     * 按源码共享：用于创建 RenderEffect 的实时玻璃。
     *
     * Skia 会用当前 builder 的值复制出独立滤镜，因此每个节点仍拿自己的 uniform 快照；
     * 复用同一个 SkRuntimeEffect 可避免同内容的按钮 / 卡片反复生成 GPU pipeline。
     */
    fun obtainShared(source: String): GlassRuntimeShader =
        bySource.getOrPut(source) { createGlassRuntimeShader(source) }
}
