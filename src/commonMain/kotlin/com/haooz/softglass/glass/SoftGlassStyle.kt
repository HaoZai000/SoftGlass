package com.haooz.softglass.glass

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 方向光默认向量，模长约 0.849 时峰值亮度稳定。 */
val GlassLightDirection: Triple<Float, Float, Float> = Triple(-0.42f, 0.74f, -1.15f)

/** 柔光玻璃的完整渲染参数；几何量均为像素，不随 density 变化。 */
@Immutable
data class SoftGlassStyle(
    val cornerRadius: Dp = 28.dp, // 圆角半径 dp，没显式给半径时的缺省形状
    val edgeWidth: Float = 60f, // 倒角带宽度 px，折射和边光只发生在这条带内
    val edgePow: Float = 4f, // 倒角曲线幂次，越大边缘越陡、过渡越窄
    val slopeMode: Int = 0, // 预留：边缘法线斜率模式，未接入 shader
    val thickness: Float = 96f, // 折射厚度 px，越大折射位移越远
    val reflectOffset: Float = 600f, // 边缘反射采样偏移 px，模拟对外界高光的映射
    val refractionScale: Float = 1f, // 折射总倍率，0 即关闭折射并清零反射偏移
    val liquidRefraction: Boolean = false, // 液态折射：用位移场替换边缘折射采样
    val liquidLens: LiquidLens = LiquidLens(), // 液态折射的光学参数（带高/位移/色散）
    val refractIOR: Float = 3f, // 折射率，越大边缘弯折越强
    val reflectionStrength: Float = 0.8f, // 边缘反射色混入强度，0 即不混
    val reflectionLighten: Float = 1f, // 边缘反射再叠一层提亮的强度
    val colorPow: Float = 1.2f, // pow 色彩门控指数，整块颜色按它做幂运算
    val glassColor: Color = Color.White, // 玻璃整体色调
    val glassColorMix: Float = 0.1f, // 玻璃色调混入比例，0 即不染色
    val fill: GlassFill = NoneFill, // 填充方案：按主题/明暗换算出玻璃底色
    val tone: GlassTone = TokenTone, // 基调：在填充之前先定一组基础参数
    val alpha: Float = 1f, // 整块不透明度的总乘子
    val hit: Boolean = false, // 命中/按压态，折射率抬 0.2（仅静态路径）
    val innerBottom: Float = 0.05f, // 内区自下而上的加亮量，做出底部渐亮
    val unshade: Float = 0f, // 用玻璃色调覆盖 RGB 的比例，0 即保留折射色
    val usePowGate: Boolean = true, // 是否启用 colorPow 的幂色彩门控
    val lightDirection: Triple<Float, Float, Float> = GlassLightDirection, // 方向光向量 x/y/z
    val lightAngleRange: Float = 1f, // 光的入射角衰减范围，1 最宽、光线最柔
    val lightIntensity: Float = 1.6f, // 主光强度
    val lightOppositeIntensity: Float = 0.8f, // 背侧补光强度
    val bgColorSaturation: Float = 0f, // 大模糊底色的饱和度，1 为原样
    val bgColorBrightness: Float = 0f, // 大模糊底色的亮度偏移
    val luminanceValues: List<Float> = listOf(0f, 2f, 0.5f, 0.8f), // 亮度曲线三次多项式系数 a/b/c/d
    val luminanceAmount: Float = 0.12f, // 亮度曲线的作用量，0 即不校色
    val luminanceCurveMode: Int = 1, // 预留：亮度曲线模式，未接入 shader
    val saturation: Float = 2.0f, // 折射色饱和度，1 为原样
    val brightness: Float = 0.05f, // 折射色亮度偏移
    val innerColorWhite: Float = 0.15f, // 内区底色往白提亮的量
    val innerColorMix: Float = 0.4f, // 内区混入底色（gcr）的比例
    val bodyDensity: Float = 0.85f, // 玻璃体浓度，1 为参考实现（压暗约 30%），越小越像纯窗口
    val burn: Float = 0f, // 亮部 burn 指数，0 关；越大亮处压得越狠
    val darker: Float = 0f, // 暗部压色强度，按亮度区间渐入
    val darkerColor: Color = Color(0.07874f, 0.02848f, 0.09278f), // 暗部压向的目标色
    val darkerRange: Pair<Float, Float> = 0.6f to 1f, // 压色生效的亮度区间（起/止）
    val pressLightCenterFall: Float = 0f, // 预留：按压中心光的衰减，未接入 shader
    val pressLightCenterStrength: Float = 0f, // 预留：按压中心光强度
    val pressLightCenterPeak: Float = 0f, // 预留：按压中心光峰值
    val pressRingStrength: List<Float> = listOf(0f, 0f), // 预留：按压环光强度（内外两段）
    val edgeHighlight: Boolean = true, // 是否绘制边缘高光
    val edgeLightFalloff: Float = 1f, // 边光向内衰减的终点，越小越贴边
    val smallBlurRadius: Float = 32f, // 小模糊半径 px，决定采样金字塔取哪一级
    val bigBlurRadius: Float = 500f, // 大模糊半径 px，大底色固定取最粗一级
    val backdropGain: Float = 1f, // 采样色增益，只乘在金字塔采样色上，不动光照与调色
    val debugView: Int = 0, // 调试视图：1 边缘场 / 2 内外区 / 3 原始模糊底色
) {
    /** 照明参数按固定档位取值，不随采样源亮度变化。 */
    fun adapted(meanLuma: Float): SoftGlassStyle = this

    /** 先套基调再套填充，产出交给 shader 的最终样式。 */
    fun filled(isDark: Boolean): SoftGlassStyle = fill.apply(tone.apply(this), isDark)
}

/**
 * 液态玻璃的 lens 参数
 *
 * 几何量用 dp 给出，灌 uniform 时按当前 density 换成屏幕 px；折射带会被封顶在
 * 倒角带内，否则内区边界会出现位移跳变。默认值即全局口径：宽 10dp、位移 42dp；
 * 课程卡片这类小尺寸面板在调用处另给一套（5 / 25）。
 */
@Immutable
data class LiquidLens(
    val refractionHeight: Dp = 10.dp, // 折射带宽度 dp，超宽会被封顶在倒角带内
    val refractionAmount: Dp = 42.dp, // 边缘最大位移 dp，实际再乘 refractionScale
    val depthEffect: Boolean = true, // 叠加指向中心的径向梯度（参考实现的 depthEffect）
    val chromaticAberration: Float = 0f, // 色散强度，0 关；>0 时边缘做 7 次错位采样
)
