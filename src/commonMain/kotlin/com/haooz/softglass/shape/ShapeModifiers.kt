package com.haooz.softglass.shape

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 圆角矩形填充，不裁剪子节点。 */
@Composable
fun Modifier.continuousBackground(
    color: Color,
    cornerRadius: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier = background(color, ContinuousRoundedRectangle(cornerRadius, continuity = continuity))

/** 四角独立的圆角矩形填充。 */
@Composable
fun Modifier.continuousBackground(
    color: Color,
    topStart: Dp,
    topEnd: Dp,
    bottomEnd: Dp,
    bottomStart: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier = background(
    color,
    ContinuousRoundedRectangle(topStart, topEnd, bottomEnd, bottomStart, continuity),
)

/** 按圆角矩形裁剪子节点。 */
@Composable
fun Modifier.continuousClip(
    cornerRadius: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier {
    if (cornerRadius <= 0.dp) return this
    val shape = remember(cornerRadius, continuity) {
        ContinuousRoundedRectangle(cornerRadius, continuity = continuity)
    }
    return clip(shape)
}

/** 四角独立裁剪。 */
@Composable
fun Modifier.continuousClip(
    topStart: Dp,
    topEnd: Dp,
    bottomEnd: Dp,
    bottomStart: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier {
    if (topStart <= 0.dp && topEnd <= 0.dp && bottomEnd <= 0.dp && bottomStart <= 0.dp) return this
    val shape = remember(topStart, topEnd, bottomEnd, bottomStart, continuity) {
        ContinuousRoundedRectangle(topStart, topEnd, bottomEnd, bottomStart, continuity)
    }
    return clip(shape)
}

/** 裁剪 + 填充。 */
@Composable
fun Modifier.continuousSurface(
    color: Color,
    cornerRadius: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier = continuousSurface(color, cornerRadius, cornerRadius, cornerRadius, cornerRadius, continuity)

/** 四角独立的裁剪 + 填充。 */
@Composable
fun Modifier.continuousSurface(
    color: Color,
    topStart: Dp,
    topEnd: Dp,
    bottomEnd: Dp,
    bottomStart: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier {
    val shape = remember(topStart, topEnd, bottomEnd, bottomStart, continuity) {
        ContinuousRoundedRectangle(topStart, topEnd, bottomEnd, bottomStart, continuity)
    }
    if (topStart <= 0.dp && topEnd <= 0.dp && bottomEnd <= 0.dp && bottomStart <= 0.dp) {
        return background(color, shape)
    }
    return continuousShapeMask(shape, color)
}

/** G2 连续曲率圆角裁剪遮罩：离屏层 + 反相路径 Clear */
@Composable
private fun Modifier.continuousShapeMask(
    shape: ContinuousRoundedRectangle,
    backgroundColor: Color? = null,
): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val path = when (outline) {
            is Outline.Generic -> Path().apply { addOutline(outline) }
            is Outline.Rounded -> Path().apply { addRoundRect(outline.roundRect) }
            is Outline.Rectangle -> null
        }
        val outside = path?.let {
            Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, size.width, size.height))
                addPath(it)
            }
        }
        onDrawWithContent {
            if (path == null || outside == null) {
                if (backgroundColor != null) drawRect(backgroundColor)
                drawContent()
            } else {
                if (backgroundColor != null) drawPath(path, backgroundColor)
                drawContent()
                drawPath(outside, Color.Black, blendMode = BlendMode.Clear)
            }
        }
    }

/** 沿形状内侧描边，线宽完整落在形状内。 */
@Composable
fun Modifier.continuousBorder(
    width: Dp,
    color: Color,
    cornerRadius: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier = continuousBorder({ width }, { color }, cornerRadius, continuity)

/** 线宽与颜色在绘制期采样，动画不触发重组。 */
@Composable
fun Modifier.continuousBorder(
    width: () -> Dp,
    color: () -> Color,
    cornerRadius: Dp,
    continuity: Continuity = Continuity.Default,
): Modifier = continuousBorder(width, color, ContinuousRoundedRectangle(cornerRadius, continuity))

/** 直接使用裁剪所用的 G2 形状，圆形、胶囊和非对称四角也走同一条路径。 */
fun Modifier.continuousBorder(
    width: Dp,
    color: Color,
    shape: ContinuousRoundedRectangle,
): Modifier = continuousBorder({ width }, { color }, shape)

fun Modifier.continuousBorder(
    width: () -> Dp,
    color: () -> Color,
    shape: ContinuousRoundedRectangle,
): Modifier = drawWithCache {
    if (size.isEmpty()) return@drawWithCache onDrawWithContent { drawContent() }
    val edge = shape.createOutline(size, layoutDirection, this).toPath()
    val bounds = Rect(0f, 0f, size.width, size.height)
    // DstIn 只会在路径覆盖的片元上混合，描边外半侧不在填充片元里，清不掉；
    // 用偶奇规则构造形状外部路径再 Clear，抗锯齿遮罩与原填充轮廓一致。
    val outside = Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(bounds)
        addPath(edge)
    }
    val layerPaint = Paint()
    onDrawWithContent {
        drawContent()
        val stroke = width().toPx()
        val ink = color()
        if (stroke <= 0f || ink.alpha <= 0f) return@onDrawWithContent
        val canvas = drawContext.canvas
        canvas.saveLayer(bounds, layerPaint)
        drawPath(edge, ink, style = Stroke(stroke * 2f))
        drawPath(outside, Color.Black, blendMode = BlendMode.Clear)
        canvas.restore()
    }
}

/** 往当前 Path 追加一个圆角矩形。 */
fun Path.addContinuousRoundRect(
    width: Float,
    height: Float,
    cornerRadius: Float,
    continuity: Continuity = Continuity.Default,
): Path {
    if (width <= 0f || height <= 0f) return this
    val radius = cornerRadius.coerceIn(0f, minOf(width, height) * 0.5f)
    addPath(
        continuity.createRoundedRectangleOutline(
            Size(width, height), radius, radius, radius, radius,
        ).toPath()
    )
    return this
}

private fun Outline.toPath(): Path = when (this) {
    is Outline.Generic -> path
    else -> Path().apply { addOutline(this@toPath) }
}
