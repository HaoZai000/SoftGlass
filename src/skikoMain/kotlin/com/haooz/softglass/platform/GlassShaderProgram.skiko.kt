package com.haooz.softglass.platform

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode

actual class GlassShaderProgram actual constructor(source: String) {
    private val builder = RuntimeShaderBuilder(RuntimeEffect.makeForShader(source))
    private val paint = Paint().apply { isAntiAlias = true }

    // 面板尺寸 / 融球 uniform 每帧都会重灌：值未变时跳过 Skia 写参
    private val uniforms = UniformCache()
    actual fun setFloat(name: String, value: Float) {
        if (uniforms.setFloat1(name, value)) builder.uniform(name, value)
    }
    actual fun setFloat2(name: String, x: Float, y: Float) {
        if (uniforms.setFloat2(name, x, y)) builder.uniform(name, x, y)
    }
    actual fun setFloat3(name: String, x: Float, y: Float, z: Float) {
        if (uniforms.setFloat3(name, x, y, z)) builder.uniform(name, x, y, z)
    }
    actual fun setFloat4(name: String, x: Float, y: Float, z: Float, w: Float) {
        if (uniforms.setFloat4(name, x, y, z, w)) builder.uniform(name, x, y, z, w)
    }
    actual fun setInt(name: String, value: Int) {
        if (uniforms.setInt1(name, value)) builder.uniform(name, value)
    }
    actual fun setSampler(name: String, bitmap: ImageBitmap) {
        builder.child(name, bitmap.asSkiaBitmap().makeShader(sampling = SamplingMode.LINEAR))
    }
    actual fun draw(
        canvas: androidx.compose.ui.graphics.Canvas,
        width: Float,
        height: Float,
        blend: GlassBlend,
    ) {
        paint.shader = builder.makeShader()
        paint.blendMode = when (blend) {
            GlassBlend.LIGHTEN -> BlendMode.LIGHTEN
            GlassBlend.NORMAL -> BlendMode.SRC_OVER
        }
        canvas.skiaCanvas.drawRect(Rect.makeWH(width, height), paint)
    }
}

// toPixelMap 提供未预乘的 ARGB。按 BGRA 写入后保留直通 alpha，避免半透明像素被再次反预乘。
actual fun createGlassImageBitmap(pixels: IntArray, width: Int, height: Int): ImageBitmap {
    val bytes = ByteArray(pixels.size * 4)
    var i = 0
    for (c in pixels) {
        bytes[i++] = (c and 0xFF).toByte()
        bytes[i++] = ((c shr 8) and 0xFF).toByte()
        bytes[i++] = ((c shr 16) and 0xFF).toByte()
        bytes[i++] = ((c ushr 24) and 0xFF).toByte()
    }
    val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL)
    return Image.makeRaster(info, bytes, width * 4).toComposeImageBitmap()
}

actual fun ImageBitmap.asSoftwareBitmap(): ImageBitmap = this
