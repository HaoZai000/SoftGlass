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
 * 返回 [levelCount] 级像素（含第 0 级）；返回 null 或长度不符时必须回退内置实现。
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

        val accelerated = SoftGlassBackdropAccelerator.pyramidBuilder
            ?.invoke(basePixels, base.width, base.height, LEVEL_COUNT, LEVEL_BLUR_RADIUS)
            ?.takeIf { it.size == LEVEL_COUNT - 1 }
            ?.let { arrayOf(basePixels, *it) }

        val pyramid = accelerated ?: buildPyramidKotlin(basePixels, base.width, base.height)
        if (SoftGlassBackdropAccelerator.verify) {
            if (accelerated == null) {
                println("SoftGlassPyramid fallback")
            } else {
                val reference = buildPyramidKotlin(basePixels, base.width, base.height)
                var same = true
                for (i in 0 until LEVEL_COUNT) {
                    if (!accelerated[i].contentEquals(reference[i])) {
                        same = false
                        println("SoftGlassPyramid mismatch at level $i")
                    }
                }
                if (same) println("SoftGlassPyramid verify ok")
            }
        }

        val levels = ArrayList<ImageBitmap>(LEVEL_COUNT)
        var width = base.width
        var height = base.height
        for (i in 0 until LEVEL_COUNT) {
            levels += createGlassImageBitmap(pyramid[i], width, height)
            width = (width / 2).coerceAtLeast(1)
            height = (height / 2).coerceAtLeast(1)
        }
        SoftGlassBackdrop(levels = levels, meanLuma = meanLumaOf(levels.last()))
    }.getOrNull()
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
        boxBlurTriple(current, w, h, LEVEL_BLUR_RADIUS, scratch)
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
    if (r <= 1f) return LevelPair(0, 0, 0f)
    if (r < LEVEL1_SIGMA) {
        return LevelPair(0, 1, (r / LEVEL1_SIGMA).coerceIn(0f, 1f))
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

private fun boxBlurTriple(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    scratch: IntArray,
) {
    if (radius <= 0) return
    repeat(3) {
        boxPass(pixels, scratch, width, height, radius, horizontal = true)
        boxPass(scratch, pixels, width, height, radius, horizontal = false)
    }
}

private fun boxPass(
    src: IntArray,
    dst: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    horizontal: Boolean,
) {
    val outer = if (horizontal) height else width
    val inner = if (horizontal) width else height
    val step = if (horizontal) 1 else width
    val lineStart = if (horizontal) width else 1
    val count = 2 * radius + 1

    for (o in 0 until outer) {
        val base = o * lineStart
        var sa = 0
        var sr = 0
        var sg = 0
        var sb = 0
        for (i in -radius..radius) {
            val c = src[base + i.coerceIn(0, inner - 1) * step]
            sa += (c ushr 24) and 0xFF
            sr += (c shr 16) and 0xFF
            sg += (c shr 8) and 0xFF
            sb += c and 0xFF
        }
        for (i in 0 until inner) {
            dst[base + i * step] =
                ((sa / count) shl 24) or
                    ((sr / count) shl 16) or
                    ((sg / count) shl 8) or
                    (sb / count)

            val outC = src[base + (i - radius).coerceIn(0, inner - 1) * step]
            val inC = src[base + (i + radius + 1).coerceIn(0, inner - 1) * step]
            sa += ((inC ushr 24) and 0xFF) - ((outC ushr 24) and 0xFF)
            sr += ((inC shr 16) and 0xFF) - ((outC shr 16) and 0xFF)
            sg += ((inC shr 8) and 0xFF) - ((outC shr 8) and 0xFF)
            sb += (inC and 0xFF) - (outC and 0xFF)
        }
    }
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
