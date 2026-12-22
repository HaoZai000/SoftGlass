package com.haooz.softglass.internal

import com.haooz.softglass.glass.GlassMeltAppearance
import com.haooz.softglass.glass.GlassMeltUniforms

/** 当前效果链正在写入哪一类实时玻璃程序。 */
internal enum class LiveShaderVariant(val neighborSlots: Int) {
    /** 调用方自带源码，沿用完整融球 uniform 约定。 */
    CUSTOM(4),
    /** 兼容直接调用的普通程序；标准效果链已改用 [SELF_LIGHT]。 */
    PLAIN(0),
    /** 普通态与自身按压高光共用的程序，不包含融球邻居或水滴。 */
    SELF_LIGHT(0),
    /** 只有水滴链、没有邻居：不声明任何邻居 uniform / 并集代码。 */
    DROPS(0),
    /** 低邻居数特化值；标准效果链 1～2 个邻居走 [MELT_2]，3 个及以上走 [MELT_4]。 */
    MELT_1(1),
    MELT_2(2),
    MELT_3(3),
    /** 四个邻居完整版本。 */
    MELT_4(4),
}

/**
 * 正在构建的效果链外扩量与融球参数
 * 只在效果链求值期间（同步、同一线程）有值；求值结束即恢复原值。
 */
internal object LiveShaderBuildScope {
    var panelPadding: Float = 0f
        private set

    /** 当前节点的融球参数；null = 不参与融球。 */
    var meltFrame: GlassMeltUniforms? = null
        private set

    /** 融球节点的实例令牌：>0 时 shader 缓存键加后缀，uniform 互不覆盖。 */
    var instanceToken: Long = 0L
        private set

    /** 当前目标程序；决定 applySoftGlass 写哪一组 uniform。 */
    var shaderVariant: LiveShaderVariant = LiveShaderVariant.CUSTOM
        private set

    /** 本次效果链求值里 applySoftGlass 实际使用的 G2 圆角（px）；没调过就是 NaN。 */
    var appliedRadius: Float = Float.NaN
        private set

    /** 本次效果链求值里 applySoftGlass 使用的材质外观快照；邻居融球着色读取。 */
    var appliedAppearance: GlassMeltAppearance? = null
        private set

    fun recordAppliedRadius(radiusPx: Float) {
        appliedRadius = radiusPx
    }

    fun recordAppliedAppearance(appearance: GlassMeltAppearance) {
        appliedAppearance = appearance
    }

    inline fun <R> with(padding: Float, block: () -> R): R {
        val previous = panelPadding
        panelPadding = padding
        try {
            return block()
        } finally {
            panelPadding = previous
        }
    }

    inline fun <R> withMelt(frame: GlassMeltUniforms?, token: Long, block: () -> R): R {
        val previousFrame = meltFrame
        val previousToken = instanceToken
        val previousRadius = appliedRadius
        val previousAppearance = appliedAppearance
        meltFrame = frame
        instanceToken = if (frame != null) token else 0L
        appliedRadius = Float.NaN
        appliedAppearance = null
        try {
            return block()
        } finally {
            meltFrame = previousFrame
            instanceToken = previousToken
            appliedRadius = previousRadius
            appliedAppearance = previousAppearance
        }
    }

    inline fun <R> withShaderVariant(variant: LiveShaderVariant, block: () -> R): R {
        val previous = shaderVariant
        shaderVariant = variant
        try {
            return block()
        } finally {
            shaderVariant = previous
        }
    }

    /** 融球节点各自一份 shader 实例，避免同尺寸节点的邻居 uniform 互相覆盖。 */
    fun scopedKey(key: String): String = if (instanceToken == 0L) key else "$key#${instanceToken}"
}
