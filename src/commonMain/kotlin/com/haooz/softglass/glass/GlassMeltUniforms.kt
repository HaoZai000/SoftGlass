package com.haooz.softglass.glass

import androidx.compose.runtime.Immutable
import com.haooz.softglass.melt.GlassDrop
import com.haooz.softglass.melt.GlassMeltNeighbor
import com.haooz.softglass.platform.GlassRuntimeShader

private val defaultMeltAppearance = GlassMeltAppearance()

// uniform 名表：每次上传都拼 "uMeltBox$i" 会产生大量短命字符串，提前展开成常量复用。
internal val meltBoxUniformNames = Array(4) { "uMeltBox$it" }
internal val meltShapeUniformNames = Array(4) { "uMeltShape$it" }
internal val meltXformUniformNames = Array(4) { "uMeltXform$it" }
internal val nearAUniformNames = Array(4) { "uNearA$it" }
internal val nearBUniformNames = Array(4) { "uNearB$it" }
internal val nearCUniformNames = Array(4) { "uNearC$it" }
internal val nearDUniformNames = Array(4) { "uNearD$it" }
internal val nearEUniformNames = Array(4) { "uNearE$it" }
internal val nearFUniformNames = Array(4) { "uNearF$it" }
internal val nearGUniformNames = Array(4) { "uNearG$it" }
internal val appAUniformNames = Array(4) { "uAppA$it" }
internal val appBUniformNames = Array(4) { "uAppB$it" }
internal val appCUniformNames = Array(4) { "uAppC$it" }
internal val appDUniformNames = Array(4) { "uAppD$it" }
internal val appEUniformNames = Array(4) { "uAppE$it" }
internal val appLUniformNames = Array(4) { "uAppL$it" }
internal val appGUniformNames = Array(4) { "uAppG$it" }
internal val lightAUniformNames = Array(4) { "uLightA$it" }
internal val lightBUniformNames = Array(4) { "uLightB$it" }
internal val dropUniformNames = Array(4) { "uDrop$it" }
internal val dropRUniformNames = Array(4) { "uDropR$it" }

/**
 * 一帧融球参数（全部 px、以本节点面板中心为原点）。
 *
 * null 表示不参与融球：走原 shader 路径，行为与之前完全一致。
 */
@Immutable
data class GlassMeltUniforms(
    val neighbors: List<GlassMeltNeighbor> = emptyList(),
    val drops: List<GlassDrop> = emptyList(),
    /** 分界交叉淡入带宽（root px）。 */
    val fadePx: Float = 0f,
    /** 本节点视觉缩放（graphicsLayer 按压 / 拖拽拉伸）：shader 把局部 px 乘它换算到 root 系。 */
    val selfScaleX: Float = 1f,
    val selfScaleY: Float = 1f,
    /** 本节点等效距离缩放：局部 px 距离 × 它 ≈ root px 距离。 */
    val selfDistScale: Float = 1f,
    /** 本节点自己的按压光斑（面板局部 px、中心为原点）。 */
    val selfLight: GlassPressLightSnapshot? = null,
)

/** 平台 shader 实现可挂一份融球 uniform 写入状态：整帧无融球时跳过重复的默认值重灌。 */
internal interface MeltUniformHost {
    val meltUniformState: MeltUniformState
}

internal class MeltUniformState {
    /** true：当前 shader 上的融球 uniform 已经是「无邻居 / 无水滴 / 无光斑」默认态且可跳过。 */
    var defaultsApplied: Boolean = false

    /** 邻居 / 水滴各槽位是否写过初值，以及上一次处于活动状态的槽位掩码（只重置真正用过的槽）。 */
    var neighborInitialized: Boolean = false
    var neighborActiveMask: Int = 0
    var dropInitialized: Boolean = false
    var dropActiveMask: Int = 0

    /** 每个邻居槽上次灌入的几何 / 外观快照引用：引用不变时跳过重复的 28+ 标量写参。 */
    val neighborGeometryRefs = arrayOfNulls<FloatArray>(4)
    val neighborAppearanceRefs = arrayOfNulls<GlassMeltAppearance>(4)
}

/** 精简程序的共用采样函数读这一个 uniform；无融球外扩时钳制回面板本身。 */
internal fun GlassRuntimeShader.applyPlainGlassUniforms() {
    setFloatUniform("uMeltBleed", 0f)
}

/** 仅自身按压高光：只写两个 vec4，不触碰任何邻居 / 水滴 / 外观 uniform。 */
internal fun GlassRuntimeShader.applySelfLightUniforms(light: GlassPressLightSnapshot?) {
    setFloatUniform("uMeltBleed", 0f)
    uploadMeltLight("uSelfLightA", "uSelfLightB", light)
}

/**
 * 融球投影只消费几何场：只写邻居形状、水滴和自变换，
 * 不上传邻居外观、按压光源与分界参数。
 */
internal fun GlassRuntimeShader.applyMeltGeometryUniforms(frame: GlassMeltUniforms?) {
    val state = (this as? MeltUniformHost)?.meltUniformState
    val neighbors = frame?.neighbors
    val count = (neighbors?.size ?: 0).coerceAtMost(4)
    setFloatUniform("uMeltCount", count.toFloat())
    setFloatUniform(
        "uSelfXform",
        frame?.selfScaleX ?: 1f,
        frame?.selfScaleY ?: 1f,
        frame?.selfDistScale ?: 1f,
        0f,
    )
    val activeMask = (1 shl count) - 1
    if (state == null || !state.neighborInitialized ||
        activeMask != 0 || state.neighborActiveMask != 0
    ) {
        val prevMask = state?.neighborActiveMask ?: 0
        val initialized = state?.neighborInitialized == true
        for (i in 0 until 4) {
            val n = neighbors?.getOrNull(i)
            if (i < count && n != null) {
                setFloatUniform(meltBoxUniformNames[i], n.centerX, n.centerY, n.halfWidth, n.halfHeight)
                setFloatUniform(
                    meltShapeUniformNames[i],
                    n.cornerRadius.coerceAtLeast(0f),
                    n.softness.coerceAtLeast(1e-3f),
                    if (n.above) 1f else 0f,
                    0f,
                )
                setFloatUniform(meltXformUniformNames[i], n.scaleX, n.scaleY, n.distScale, 0f)
                if (state == null || state.neighborGeometryRefs[i] !== n.geometry) {
                    uploadNeighborGeometry(i, n.geometry)
                    if (state != null) state.neighborGeometryRefs[i] = n.geometry
                }
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                setFloatUniform(meltBoxUniformNames[i], 0f, 0f, 1f, 1f)
                setFloatUniform(meltShapeUniformNames[i], 0f, 1f, 0f, 0f)
                setFloatUniform(meltXformUniformNames[i], 1f, 1f, 1f, 0f)
            }
        }
        if (state != null) {
            state.neighborInitialized = true
            state.neighborActiveMask = activeMask
        }
    }
    val drops = frame?.drops
    val dropCount = (drops?.size ?: 0).coerceAtMost(4)
    setFloatUniform("uDropCount", dropCount.toFloat())
    val dropMask = (1 shl dropCount) - 1
    if (state == null || !state.dropInitialized ||
        dropMask != 0 || state.dropActiveMask != 0
    ) {
        val prevMask = state?.dropActiveMask ?: 0
        val initialized = state?.dropInitialized == true
        for (i in 0 until 4) {
            val d = drops?.getOrNull(i)
            if (i < dropCount && d != null) {
                setFloatUniform(
                    dropUniformNames[i],
                    d.x,
                    d.y,
                    d.radius.coerceAtLeast(0f),
                    d.softness.coerceAtLeast(1e-3f),
                )
                setFloatUniform(
                    dropRUniformNames[i],
                    d.radiusX.coerceAtLeast(0f),
                    d.radiusY.coerceAtLeast(0f),
                    0f,
                    0f,
                )
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                setFloatUniform(dropUniformNames[i], 0f, 0f, 0f, 0f)
                setFloatUniform(dropRUniformNames[i], 0f, 0f, 0f, 0f)
            }
        }
        if (state != null) {
            state.dropInitialized = true
            state.dropActiveMask = dropMask
        }
    }
}

/**
 * 把融球参数灌进 shader。
 *
 * uniform 全部平铺命名（uMeltBox0..3 / uMeltShape0..3 / uDrop0..3）：
 * 两端 RuntimeShader 的按名灌参都不支持数组元素，只能一只只 vec4 写。
 */
internal fun GlassRuntimeShader.applyMeltUniforms(
    frame: GlassMeltUniforms?,
    bleedPx: Float,
    selfAppearance: GlassMeltAppearance? = null,
    neighborCapacity: Int = 4,
    /** 目标程序是否声明了 uMeltLookSame（自建融球变体才有；自定义源码不灌）。 */
    supportsLookSame: Boolean = false,
) {
    val capacity = neighborCapacity.coerceIn(0, 4)
    val state = (this as? MeltUniformHost)?.meltUniformState
    // frame == null 时整组 uniform 都回落默认值；已经灌过默认值的 shader 上重复灌 60+ 个值纯属浪费
    if (frame == null && state != null && state.defaultsApplied) return
    val neighbors = frame?.neighbors
    val count = (neighbors?.size ?: 0).coerceAtMost(4)
    setFloatUniform("uMeltCount", count.toFloat())
    setFloatUniform(
        "uSelfXform",
        frame?.selfScaleX ?: 1f,
        frame?.selfScaleY ?: 1f,
        frame?.selfDistScale ?: 1f,
        0f,
    )
    val activeMask = (1 shl count) - 1
    if (state == null || !state.neighborInitialized ||
        activeMask != 0 || state.neighborActiveMask != 0
    ) {
        val prevMask = state?.neighborActiveMask ?: 0
        val initialized = state?.neighborInitialized == true
        for (i in 0 until capacity) {
            val n = neighbors?.getOrNull(i)
            if (i < count && n != null) {
                // box.xy = 邻居中心 root 偏移；box.zw = 邻居未缩放的局部布局半宽高
                setFloatUniform(meltBoxUniformNames[i], n.centerX, n.centerY, n.halfWidth, n.halfHeight)
                setFloatUniform(
                    meltShapeUniformNames[i],
                    n.cornerRadius.coerceAtLeast(0f),
                    n.softness.coerceAtLeast(1e-3f),
                    if (n.above) 1f else 0f,
                    0f,
                )
                setFloatUniform(meltXformUniformNames[i], n.scaleX, n.scaleY, n.distScale, 0f)
                if (state == null || state.neighborGeometryRefs[i] !== n.geometry) {
                    uploadNeighborGeometry(i, n.geometry)
                    if (state != null) state.neighborGeometryRefs[i] = n.geometry
                }
                val appearance = n.appearance ?: selfAppearance ?: defaultMeltAppearance
                if (state == null || state.neighborAppearanceRefs[i] !== appearance) {
                    uploadNeighborAppearance(i, appearance)
                    if (state != null) state.neighborAppearanceRefs[i] = appearance
                }
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                // 未写过初值、或上一次这个槽是活动的（现在要清回默认）
                setFloatUniform(meltBoxUniformNames[i], 0f, 0f, 1f, 1f)
                setFloatUniform(meltShapeUniformNames[i], 0f, 1f, 0f, 0f)
                setFloatUniform(meltXformUniformNames[i], 1f, 1f, 1f, 0f)
                val appearance = selfAppearance ?: defaultMeltAppearance
                uploadNeighborAppearance(i, appearance)
                if (state != null) state.neighborAppearanceRefs[i] = appearance
            }
        }
        if (state != null) {
            state.neighborInitialized = true
            state.neighborActiveMask = activeMask
        }
    }
    val drops = frame?.drops
    val dropCount = (drops?.size ?: 0).coerceAtMost(4)
    setFloatUniform("uDropCount", dropCount.toFloat())
    val dropMask = (1 shl dropCount) - 1
    if (state == null || !state.dropInitialized ||
        dropMask != 0 || state.dropActiveMask != 0
    ) {
        val prevMask = state?.dropActiveMask ?: 0
        val initialized = state?.dropInitialized == true
        for (i in 0 until 4) {
            val d = drops?.getOrNull(i)
            if (i < dropCount && d != null) {
                setFloatUniform(
                    dropUniformNames[i],
                    d.x,
                    d.y,
                    d.radius.coerceAtLeast(0f),
                    d.softness.coerceAtLeast(1e-3f),
                )
                setFloatUniform(
                    dropRUniformNames[i],
                    d.radiusX.coerceAtLeast(0f),
                    d.radiusY.coerceAtLeast(0f),
                    0f,
                    0f,
                )
            } else if (!initialized || (prevMask and (1 shl i)) != 0) {
                setFloatUniform(dropUniformNames[i], 0f, 0f, 0f, 0f)
                setFloatUniform(dropRUniformNames[i], 0f, 0f, 0f, 0f)
            }
        }
        if (state != null) {
            state.dropInitialized = true
            state.dropActiveMask = dropMask
        }
    }
    // 自己的光斑直接用自己的局部坐标；邻居的光斑按邻居索引对齐，供 shader 用外观权重淡入淡出。
    uploadMeltLight("uSelfLightA", "uSelfLightB", frame?.selfLight)
    val selfSx = (frame?.selfScaleX ?: 1f).coerceAtLeast(0.01f)
    val selfSy = (frame?.selfScaleY ?: 1f).coerceAtLeast(0.01f)
    val selfDist = (frame?.selfDistScale ?: 1f).coerceAtLeast(0.01f)
    for (i in 0 until capacity) {
        val n = if (i < count) neighbors?.getOrNull(i) else null
        val l = n?.pressLight
        if (n != null && l != null) {
            val nDist = 0.5f * (n.scaleX + n.scaleY)
            val x = (n.centerX + l.x * n.scaleX) / selfSx
            val y = (n.centerY + l.y * n.scaleY) / selfSy
            val radius = l.radius * nDist / selfDist
            uploadMeltLightValues(
                lightAUniformNames[i], lightBUniformNames[i],
                x, y, radius,
                l.intensity, l.ambient, l.diffuse, l.heightRatio, l.noise,
            )
        } else {
            uploadMeltLight(lightAUniformNames[i], lightBUniformNames[i], null)
        }
    }
    setFloatUniform("uMeltFade", frame?.fadePx ?: 0f)
    setFloatUniform("uMeltBleed", bleedPx.coerceAtLeast(0f))
    if (supportsLookSame) {
        // 邻居外观与自身一致时 shader 直接走 glassSelfLook()：加权和恒等于自身材质。
        var lookSame = frame != null && selfAppearance != null
        if (lookSame && count > 0) {
            val self = selfAppearance!!
            var i = 0
            while (i < count) {
                val n = neighbors?.getOrNull(i)
                if (n != null && (n.appearance ?: self) != self) {
                    lookSame = false
                    break
                }
                i++
            }
        }
        setFloatUniform("uMeltLookSame", if (lookSame) 1f else 0f)
    }
    if (state != null) state.defaultsApplied = frame == null
}

private fun GlassRuntimeShader.uploadNeighborGeometry(index: Int, g: FloatArray) {
    if (g.size < 28) return
    setFloatUniform(nearAUniformNames[index], g[0], g[1], g[2], g[3])
    setFloatUniform(nearBUniformNames[index], g[4], g[5], g[6], g[7])
    setFloatUniform(nearCUniformNames[index], g[8], g[9], g[10], g[11])
    setFloatUniform(nearDUniformNames[index], g[12], g[13], g[14], g[15])
    setFloatUniform(nearEUniformNames[index], g[16], g[17], g[18], g[19])
    setFloatUniform(nearFUniformNames[index], g[20], g[21], g[22], g[23])
    setFloatUniform(nearGUniformNames[index], g[24], g[25], g[26], g[27])
}

private fun GlassRuntimeShader.uploadNeighborAppearance(index: Int, a: GlassMeltAppearance) {
    val gc = a.glassColor
    setFloatUniform(appAUniformNames[index], gc.red, gc.green, gc.blue, a.glassColorMix)
    setFloatUniform(appBUniformNames[index], a.unshade, a.saturation, a.brightness, a.colorPow)
    setFloatUniform(appCUniformNames[index], a.innerWhite, a.innerMix, a.bodyDensity, a.darker)
    val dc = a.darkerColor
    setFloatUniform(appDUniformNames[index], dc.red, dc.green, dc.blue, a.alpha)
    setFloatUniform(
        appEUniformNames[index],
        a.luminanceAmount,
        a.innerBottom,
        a.lightIntensity,
        a.lightOppositeIntensity,
    )
    val lv = a.luminanceValues
    setFloatUniform(
        appLUniformNames[index],
        lv.getOrElse(0) { 0f },
        lv.getOrElse(1) { 0f },
        lv.getOrElse(2) { 0f },
        lv.getOrElse(3) { 1f },
    )
    setFloatUniform(
        appGUniformNames[index],
        a.burn,
        if (a.edgeHighlight) 1f else 0f,
        a.bgColorSaturation,
        a.bgColorBrightness,
    )
}

private fun GlassRuntimeShader.uploadMeltLight(
    nameA: String,
    nameB: String,
    light: GlassPressLightSnapshot?,
) {
    if (light == null) {
        setFloatUniform(nameA, 0f, 0f, 0f, 0f)
        setFloatUniform(nameB, 0.4f, 0.4f, 0.4f, 0.08f)
    } else {
        uploadMeltLightValues(
            nameA, nameB,
            light.x, light.y, light.radius, light.intensity,
            light.ambient, light.diffuse, light.heightRatio, light.noise,
        )
    }
}

private fun GlassRuntimeShader.uploadMeltLightValues(
    nameA: String,
    nameB: String,
    x: Float,
    y: Float,
    radius: Float,
    intensity: Float,
    ambient: Float,
    diffuse: Float,
    heightRatio: Float,
    noise: Float,
) {
    setFloatUniform(
        nameA,
        x,
        y,
        radius.coerceAtLeast(0f),
        intensity.coerceAtLeast(0f),
    )
    setFloatUniform(nameB, ambient, diffuse, heightRatio, noise)
}
