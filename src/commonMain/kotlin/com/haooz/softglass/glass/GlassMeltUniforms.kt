package com.haooz.softglass.glass

import androidx.compose.runtime.Immutable
import com.haooz.softglass.melt.GlassDrop
import com.haooz.softglass.melt.GlassMeltNeighbor
import com.haooz.softglass.platform.GlassRuntimeShader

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
) {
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
    for (i in 0 until 4) {
        val n = neighbors?.getOrNull(i)
        if (i < count && n != null) {
            // box.xy = 邻居中心 root 偏移；box.zw = 邻居未缩放的局部布局半宽高
            setFloatUniform("uMeltBox$i", n.centerX, n.centerY, n.halfWidth, n.halfHeight)
            setFloatUniform(
                "uMeltShape$i",
                n.cornerRadius.coerceAtLeast(0f),
                n.softness.coerceAtLeast(1e-3f),
                if (n.above) 1f else 0f,
                0f,
            )
            setFloatUniform("uMeltXform$i", n.scaleX, n.scaleY, n.distScale, 0f)
            uploadNeighborGeometry(i, n.geometry)
            uploadNeighborAppearance(i, n.appearance ?: selfAppearance ?: GlassMeltAppearance())
        } else {
            setFloatUniform("uMeltBox$i", 0f, 0f, 1f, 1f)
            setFloatUniform("uMeltShape$i", 0f, 1f, 0f, 0f)
            setFloatUniform("uMeltXform$i", 1f, 1f, 1f, 0f)
            uploadNeighborAppearance(i, selfAppearance ?: GlassMeltAppearance())
        }
    }
    val drops = frame?.drops
    val dropCount = (drops?.size ?: 0).coerceAtMost(4)
    setFloatUniform("uDropCount", dropCount.toFloat())
    for (i in 0 until 4) {
        val d = drops?.getOrNull(i)
        if (i < dropCount && d != null) {
            setFloatUniform("uDrop$i", d.x, d.y, d.radius.coerceAtLeast(0f), d.softness.coerceAtLeast(1e-3f))
            setFloatUniform(
                "uDropR$i",
                d.radiusX.coerceAtLeast(0f),
                d.radiusY.coerceAtLeast(0f),
                0f,
                0f,
            )
        } else {
            setFloatUniform("uDrop$i", 0f, 0f, 0f, 0f)
            setFloatUniform("uDropR$i", 0f, 0f, 0f, 0f)
        }
    }
    // 自己的光斑直接用自己的局部坐标；邻居的光斑按邻居索引对齐，供 shader 用外观权重淡入淡出。
    uploadMeltLight("uSelfLightA", "uSelfLightB", frame?.selfLight)
    val selfSx = (frame?.selfScaleX ?: 1f).coerceAtLeast(0.01f)
    val selfSy = (frame?.selfScaleY ?: 1f).coerceAtLeast(0.01f)
    val selfDist = (frame?.selfDistScale ?: 1f).coerceAtLeast(0.01f)
    for (i in 0 until 4) {
        val n = if (i < count) neighbors?.getOrNull(i) else null
        val l = n?.pressLight
        if (n != null && l != null) {
            val nDist = 0.5f * (n.scaleX + n.scaleY)
            val x = (n.centerX + l.x * n.scaleX) / selfSx
            val y = (n.centerY + l.y * n.scaleY) / selfSy
            val radius = l.radius * nDist / selfDist
            uploadMeltLightValues("uLightA$i", "uLightB$i", l.copy(x = x, y = y, radius = radius))
        } else {
            uploadMeltLight("uLightA$i", "uLightB$i", null)
        }
    }
    setFloatUniform("uMeltFade", frame?.fadePx ?: 0f)
    setFloatUniform("uMeltBleed", bleedPx.coerceAtLeast(0f))
}

private fun GlassRuntimeShader.uploadNeighborGeometry(index: Int, g: FloatArray) {
    if (g.size < 28) return
    setFloatUniform("uNearA$index", g[0], g[1], g[2], g[3])
    setFloatUniform("uNearB$index", g[4], g[5], g[6], g[7])
    setFloatUniform("uNearC$index", g[8], g[9], g[10], g[11])
    setFloatUniform("uNearD$index", g[12], g[13], g[14], g[15])
    setFloatUniform("uNearE$index", g[16], g[17], g[18], g[19])
    setFloatUniform("uNearF$index", g[20], g[21], g[22], g[23])
    setFloatUniform("uNearG$index", g[24], g[25], g[26], g[27])
}

private fun GlassRuntimeShader.uploadNeighborAppearance(index: Int, a: GlassMeltAppearance) {
    val gc = a.glassColor
    setFloatUniform("uAppA$index", gc.red, gc.green, gc.blue, a.glassColorMix)
    setFloatUniform("uAppB$index", a.unshade, a.saturation, a.brightness, a.colorPow)
    setFloatUniform("uAppC$index", a.innerWhite, a.innerMix, a.bodyDensity, a.darker)
    val dc = a.darkerColor
    setFloatUniform("uAppD$index", dc.red, dc.green, dc.blue, a.alpha)
    setFloatUniform(
        "uAppE$index",
        a.luminanceAmount,
        a.innerBottom,
        a.lightIntensity,
        a.lightOppositeIntensity,
    )
    val lv = a.luminanceValues
    setFloatUniform(
        "uAppL$index",
        lv.getOrElse(0) { 0f },
        lv.getOrElse(1) { 0f },
        lv.getOrElse(2) { 0f },
        lv.getOrElse(3) { 1f },
    )
    setFloatUniform(
        "uAppG$index",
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
        uploadMeltLightValues(nameA, nameB, light)
    }
}

private fun GlassRuntimeShader.uploadMeltLightValues(
    nameA: String,
    nameB: String,
    light: GlassPressLightSnapshot,
) {
    setFloatUniform(
        nameA,
        light.x,
        light.y,
        light.radius.coerceAtLeast(0f),
        light.intensity.coerceAtLeast(0f),
    )
    setFloatUniform(nameB, light.ambient, light.diffuse, light.heightRatio, light.noise)
}
