package com.haooz.softglass.platform

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas

// 描边用 PorterDuff LIGHTEN 而非 API 29 的 BlendMode，兼容 minSdk 26；两者都是逐通道取最大值。
@RequiresApi(33)
actual class GlassShaderProgram actual constructor(source: String) {
    private val shader = RuntimeShader(source)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        setShader(this@GlassShaderProgram.shader)
        isFilterBitmap = true
    }

    // 描边用的 Xfermode 预先建好：原来每次 draw 都 new 一个 PorterDuffXfermode，
    // 卡片多时是一笔纯浪费，而且每次都让 Paint 变脏
    private val lightenXfermode = PorterDuffXfermode(PorterDuff.Mode.LIGHTEN)
    private var appliedBlend: GlassBlend? = null

    // 面板尺寸 / 融球 uniform 每帧都会重灌：值未变时跳过 RuntimeShader 写参
    private val uniforms = UniformCache()
    actual fun setFloat(name: String, value: Float) {
        if (uniforms.setFloat1(name, value)) shader.setFloatUniform(name, value)
    }
    actual fun setFloat2(name: String, x: Float, y: Float) {
        if (uniforms.setFloat2(name, x, y)) shader.setFloatUniform(name, x, y)
    }
    actual fun setFloat3(name: String, x: Float, y: Float, z: Float) {
        if (uniforms.setFloat3(name, x, y, z)) shader.setFloatUniform(name, x, y, z)
    }
    actual fun setFloat4(name: String, x: Float, y: Float, z: Float, w: Float) {
        if (uniforms.setFloat4(name, x, y, z, w)) shader.setFloatUniform(name, x, y, z, w)
    }
    actual fun setInt(name: String, value: Int) {
        if (uniforms.setInt1(name, value)) shader.setIntUniform(name, value)
    }
    actual fun setSampler(name: String, bitmap: ImageBitmap) {
        val bitmapShader = BitmapShader(
            bitmap.asAndroidBitmap(),
            Shader.TileMode.CLAMP,
            Shader.TileMode.CLAMP,
        ).apply { setFilterMode(BitmapShader.FILTER_MODE_LINEAR) }
        shader.setInputShader(name, bitmapShader)
    }
    actual fun draw(
        canvas: androidx.compose.ui.graphics.Canvas,
        width: Float,
        height: Float,
        blend: GlassBlend,
    ) {
        if (appliedBlend != blend) {
            paint.xfermode = when (blend) {
                GlassBlend.LIGHTEN -> lightenXfermode
                GlassBlend.NORMAL -> null
            }
            appliedBlend = blend
        }
        canvas.nativeCanvas.drawRect(0f, 0f, width, height, paint)
    }
}

actual fun createGlassImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap =
    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()

actual fun ImageBitmap.asSoftwareBitmap(): ImageBitmap {
    val raw = asAndroidBitmap()
    if (raw.config != Bitmap.Config.HARDWARE) return this
    val copy = raw.copy(Bitmap.Config.ARGB_8888, false) ?: return this
    return copy.asImageBitmap()
}
