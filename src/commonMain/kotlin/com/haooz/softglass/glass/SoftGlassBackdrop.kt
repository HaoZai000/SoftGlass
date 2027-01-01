package com.haooz.softglass.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.platform.asSoftwareBitmap
import com.haooz.softglass.platform.createGlassImageBitmap
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/** 逐级模糊的壁纸金字塔，同一页面内的玻璃面板共享。 */
data class SoftGlassBackdrop(
    val levels: List<ImageBitmap>,
    val meanLuma: Float,
) {
    val levelCount: Int get() = levels.size
    internal val programs = SoftGlassPrograms()
}

private const val BASE_MAX_EDGE = 1024
private const val LEVEL_COUNT = 7

/** 每级降采样后追加的盒式模糊半径（该级 texel）。 */
private const val LEVEL_BLUR_RADIUS = 1

/** 第 1 级的等效 σ（第 0 级 texel）。 */
private const val LEVEL1_SIGMA = 3f

/**
 * 金字塔烘焙的可选本地加速钩子。
 *
 * 由宿主在启动时注入（例如 Android 侧用 Rust/JNI 实现）。输入第 0 级像素与尺寸，
 * 返回第 1 级至最后一级（第 0 级由调用方持有）。失败、级数或像素数不正确时回退内置实现。
 * 返回值必须与 [buildPyramidKotlin] 逐像素一致，否则玻璃外观会漂移。
 */
object SoftGlassBackdropAccelerator {
    var pyramidBuilder: ((pixels: IntArray, width: Int, height: Int, levelCount: Int, blurRadius: Int) -> Array<IntArray>?)? = null

    /** 调试用：同时跑一遍 Kotlin 实现逐像素对比，生产环境保持 false。 */
    var verify: Boolean = false
}

/** 由壁纸构建金字塔；逐级 1/2 降采样 + 三次盒式模糊。 */
fun prepareSoftGlassBackdrop(wallpaper: ImageBitmap): SoftGlassBackdrop? {
    if (wallpaper.width <= 0 || wallpaper.height <= 0) return null
    return runCatching {
        val base = scaleToMaxEdge(wallpaper.asSoftwareBitmap(), BASE_MAX_EDGE)
        val basePixels = base.toPixelMap().buffer

        val accelerated = SoftGlassBackdropAccelerator.pyramidBuilder?.let { build ->
            runCatching { build(basePixels, base.width, base.height, LEVEL_COUNT, LEVEL_BLUR_RADIUS) }
                .getOrNull()
                ?.takeIf { it.hasExpectedDimensions(base.width, base.height) }
                ?.let { arrayOf(basePixels, *it) }
        }
        val verify = SoftGlassBackdropAccelerator.verify
        val pyramid = if (accelerated != null && !verify) {
            accelerated
        } else {
            val reference = buildPyramidKotlin(basePixels, base.width, base.height)
            if (verify) {
                val mismatch = accelerated?.let { levels ->
                    reference.indices.firstOrNull { !reference[it].contentEquals(levels[it]) }
                }
                when {
                    accelerated == null -> println("SoftGlassPyramid fallback")
                    mismatch != null -> println("SoftGlassPyramid mismatch at level $mismatch, using fallback")
                    else -> println("SoftGlassPyramid verify ok")
                }
            }
            reference
        }

        val levels = ArrayList<ImageBitmap>(LEVEL_COUNT)
        var width = base.width
        var height = base.height
        // 缩放或硬件转软件时已得到独立底图。直接复用，避免再分配并转换一整张 ARGB 位图。
        // 小图若来自调用方，仍要保留快照，外部后续绘制不能改变已有层级。
        for (i in 0 until LEVEL_COUNT) {
            levels += if (i == 0 && base !== wallpaper) base
            else createGlassImageBitmap(pyramid[i], width, height)
            width = (width / 2).coerceAtLeast(1)
            height = (height / 2).coerceAtLeast(1)
        }
        SoftGlassBackdrop(levels = levels, meanLuma = meanLumaOf(levels.last()))
    }.getOrNull()
}

private fun Array<IntArray>.hasExpectedDimensions(width: Int, height: Int): Boolean {
    if (size != LEVEL_COUNT - 1) return false
    var w = width
    var h = height
    for (level in this) {
        w = (w / 2).coerceAtLeast(1)
        h = (h / 2).coerceAtLeast(1)
        if (level.size != w * h) return false
    }
    return true
}

/** 内置实现：逐级 1/2 降采样 + 三次盒式模糊，返回每级像素（含第 0 级）。 */
private fun buildPyramidKotlin(pixels: IntArray, width: Int, height: Int): Array<IntArray> {
    val levels = arrayOfNulls<IntArray>(LEVEL_COUNT)
    // 盒式模糊的中间缓冲只服务第 1 级起的层级，按其中最大的第 1 级分配一次后逐级复用，
    // 免掉每级新建一个 IntArray（原始实现共 6 次分配、约 1.4MB 清零）
    val scratch = IntArray(
        ((width / 2).coerceAtLeast(1) * (height / 2).coerceAtLeast(1)).coerceAtLeast(1),
    )
    var current = pixels
    var w = width
    var h = height
    levels[0] = current
    for (i in 1 until LEVEL_COUNT) {
        val nextW = (w / 2).coerceAtLeast(1)
        val nextH = (h / 2).coerceAtLeast(1)
        if (nextW == w && nextH == h) {
            levels[i] = current
            continue
        }
        current = downsample2x(current, w, h, nextW, nextH)
        w = nextW
        h = nextH
        boxBlurTriple(current, w, h, scratch)
        levels[i] = current
    }
    return levels.requireNoNulls()
}

data class LevelPair(val a: Int, val b: Int, val t: Float)

/** 把模糊半径（第 0 级 texel）映射为相邻两级与混合权重。 */
fun SoftGlassBackdrop.levelPair(
    radiusInBaseTexels: Float,
    levelCount: Int = this.levelCount,
): LevelPair {
    if (levelCount <= 1) return LevelPair(0, 0, 0f)
    val last = levelCount - 1
    val r = radiusInBaseTexels.coerceAtLeast(0f)
    if (r.isNaN() || r <= 1f) return LevelPair(0, 0, 0f)
    if (r < LEVEL1_SIGMA) {
        // 1 texel 以内保留原图，权重从这里的 0 连续增长到第一级的 1。
        return LevelPair(0, 1, (r - 1f) / (LEVEL1_SIGMA - 1f))
    }
    val lvl = (1f + ln(r / LEVEL1_SIGMA) / ln(2f)).coerceIn(0f, last.toFloat())
    val a = lvl.toInt().coerceIn(0, last)
    if (a >= last) return LevelPair(last, last, 0f)
    return LevelPair(a, a + 1, (lvl - a).coerceIn(0f, 1f))
}

/** 屏幕坐标到第 0 级纹理 texel 的仿射 `texPx = screenPx * (kx, ky) + (mx, my)`。 */
fun wallpaperTexMap(
    textureWidth: Int,
    textureHeight: Int,
    wallpaperScale: Float,
    wallpaperOffset: Offset,
    screenWidthPx: Float,
    screenHeightPx: Float,
): FloatArray {
    val w = screenWidthPx.coerceAtLeast(1f)
    val h = screenHeightPx.coerceAtLeast(1f)
    val tw = textureWidth.coerceAtLeast(1).toFloat()
    val th = textureHeight.coerceAtLeast(1).toFloat()

    val fitScale = minOf(w / tw, h / th)
    val fitOffX = (w - tw * fitScale) / 2f
    val fitOffY = (h - th * fitScale) / 2f
    val cover = maxOf(w / tw, h / th)
    val minScale = if (fitScale > 0f) cover / fitScale else 1f
    val s = maxOf(wallpaperScale, minScale)

    val kx = 1f / (s * fitScale)
    val ky = kx
    val mx = ((-w / 2f - wallpaperOffset.x) / s - fitOffX + w / 2f) / fitScale
    val my = ((-h / 2f - wallpaperOffset.y) / s - fitOffY + h / 2f) / fitScale
    return floatArrayOf(kx, ky, mx, my)
}

/** 把采样原点从变换后的窗口坐标还原到壁纸层的逻辑坐标。 */
fun untransformGlassOrigin(
    origin: Offset,
    scale: Float,
    translationY: Float,
    pivotX: Float,
    pivotY: Float,
): Offset {
    if (scale == 1f && translationY == 0f) return origin
    val s = if (scale == 0f) 1f else scale
    return Offset(
        x = (origin.x - pivotX) / s + pivotX,
        y = (origin.y - pivotY - translationY) / s + pivotY,
    )
}

private fun scaleToMaxEdge(src: ImageBitmap, maxEdge: Int): ImageBitmap {
    val longest = max(src.width, src.height)
    if (longest <= maxEdge) return src
    val f = maxEdge.toFloat() / longest
    val tw = (src.width * f).roundToInt().coerceAtLeast(1)
    val th = (src.height * f).roundToInt().coerceAtLeast(1)
    val out = ImageBitmap(tw, th, ImageBitmapConfig.Argb8888)
    Canvas(out).drawImageRect(
        image = src,
        srcOffset = IntOffset.Zero,
        srcSize = IntSize(src.width, src.height),
        dstOffset = IntOffset.Zero,
        dstSize = IntSize(tw, th),
        paint = Paint().apply { filterQuality = FilterQuality.Medium },
    )
    return out
}

private fun downsample2x(
    src: IntArray,
    width: Int,
    height: Int,
    outWidth: Int,
    outHeight: Int,
): IntArray {
    val fx = (width / outWidth).coerceAtLeast(1)
    val fy = (height / outHeight).coerceAtLeast(1)
    val count = fx * fy
    val out = IntArray(outWidth * outHeight)
    if (fx == 2 && fy == 2) {
        // 分开奇偶通道，四项和最多 1020，不会进位到相邻的 16 位槽。
        val mask = 0x00ff00ff
        for (y in 0 until outHeight) {
            val row = 2 * y * width
            for (x in 0 until outWidth) {
                val i = row + 2 * x
                val a = src[i]
                val b = src[i + 1]
                val c = src[i + width]
                val d = src[i + width + 1]
                val rb = (a and mask) + (b and mask) + (c and mask) + (d and mask)
                val ag = ((a ushr 8) and mask) + ((b ushr 8) and mask) +
                    ((c ushr 8) and mask) + ((d ushr 8) and mask)
                out[y * outWidth + x] = ((rb ushr 2) and mask) or (((ag ushr 2) and mask) shl 8)
            }
        }
        return out
    }
    for (y in 0 until outHeight) {
        for (x in 0 until outWidth) {
            var sa = 0
            var sr = 0
            var sg = 0
            var sb = 0
            for (dy in 0 until fy) {
                val sy = (y * fy + dy).coerceAtMost(height - 1)
                val row = sy * width
                for (dx in 0 until fx) {
                    val c = src[row + (x * fx + dx).coerceAtMost(width - 1)]
                    sa += (c ushr 24) and 0xFF
                    sr += (c shr 16) and 0xFF
                    sg += (c shr 8) and 0xFF
                    sb += c and 0xFF
                }
            }
            out[y * outWidth + x] =
                ((sa / count) shl 24) or ((sr / count) shl 16) or
                    ((sg / count) shl 8) or (sb / count)
        }
    }
    return out
}

// 半径固定为 1。横纵两遍都顺行访问，边界像素重复计入，仍然每遍独立向下取整。
private fun boxBlurTriple(pixels: IntArray, width: Int, height: Int, scratch: IntArray) {
    repeat(3) {
        for (y in 0 until height) {
            val first = y * width
            val last = first + width - 1
            if (width == 1) {
                scratch[first] = pixels[first]
                continue
            }
            scratch[first] = mean3(pixels[first], pixels[first], pixels[first + 1])
            for (i in first + 1 until last) scratch[i] = mean3(pixels[i - 1], pixels[i], pixels[i + 1])
            scratch[last] = mean3(pixels[last - 1], pixels[last], pixels[last])
        }
        for (y in 0 until height) {
            val above = (y - 1).coerceAtLeast(0) * width
            val row = y * width
            val below = (y + 1).coerceAtMost(height - 1) * width
            for (x in 0 until width) {
                pixels[row + x] = mean3(scratch[above + x], scratch[row + x], scratch[below + x])
            }
        }
    }
}

private fun mean3(a: Int, b: Int, c: Int): Int {
    val alpha = ((a ushr 24) + (b ushr 24) + (c ushr 24)) / 3
    val red = (((a ushr 16) and 255) + ((b ushr 16) and 255) + ((c ushr 16) and 255)) / 3
    val green = (((a ushr 8) and 255) + ((b ushr 8) and 255) + ((c ushr 8) and 255)) / 3
    val blue = ((a and 255) + (b and 255) + (c and 255)) / 3
    return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
}

private fun meanLumaOf(pixels: ImageBitmap): Float {
    val buffer = runCatching { pixels.toPixelMap().buffer }.getOrNull() ?: return 0.5f
    if (buffer.isEmpty()) return 0.5f
    var sum = 0f
    for (c in buffer) {
        sum += (0.2126f * ((c shr 16) and 0xFF) +
            0.7152f * ((c shr 8) and 0xFF) +
            0.0722f * (c and 0xFF)) / 255f
    }
    return sum / buffer.size
}
