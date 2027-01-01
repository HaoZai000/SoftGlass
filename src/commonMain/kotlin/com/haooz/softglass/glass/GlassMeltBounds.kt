package com.haooz.softglass.glass

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 并集可能着色的局部像素范围。面板只负责分界线自己这一侧，水滴则要整个包住。
 * smooth-min 每次至多外鼓 k/4，椭圆的距离单位是短半轴，长轴需按比例补足。
 */
internal fun GlassMeltUniforms.drawBounds(size: Size): Rect {
    var halo = 0f
    if (neighbors.isNotEmpty()) {
        var maxSoftness = 0f
        var factor = 0f
        for (i in neighbors.indices) {
            maxSoftness = max(maxSoftness, neighbors[i].softness)
            // 各项都取最小距离、最大软度时外鼓最大，逐次代入 smooth-min。
            factor += 0.25f * (1f - factor) * (1f - factor)
        }
        halo = (maxSoftness * factor + fadePx) / selfDistScale.coerceAtLeast(0.01f)
    }
    for (i in drops.indices) halo += drops[i].softness * 0.25f
    val margin = ceil(halo + 1f)
    var left = -margin
    var top = -margin
    var right = size.width + margin
    var bottom = size.height + margin
    for (i in drops.indices) {
        val drop = drops[i]
        val extra = halo / min(drop.radiusX, drop.radiusY).coerceAtLeast(0.001f)
        val rx = drop.radiusX * (1f + extra) + 1f
        val ry = drop.radiusY * (1f + extra) + 1f
        val x = size.width * 0.5f + drop.x
        val y = size.height * 0.5f + drop.y
        left = min(left, x - rx)
        top = min(top, y - ry)
        right = max(right, x + rx)
        bottom = max(bottom, y + ry)
    }
    return Rect(-ceil(-left), -ceil(-top), ceil(right), ceil(bottom))
}
