package com.haooz.softglass.glass

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

/**
 * 融球时需要在颈部连续混合的材质外观快照。
 *
 * 轮廓场已经统一成一份并集场；这里把会改变材质观感的参数一并快照下来，
 * shader 按并集场里各成员的归属权重逐像素混合，避免蓝/白按钮、有/无高光在颈部硬切。
 */
@Immutable
data class GlassMeltAppearance(
    val glassColor: Color = Color.White,
    val glassColorMix: Float = 0.1f,
    val unshade: Float = 0f,
    val saturation: Float = 2f,
    val brightness: Float = 0.05f,
    val colorPow: Float = 1.2f,
    val innerWhite: Float = 0.15f,
    val innerMix: Float = 0.4f,
    val bodyDensity: Float = 1f,
    val darker: Float = 0.08f,
    val darkerColor: Color = Color.Black,
    val alpha: Float = 1f,
    val luminanceAmount: Float = 0.12f,
    val innerBottom: Float = 0.05f,
    val lightIntensity: Float = 1.6f,
    val lightOppositeIntensity: Float = 0.8f,
    val burn: Float = 0f,
    val edgeHighlight: Boolean = true,
    val bgColorSaturation: Float = 0f,
    val bgColorBrightness: Float = 0f,
    val luminanceValues: List<Float> = listOf(0f, 2f, 0.5f, 0.8f),
)

fun SoftGlassStyle.toGlassMeltAppearance(): GlassMeltAppearance {
    val dc = darkerColor
    return GlassMeltAppearance(
        glassColor = glassColor,
        glassColorMix = glassColorMix,
        unshade = unshade,
        saturation = saturation,
        brightness = brightness,
        colorPow = colorPow,
        innerWhite = innerColorWhite,
        innerMix = innerColorMix,
        bodyDensity = bodyDensity,
        darker = darker,
        darkerColor = Color(dc.red, dc.green, dc.blue, 1f),
        alpha = alpha,
        luminanceAmount = luminanceAmount,
        innerBottom = innerBottom,
        lightIntensity = lightIntensity,
        lightOppositeIntensity = lightOppositeIntensity,
        burn = burn,
        edgeHighlight = edgeHighlight,
        bgColorSaturation = bgColorSaturation,
        bgColorBrightness = bgColorBrightness,
        luminanceValues = luminanceValues,
    )
}

/** 一个按压光斑在 owner 面板局部坐标里的快照（相对面板中心，px）。 */
@Immutable
data class GlassPressLightSnapshot(
    val x: Float,
    val y: Float,
    val radius: Float,
    val intensity: Float,
    val ambient: Float = 0.4f,
    val diffuse: Float = 0.4f,
    val heightRatio: Float = 0.4f,
    val noise: Float = 0.08f,
)

/**
 * 控件按压高光状态：由 InteractiveHighlight 驱动，传给同一控件的 drawBackdrop。
 *
 * 融球节点的 shader 会同时读取自己与邻居的光斑，按各自 p 坐标照亮整个并集场，
 * 高光就能像颜色一样连续铺过颈部，而不是只画在被按的那一颗上。
 */
class GlassPressLightState {
    /**
     * 按压光斑版本。绘制节点在效果观察 / draw 期读取它，只有自己与真正的融球邻居会随光斑失效，
     * 不再借用几何时钟触发全页效果链重算。
     */
    internal var version by mutableIntStateOf(0)
        private set
    internal var active = false
    internal var x = 0f
        private set
    internal var y = 0f
        private set
    internal var radius = 500f
        private set
    internal var intensity = 0f
        private set
    internal var ambient = 0.4f
        private set
    internal var diffuse = 0.4f
        private set
    internal var heightRatio = 0.4f
        private set
    internal var noise = 0.08f
        private set
    private var cachedSnapshot: GlassPressLightSnapshot? = null
    private var snapshotDirty = true
    internal fun snapshot(): GlassPressLightSnapshot? {
        if (!active || intensity <= 0.002f || radius <= 0.001f) return null
        // 每帧每个邻居都会读同一份快照：字段只由 update 改写，缓存到下次变化再重建。
        if (snapshotDirty) {
            cachedSnapshot = GlassPressLightSnapshot(x, y, radius, intensity, ambient, diffuse, heightRatio, noise)
            snapshotDirty = false
        }
        return cachedSnapshot
    }

    /** 由高光动画状态驱动；只有真正变化时才通知融球节点重建。 */
    fun update(
        active: Boolean,
        x: Float,
        y: Float,
        radius: Float,
        intensity: Float,
        ambient: Float = 0.4f,
        diffuse: Float = 0.4f,
        heightRatio: Float = 0.4f,
        noise: Float = 0.08f,
    ) {
        val nextActive = active && intensity > 0.002f && radius > 0.001f
        if (this.active == nextActive &&
            (!nextActive || (this.x == x && this.y == y && this.radius == radius &&
                this.intensity == intensity && this.ambient == ambient && this.diffuse == diffuse &&
                this.heightRatio == heightRatio && this.noise == noise))
        ) return
        this.active = nextActive
        this.x = x
        this.y = y
        this.radius = radius
        this.intensity = intensity
        this.ambient = ambient
        this.diffuse = diffuse
        this.heightRatio = heightRatio
        this.noise = noise
        snapshotDirty = true
        version++
    }
    fun clear() = update(false, 0f, 0f, 500f, 0f)
}
