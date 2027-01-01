package com.haooz.softglass.melt

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.Stable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 一颗水滴：相对主体面板中心的坐标 / 半径 / 与主体之间的桥软度，全是 px。
 * `radiusX` / `radiusY` 允许水滴在主体图层非等比缩放时反向拉成椭圆，抵消后屏幕空间仍是正圆。
 */
@Immutable
data class GlassDrop(
    val x: Float,
    val y: Float,
    val radius: Float,
    val softness: Float,
    val radiusX: Float = radius,
    val radiusY: Float = radius,
)

/** 水滴内容的挂载参数：从哪来（dx / dy）、缩放到多大、出场进度（out 0..1）。 */
@Immutable
data class GlassDropRide(
    val dx: Float,
    val dy: Float,
    val scale: Float,
    val out: Float,
)

private class Spring(var x: Float = 0f, var v: Float = 0f)

private class SpringSpec(val omega: Float, val zeta: Float) {
    val underdamped: Boolean = zeta <= 0.9995f
    val damping: Float = zeta * omega
    val dampedOmega: Float = if (underdamped) omega * sqrt(1f - zeta * zeta) else 0f
}

/** 弹簧参数与 liquid-glass 的 SPRINGS 同值：ω 是角频率、ζ 是阻尼比。 */
private object BudSprings {
    val body = SpringSpec(omega = 9f, zeta = 0.6f)
    val out = SpringSpec(omega = 10.8f, zeta = 0.75f)
    val back = SpringSpec(omega = 18f, zeta = 0.92f)
}

/**
 * 水滴链的时间常量，与 liquid-glass 的 BUD 一致：
 * 先等 117ms 让主体给出反应，第一颗再晚 50ms，后面每颗错开 20ms；
 * 后续水滴从上一颗的当前圆心出发，从 0.35 大小长到 1；
 * 软度在出场初段张开、贴近终点前收细，断开成独立圆球时 k ≈ 0。
 */
private object Bud {
    const val wait = 0.117f
    const val lead = 0.05f
    const val stagger = 0.02f
    const val seed = 0.35f
    const val grown = 0.55f
    const val grownStep = 0.05f
    const val overshoot = 0.06f
    const val softness = 0.26f
    const val closingFade = 0.6f
    /**
     * 原地收回时的最小缩放：玻璃倒角带宽是固定 px（搜索框约 60px），
     * 水滴半径缩到倒角带以内后整个圆都会落进强折射/边光区，看起来突然发亮。
     * 平滑缩到 0.72 后保持大小，让扩张中的主体面板先把它盖住再消失。
     */
    const val collapseMinScale = 0.72f
    const val resumeDuration = 0.18f
}

/**
 * 水滴链状态：主体是一块玻璃（`drawBackdrop(bud = state)`），最多 4 颗水滴从它的末端依次冒出，
 * 每颗都是一个圆，经由 shader 的 smooth-min 与主体、前一颗融在一起；收回时逐颗融回去。
 *
 * 用 [rememberGlassBudState] 创建，配合 [Modifier.glassBudRide] 让水滴上的内容（图标 / 文字）跟着水滴走。
 */
@Stable
class GlassBudState internal constructor(
    count: Int,
    initialPanelWidthPx: Float,
    initialPanelHeightPx: Float,
    initialGapPx: Float,
    val collapseInPlace: Boolean = false,
) {
    val count: Int = count.coerceIn(0, 4)

    // 原地收回期间可能再次展开，记住切换瞬间的位置和大小，避免跳到终点或重新播出场延时。
    private class Pose(val offset: Float, val scale: Float, val progress: Float)
    private var poses: Array<Pose>? = null
    private var resumeTime = Bud.resumeDuration

    /** 主体面板宽（px）。面板宽度动画期间可逐帧更新，不重建状态、不打断水滴弹簧。 */
    var panelWidthPx: Float = initialPanelWidthPx.takeIf { it.isFinite() && it >= 0f } ?: 0f
        private set
    var panelHeightPx: Float = initialPanelHeightPx.takeIf { it.isFinite() && it >= 0f } ?: 0f
        private set
    var gapPx: Float = initialGapPx.takeIf { it.isFinite() } ?: 0f
        private set

    /** 收回时冻结停靠位置（用于面板宽度同步变化，避免水滴跟着面板边缘漂移）。 */
    private var restOffsetX = 0f
    // 绘制水滴的节点自身的图层变换（按压缩放 / 拖拽位移）。
    // 水滴要抵消它，才能停在按钮槽位上，不被主体形变带着走。
    private var panelScaleX = 1f
    private var panelScaleY = 1f
    private var panelTx = 0f
    private var panelTy = 0f
    private var interactionScaleX = 1f
    private var interactionScaleY = 1f
    private var interactionTx = 0f
    private var interactionTy = 0f
    internal var version by mutableIntStateOf(0)
        private set

    /** 面板布局变化时同步几何：保留弹簧进度，只按新面板宽/高重算水滴停靠位。 */
    internal fun updateGeometry(
        panelWidthPx: Float,
        panelHeightPx: Float,
        gapPx: Float,
        restOffsetX: Float = 0f,
    ) {
        if (!panelWidthPx.isFinite() || !panelHeightPx.isFinite() || panelWidthPx < 0f || panelHeightPx < 0f ||
            !gapPx.isFinite() || !restOffsetX.isFinite()
        ) return
        if (this.panelWidthPx == panelWidthPx &&
            this.panelHeightPx == panelHeightPx &&
            this.gapPx == gapPx &&
            this.restOffsetX == restOffsetX
        ) return
        this.panelWidthPx = panelWidthPx
        this.panelHeightPx = panelHeightPx
        this.gapPx = gapPx
        this.restOffsetX = restOffsetX
        recompute()
        Snapshot.withoutReadObservation { version++ }
    }

    /**
     * 主体节点的图层变换（按压缩放 / 拖拽位移）。
     *
     * 水滴与主体共用同一份 shader，必然跟着主体缩放；这里反向抵消，
     * 让主体形变时水滴与右侧按钮保持原位、不被拖动。
     */
    fun updatePanelTransform(scaleX: Float, scaleY: Float, tx: Float, ty: Float) {
        if (!scaleX.isFinite() || !scaleY.isFinite() || !tx.isFinite() || !ty.isFinite()) return
        if (panelScaleX == scaleX && panelScaleY == scaleY && panelTx == tx && panelTy == ty) return
        panelScaleX = scaleX
        panelScaleY = scaleY
        panelTx = tx
        panelTy = ty
        recompute()
        Snapshot.withoutReadObservation { version++ }
    }

    /** 按压 / 拖拽水滴本体：缩放围绕水滴圆心，位移按 px 作用在水滴与图标上。 */
    fun updateInteraction(
        scaleX: Float,
        scaleY: Float,
        translationX: Float,
        translationY: Float,
    ) {
        if (!scaleX.isFinite() || !scaleY.isFinite() || !translationX.isFinite() || !translationY.isFinite() ||
            scaleX <= 0f || scaleY <= 0f
        ) return
        if (interactionScaleX == scaleX &&
            interactionScaleY == scaleY &&
            interactionTx == translationX &&
            interactionTy == translationY
        ) return
        interactionScaleX = scaleX
        interactionScaleY = scaleY
        interactionTx = translationX
        interactionTy = translationY
        recompute()
        Snapshot.withoutReadObservation { version++ }
    }

    /** 展开（水滴冒出）/ 收回。由 rememberGlassBudState 同步传入的 expanded。 */
    var expanded: Boolean = false
        internal set
    private val bodySpring = Spring()
    private val dropSprings = Array(this.count) { Spring() }
    private var budClock = 0f
    private var closing = 0f
    // 逐帧清空复用，避免动画期间每帧新建两个列表（列表内容只在同帧绘制中读取）
    private val dropsCache = ArrayList<GlassDrop>(this.count)
    private val ridesCache = ArrayList<GlassDropRide>(this.count)

    /** 当前水滴列表（shader uniform 用）；会订阅 [version]。 */
    internal fun frameDrops(): List<GlassDrop> {
        version
        return dropsCache
    }

    /** 第 [index] 颗水滴内容的位置 / 大小 / 进度；会订阅 [version]。 */
    fun ride(index: Int): GlassDropRide {
        version
        return ridesCache.getOrElse(index) { GlassDropRide(0f, 0f, 0f, 0f) }
    }
    val radius: Float get() = panelHeightPx * 0.5f

    /** 绘制层需要向四周外扩多少 px：盖住水滴的停靠位与弹簧过冲。 */
    val paddingPx: Float
        get() {
            if (count <= 0 || panelHeightPx <= 0f) return 0f
            val furthest = restX(count - 1) + radius
            val rightExtent = furthest - panelWidthPx * 0.5f
            val swing = (furthest - panelWidthPx * 0.5f) * Bud.overshoot
            return rightExtent + swing + 6f
        }
    private fun restX(index: Int): Float =
        panelWidthPx * 0.5f + gapPx + radius + index * (panelHeightPx + gapPx)

    /** 直接把状态摆到目标位置（首帧 / 减少动效场景）。 */
    internal fun snapTo(target: Boolean) {
        expanded = target
        poses = null
        resumeTime = Bud.resumeDuration
        bodySpring.x = if (target) 1f else 0f
        bodySpring.v = 0f
        budClock = if (target) 10f else 0f
        closing = if (target) 0f else 1f
        for (s in dropSprings) {
            s.x = if (target) 1f else 0f
            s.v = 0f
        }
        recompute()
        Snapshot.withoutReadObservation { version++ }
    }
    internal fun syncExpanded(value: Boolean) {
        if (expanded == value) return
        if (collapseInPlace && dropsCache.isNotEmpty()) {
            val interactionScale = 0.5f * (interactionScaleX + interactionScaleY)
            poses = Array(count) { i ->
                val ride = ridesCache[i]
                Pose(ride.dx - interactionTx, ride.scale / interactionScale, ride.out)
            }
            if (value) {
                budClock = Bud.wait + Bud.lead + (dropsCache.size - 1) * Bud.stagger
                resumeTime = 0f
            }
        } else {
            poses = null
            resumeTime = Bud.resumeDuration
        }
        expanded = value
    }

    /** 推进一帧；返回是否还有未收敛的运动。 */
    internal fun step(dt: Float): Boolean {
        val apart = expanded
        var moving = false
        if (apart) budClock += dt else budClock = 0f
        if (apart && resumeTime < Bud.resumeDuration) {
            resumeTime += dt
            if (resumeTime >= Bud.resumeDuration) poses = null else moving = true
        }

        // 主体弹簧：给水滴让位的时钟与 liquid-glass 的 budBody 同一条
        if (stepSpring(bodySpring, if (apart) 1f else 0f, if (apart) BudSprings.body else BudSprings.back, dt)) {
            moving = true
        }
        for (i in 0 until count) {
            val delay = if (i == 0) Bud.wait else Bud.wait + Bud.lead + (i - 1) * Bud.stagger
            val out = apart && budClock >= delay
            val spec = if (out) BudSprings.out else BudSprings.back
            val target = if (out) 1f else 0f
            if (stepSpring(dropSprings[i], target, spec, dt) || (apart && !out)) moving = true
        }
        val closingTarget = if (apart) 0f else 1f
        if (closing != closingTarget) {
            val delta = dt * 12f
            closing = if (apart) (closing - delta).coerceAtLeast(0f) else (closing + delta).coerceAtMost(1f)
            if (closing != closingTarget) moving = true
        }
        recompute()
        Snapshot.withoutReadObservation { version++ }
        return moving
    }
    private fun recompute() {
        val r = radius
        val softBase = panelHeightPx * Bud.softness
        // 第一颗水滴的起点：圆心在面板右端内侧、半径刚好与面板边缘相切。
        // d=0 时它完全藏在面板轮廓里，随后一边长大一边向停靠位移动，
        // 从面板端头鼓出一颗水珠、拉出颈部再断开成独立圆球（不是原地缩放 + 淡入）。
        val originX = panelWidthPx * 0.5f - r * Bud.seed
        val drops = dropsCache
        val rides = ridesCache
        drops.clear()
        rides.clear()
        val shrinkInPlace = collapseInPlace && !expanded
        val resume = GlassMeltMath.smooth(0f, Bud.resumeDuration, resumeTime)
        var previousX = originX
        val interactionScale = 0.5f * (interactionScaleX + interactionScaleY)
        val sAvg = 0.5f * (panelScaleX + panelScaleY)
        for (i in 0 until count) {
            val d = dropSprings[i].x.coerceIn(0f, 1f + Bud.overshoot)
            val layoutRest = restX(i)
            val rest = layoutRest + restOffsetX
            val normalSize = lerpF(
                Bud.seed,
                1f,
                GlassMeltMath.smooth(0f, min(1f, Bud.grown + i * Bud.grownStep), d),
            )
            val pose = poses?.get(i)
            var scale = normalSize
            var center = lerpF(previousX, rest, d)
            if (shrinkInPlace) {
                // 展开中途收回时可能还没长到最小安全尺寸，不能反向放大。
                val start = pose?.scale ?: 1f
                val progress = (d / (pose?.progress ?: 1f).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
                scale = lerpF(min(start, Bud.collapseMinScale), start, progress)
                center = rest + (pose?.offset ?: 0f)
            } else if (pose != null) {
                center = lerpF(layoutRest + pose.offset, center, resume)
                scale = lerpF(pose.scale, scale, resume)
            }
            previousX = center
            val size = scale * interactionScale
            val x = center + interactionTx
            val y = interactionTy
            // 图标在主体图层之外（不跟随主体缩放），位移仍按未变换的布局坐标。
            rides.add(
                GlassDropRide(
                    dx = x - layoutRest,
                    dy = y,
                    scale = size,
                    out = GlassMeltMath.clamp01(d),
                ),
            )
            // 近乎折叠的主体没有可用的逆变换，禁止把水滴放大成巨幅离屏图层。
            if (d > 0.001f && r > 0f && panelScaleX > 0.01f && panelScaleY > 0.01f) {
                val soft = softBase *
                    GlassMeltMath.smooth(0f, 0.15f, d) *
                    (1f - GlassMeltMath.smooth(0.8f, 1f, d)) *
                    (1f - Bud.closingFade * closing)
                // 抵消主体图层变换：主体按压放大 / 拖动时水珠原地不动
                drops.add(
                    GlassDrop(
                        x = (x - panelTx) / panelScaleX,
                        y = (y - panelTy) / panelScaleY,
                        radius = r * size / sAvg,
                        softness = (soft / sAvg).coerceAtLeast(1e-3f),
                        // 抵消主体的缩放，保留水滴自身的按压拉伸。
                        radiusX = r * scale * interactionScaleX / panelScaleX,
                        radiusY = r * scale * interactionScaleY / panelScaleY,
                    ),
                )
            }
        }
    }
}

/**
 * 创建并推进一团水滴链。
 *
 * 主体组件需要调用 `Modifier.drawBackdrop(..., bud = state)`（或 `Modifier.softGlass(..., bud = state)`），
 * 绘制层会自动向外扩出 [GlassBudState.paddingPx] 来容纳水滴；每颗水滴的内容用
 * `Modifier.glassBudRide(state, index)` 挂到水滴的停靠位置上。
 *
 * @param expanded true 时水滴从主体末端依次冒出，false 时收回
 * @param count 水滴数量（0..4）
 * @param panelWidthPx 主体面板宽（px）
 * @param panelHeightPx 主体面板高（px，水滴直径与它相同）
 * @param gapPx 水滴与主体、水滴与水滴之间的间隙（px）
 */
@Composable
fun rememberGlassBudState(
    expanded: Boolean,
    count: Int,
    panelWidthPx: Float,
    panelHeightPx: Float,
    gapPx: Float = with(LocalDensity.current) { 8.dp.toPx() },
    collapseInPlace: Boolean = false,
    restOffsetX: Float = 0f,
): GlassBudState {
    val state = remember(count, collapseInPlace) {
        GlassBudState(count, panelWidthPx, panelHeightPx, gapPx, collapseInPlace)
            .also { it.snapTo(expanded) }
    }
    // 面板尺寸变化（搜索框展开/收起宽度动画）时只更新几何，不重建状态：
    // 水滴弹簧继续跑，停靠位跟着面板边缘平滑移动。
    SideEffect {
        state.syncExpanded(expanded)
        state.updateGeometry(panelWidthPx, panelHeightPx, gapPx, restOffsetX)
    }
    LaunchedEffect(state, expanded) {
        var last = 0L
        var moving = true
        while (moving) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 1f / 60f
                else ((now - last) / 1_000_000_000f).coerceIn(1f / 240f, 1f / 30f)
                last = now
                moving = state.step(dt)
            }
        }
    }
    return state
}

/** 让水滴上的内容（图标 / 文字）跟着水滴走：位移动画 + 尺寸 + 出场淡入。 */
fun Modifier.glassBudRide(state: GlassBudState, index: Int): Modifier = graphicsLayer {
    val ride = state.ride(index)
    translationX = ride.dx
    translationY = ride.dy
    scaleX = ride.scale
    scaleY = ride.scale
    alpha = GlassMeltMath.smooth(0.5f, 0.9f, ride.out)
}

private fun stepSpring(s: Spring, target: Float, spec: SpringSpec, dt: Float): Boolean {
    val d = s.x - target
    val omega = spec.omega
    if (!spec.underdamped) {
        val b = s.v + omega * d
        val e = exp(-omega * dt)
        s.x = target + (d + b * dt) * e
        s.v = (s.v - omega * b * dt) * e
    } else {
        val wd = spec.dampedOmega
        val b = (s.v + spec.damping * d) / wd
        val e = exp(-spec.damping * dt)
        val cosT = cos(wd * dt)
        val sinT = sin(wd * dt)
        val x = (d * cosT + b * sinT) * e
        s.x = target + x
        s.v = e * wd * (b * cosT - d * sinT) - spec.damping * x
    }
    // 阈值跟目标量级走，像素弹簧不会在看不见的尾巴上一直抖
    val scale = max(1f, abs(target))
    val settled = abs(s.x - target) < 5e-4f * scale && abs(s.v) < 0.005f * scale
    if (settled) {
        s.x = target
        s.v = 0f
    }
    return !settled
}

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t
