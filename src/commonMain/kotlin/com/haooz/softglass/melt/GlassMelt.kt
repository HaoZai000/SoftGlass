package com.haooz.softglass.melt

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.haooz.softglass.glass.GlassMeltAppearance
import com.haooz.softglass.glass.GlassPressLightSnapshot
import com.haooz.softglass.glass.GlassPressLightState
import com.haooz.softglass.glass.isCapsule
import com.haooz.softglass.shape.ContinuousRoundedRectangle
import com.haooz.softglass.shape.G2FieldCache
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 融球配置。
 *
 * @param reach 触发融球的距离阈值：两块玻璃的间隙 **小于** 它才融球，否则保持正常；按 density 换算 px。
 * 默认 8dp。间隙越小桥越粗，小于约 0.7×reach 时软度拉满。
 * @param maxNeighbors 每块玻璃最多融合的邻居数，封顶 4（shader 侧就是 4 组 uniform）。
 */
@Immutable
data class GlassMeltConfig(
    val enabled: Boolean = true,
    /** 默认 8dp：间隙 8dp 以内才触发融球，≥ 8dp 保持原样。 */
    val reach: Dp = 8.dp,
    val maxNeighbors: Int = 4,
)

/**
 * 融球组：组内任意两块柔光玻璃（`drawBackdrop` / `softGlass`）靠近到 [GlassMeltConfig.reach] 以内，
 * 轮廓、倒角、折射与高光会像两滴水一样融成一个身体，分开时再拉丝断开。
 *
 * **默认全局生效**：不在任何 [GlassMeltGroup] 里的玻璃也自动加入进程级共享注册表，任意控件靠近都会融球；
 * 组件不需要改任何调用方式。`GlassMeltGroup` 用来「圈定一组 + 换配置」，例如
 * `GlassMeltGroup(GlassMeltConfig(enabled = false)) { ... }` 关掉一棵子树的融球。
 * 相互重叠的玻璃（弹窗盖在面板上、按钮嵌在卡片里）不参与融合，只融真正「靠近 / 相邻」的。
 * 孤立的玻璃没有邻居时 shader / 外扩 padding 都走原路径，零额外开销。
 */
val LocalGlassMeltRegistry = compositionLocalOf<GlassMeltRegistry?> { null }

/** 包裹一组要互相融球的柔光组件。 */
@Composable
fun GlassMeltGroup(
    modifier: Modifier = Modifier,
    config: GlassMeltConfig = GlassMeltConfig(),
    content: @Composable () -> Unit,
) {
    val registry = remember(config) { GlassMeltRegistry(config) }
    CompositionLocalProvider(LocalGlassMeltRegistry provides registry) {
        Box(modifier) { content() }
    }
}

/**
 * 给非 `drawBackdrop` 的玻璃（如 `Modifier.softGlass` 静态壁纸路径）取一个融球句柄。
 *
 * 生命周期跟组合绑定：进入组合时加入 [GlassMeltGroup] 注册表，离开时摘除。
 * 用法：`val melt = rememberGlassMeltBinding(); Modifier.softGlass(..., melt = melt)`。
 */
@Composable
fun rememberGlassMeltBinding(enabled: Boolean = true): GlassMeltBinding? {
    val registry = if (enabled) LocalGlassMeltRegistry.current ?: GlassMeltRegistry.shared else null
    val binding = if (registry != null) remember(registry) { GlassMeltBinding(registry.newEntry()) } else null
    DisposableEffect(binding) {
        binding?.attach()
        onDispose { binding?.detach() }
    }
    return binding
}

/**
 * 一块玻璃的几何：`cx/cy/hx/hy/sx/sy` 是 root 视觉几何（含 graphicsLayer 缩放，给 shader 用），
 * `localHx/localHy` 与 `layoutCx/layoutCy` 是布局几何（剔除缩放，只用于融球判定与软度）。
 * `layoutCx/layoutCy` 由邻居计算按双方公共祖先局部系逐对填入；单测可直接构造。
 *
 * 整页或控件自身被缩放时视觉间距会变，但布局间距不变；判定走布局系才不会被误判靠近。
 */
internal data class MeltRect(
    val cx: Float,
    val cy: Float,
    val hx: Float,
    val hy: Float,
    val radius: Float,
    val order: Long,
    val sx: Float = 1f,
    val sy: Float = 1f,
    val localHx: Float = hx,
    val localHy: Float = hy,
    /** 布局系中心：视觉中心按祖先累计缩放还原（同一祖先缩放的节点平移项一致，差值即布局间距）。 */
    val layoutCx: Float = cx,
    val layoutCy: Float = cy,
)

/** 邻居给 shader 的参数（本节点面板中心为原点，px）。 */
@Immutable
class GlassMeltNeighbor(
    val centerX: Float,
    val centerY: Float,
    val halfWidth: Float,
    val halfHeight: Float,
    val cornerRadius: Float,
    val softness: Float,
    /** 邻居画在本层之上（分界处由它淡入）。 */
    val above: Boolean,
    /** 邻居相对 root 的视觉缩放（按压缩放 / 拉伸拖动）；G2 场在邻居自己的局部坐标系里求值后再映射回来。 */
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    /** 邻居的等效距离缩放（各向同性近似）：局部 px 的距离 × 它 ≈ root px。 */
    val distScale: Float = 1f,
    /**
     * 邻居的 G2 几何参数，28 个 float：A(ext.xy, bezA.xy) B(bezA.zw, bezB.xy)
     * C(bezB.zw, ends.xy) D(ends.zw, arc.xy) E(arc.zw, capsule, capEdge)
     * F(capR, capAxis, capA.xy) G(capBez.xyzw)。
     * 邻居走和自己同一个 G2 场，两块玻璃的并集场逐像素一致，桥面分界带里才没有颜色缝。
     */
    val geometry: FloatArray,
    /** 邻居的材质外观快照；null 时 shader 退回本节点外观，避免颈部闪色。 */
    val appearance: GlassMeltAppearance? = null,
    /** 邻居当前按压光斑（局部面板中心系）；融球时由所有成员共享。 */
    val pressLight: GlassPressLightSnapshot? = null,
)

/** 融球的纯数学部分，单独放出来给单测盯住。 */
internal object GlassMeltMath {

    fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v

    fun smooth(edge0: Float, edge1: Float, v: Float): Float {
        val t = clamp01((v - edge0) / (edge1 - edge0))
        return t * t * (3f - 2f * t)
    }

    /** 两个 AABB 的布局间隙：相交 / 重叠时为负；不响应 graphicsLayer 缩放。 */
    fun gap(a: MeltRect, b: MeltRect): Float =
        max(
            abs(b.layoutCx - a.layoutCx) - a.localHx - b.localHx,
            abs(b.layoutCy - a.layoutCy) - a.localHy - b.localHy,
        )

    /**
     * 间隙 → 桥软度 k（px）：间隙 ≥ reach 时为 0（完全不融），间隙 < reach 才开始有软度，
     * 间隙 ≤ 0.9×reach 时拉满到 2×reach（两场距离相等处最多外鼓 k/4 = reach/2）。
     *
     * 桥连上的条件是 k > 2×gap：满软度 2×reach 能在几乎整个阈值区间成桥（约到 0.91×reach），
     * 8dp 阈值下间隙 7dp 就能明显拉丝相接，≥ 8dp 严格为 0 保持原样。
     */
    fun softness(gap: Float, reach: Float): Float {
        if (reach <= 0f) return 0f
        if (gap >= reach) return 0f
        return 2f * reach * (1f - smooth(0.9f, 1f, gap / reach))
    }
}

/**
 * 全局几何时钟：节点自身通过 `graphicsLayer` 做按压缩放 / 拖拽位移时，布局不重排、
 * `onGloballyPositioned` 不会回调，融球邻居拿不到新位置。任何会改视觉变换的图层块调 [bumpGeometry]，
 * 所有融球节点都订阅它，下一帧按 `boundsInRoot()` 的实时几何重算。
 */
internal object GlassMeltClock {
    var geometryEpoch by mutableIntStateOf(0)
        private set

    private val listeners = ArrayList<() -> Unit>()

    fun addGeometryListener(listener: () -> Unit) {
        if (listeners.none { it === listener }) listeners.add(listener)
    }

    fun removeGeometryListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /**
     * 图层块是在绘制阶段执行的，那里对 snapshot state 的写入不会自动通知观察者，
     * 所以直接通知已注册的融球节点重画（下一帧按 boundsInRoot 的实时几何重算）。
     */
    fun bumpGeometry() {
        geometryEpoch++
        if (listeners.isEmpty()) return
        val snapshot = listeners.toTypedArray()
        for (l in snapshot) l()
    }
}

/**
 * 和 `graphicsLayer(block)` 一样，但每次图层变换更新都会通知融球几何重算。
 *
 * 按压缩放 / 拖拽拉伸的玻璃控件请用它代替 `Modifier.graphicsLayer`，否则融球仍按旧位置计算。
 */
fun Modifier.glassTransform(block: GraphicsLayerScope.() -> Unit): Modifier = composed {
    val tracker = remember { GlassTransformTracker() }
    graphicsLayer {
        block()
        if (tracker.update(this)) GlassMeltClock.bumpGeometry()
    }
}

/**
 * 记录图层上一次真正生效的几何变换，只有缩放 / 位移 / 旋转 / 原点变了才通知融球。
 *
 * 图层块每次绘制都会跑：无条件 bump 会让收听的节点重画、图层块再跑再 bump，
 * 变成永不停止的重绘死循环（CPU 占满、界面点不动、随后 ANR）。
 */
internal class GlassTransformTracker {
    private var sx = Float.NaN
    private var sy = Float.NaN
    private var tx = Float.NaN
    private var ty = Float.NaN
    private var rot = Float.NaN
    private var ox = Float.NaN
    private var oy = Float.NaN

    fun update(scope: GraphicsLayerScope): Boolean {
        val changed = scope.scaleX != sx || scope.scaleY != sy ||
            scope.translationX != tx || scope.translationY != ty ||
            scope.rotationZ != rot ||
            scope.transformOrigin.pivotFractionX != ox || scope.transformOrigin.pivotFractionY != oy
        if (changed) {
            sx = scope.scaleX
            sy = scope.scaleY
            tx = scope.translationX
            ty = scope.translationY
            rot = scope.rotationZ
            ox = scope.transformOrigin.pivotFractionX
            oy = scope.transformOrigin.pivotFractionY
        }
        return changed
    }
}

/** 融球几何监听：图层变换时重画本节点，让 onDrawBehind / 效果重建读取最新 bounds。 */
internal fun Modifier.glassMeltGeometryInvalidator(): Modifier = this then GlassMeltGeometryElement

private data object GlassMeltGeometryElement : ModifierNodeElement<GlassMeltGeometryNode>() {
    override fun create(): GlassMeltGeometryNode = GlassMeltGeometryNode()
    override fun update(node: GlassMeltGeometryNode) {}

    override fun InspectorInfo.inspectableProperties() {
        name = "glassMeltGeometryInvalidator"
    }
}

private class GlassMeltGeometryNode : Modifier.Node(), DrawModifierNode {
    private val listener: () -> Unit = { invalidateDraw() }

    override fun onAttach() {
        GlassMeltClock.addGeometryListener(listener)
    }

    override fun onDetach() {
        GlassMeltClock.removeGeometryListener(listener)
    }

    override fun ContentDrawScope.draw() {
        drawContent()
    }
}

@Stable
class GlassMeltRegistry internal constructor(internal val config: GlassMeltConfig) {

    companion object {
        /** 没有 [GlassMeltGroup] 时的全局默认注册表：任意柔光控件靠近都能融球。 */
        internal val shared: GlassMeltRegistry by lazy { GlassMeltRegistry(GlassMeltConfig()) }
    }

    internal val entries = ArrayList<GlassMeltEntry>()

    /** 有节点加入 / 离开 / 位置尺寸圆角变化时递增；融球节点通过读它订阅重绘。 */
    internal var version by mutableIntStateOf(0)
        private set

    private var nextId = 1L
    private var nextOrder = 1L

    internal fun newEntry(): GlassMeltEntry = GlassMeltEntry(this, nextId++, nextOrder++)

    internal fun attach(entry: GlassMeltEntry) {
        if (entry !in entries) {
            entries.add(entry)
            version++
        }
    }

    internal fun detach(entry: GlassMeltEntry) {
        if (entries.remove(entry)) version++
    }

    internal fun bump() {
        version++
    }
}

internal class GlassMeltEntry(
    val registry: GlassMeltRegistry,
    val id: Long,
    val order: Long,
) {
    var coordinates: LayoutCoordinates? = null
    var radius = 0f
        private set

    /** 本节点当前材质外观快照，由 applySoftGlass 上报；邻居融球着色按它混合。 */
    var appearance: GlassMeltAppearance? = null

    /** 本节点按压高光状态：owner 与融球邻居的 shader 都会读取。 */
    var pressLight: GlassPressLightState? = null

    fun updateAppearance(value: GlassMeltAppearance?) {
        if (appearance == value) return
        appearance = value
        registry.bump()
    }

    fun updatePressLight(value: GlassPressLightState?) {
        if (pressLight === value) return
        pressLight = value
        registry.bump()
    }

    /** onGloballyPositioned 上报：布局位置 / 尺寸变了就 bump，让邻居重算。 */
    fun onPositioned(coords: LayoutCoordinates) {
        if (!coords.isAttached) return
        coordinates = coords
        registry.bump()
    }

    /** shader 实际使用的圆角（G2 场半径）；自己在算自己时用的就是这个值，邻居必须一致。 */
    fun updateRadius(cornerRadius: Float) {
        if (!cornerRadius.isFinite() || cornerRadius < 0f) return
        if (cornerRadius == radius) return
        radius = cornerRadius
        registry.bump()
    }

    /**
     * 实时视觉 rect：读 `boundsInRoot()`（自带位移 / 缩放，供 shader 渲染与拖拽跟手）。
     * 融球判定用的布局中心由 `neighbors` 按双方公共祖先坐标逐对换算，避免把自身缩放算进去。
     */
    fun currentRect(): MeltRect? {
        val coords = coordinates ?: return null
        if (!coords.isAttached) return null
        val lw = coords.size.width.toFloat()
        val lh = coords.size.height.toFloat()
        if (lw <= 1f || lh <= 1f) return null
        val b = try {
            coords.boundsInRoot()
        } catch (_: Exception) {
            return null
        }
        if (b.width <= 1f || b.height <= 1f) return null
        val sx = (b.width / lw).coerceAtLeast(0.01f)
        val sy = (b.height / lh).coerceAtLeast(0.01f)
        return MeltRect(
            cx = b.center.x,
            cy = b.center.y,
            hx = b.width * 0.5f,
            hy = b.height * 0.5f,
            radius = radius,
            order = order,
            sx = sx,
            sy = sy,
            localHx = lw * 0.5f,
            localHy = lh * 0.5f,
        )
    }
}

/**
 * 两个节点在公共祖先局部坐标系里的布局 rect：逐对换算，不依赖全局绝对坐标。
 *
 * 不能拿「视觉中心 / 自身祖先缩放」当布局位置：组件自己的按压缩放层也挂在祖先链上，
 * 会把按下的控件整体拉向坐标系原点，造成拖一边融、拖另一边不融。
 * 换算到最近公共祖先的局部系会把两侧分支上的图层缩放都正确还原，只保留布局位移与拖拽平移。
 */
private fun mappedLayoutRect(
    entry: GlassMeltEntry,
    rect: MeltRect,
    ancestor: LayoutCoordinates,
): MeltRect? {
    val coords = entry.coordinates ?: return null
    if (!coords.isAttached) return null
    return try {
        val center = ancestor.localPositionOf(coords, Offset(rect.localHx, rect.localHy))
        rect.copy(layoutCx = center.x, layoutCy = center.y)
    } catch (_: Exception) {
        null
    }
}

/** 两个 LayoutCoordinates 的最近公共祖先（按布局节点层级对齐后上行）。 */
private fun findCommonAncestor(a: LayoutCoordinates, b: LayoutCoordinates): LayoutCoordinates? {
    var depthA = 0
    var node: LayoutCoordinates? = a
    while (node != null) {
        depthA++
        node = node.parentLayoutCoordinates
    }
    var depthB = 0
    node = b
    while (node != null) {
        depthB++
        node = node.parentLayoutCoordinates
    }
    var pa: LayoutCoordinates? = a
    var pb: LayoutCoordinates? = b
    var diff = depthA - depthB
    while (diff > 0 && pa != null) {
        pa = pa.parentLayoutCoordinates
        diff--
    }
    while (diff < 0 && pb != null) {
        pb = pb.parentLayoutCoordinates
        diff++
    }
    while (pa != null && pb != null) {
        if (pa === pb) return pa
        pa = pa.parentLayoutCoordinates
        pb = pb.parentLayoutCoordinates
    }
    return null
}

/**
 * 融球节点与 [GlassMeltGroup] 之间的句柄：注册表归属、当前几何、邻居计算都在这里。
 *
 * 由 `drawBackdrop` / `softGlass` 按节点创建一次（`remember`），节点 attach / detach 时挂上 / 摘掉。
 */
@Stable
class GlassMeltBinding internal constructor(internal val entry: GlassMeltEntry) {

    internal val registry: GlassMeltRegistry get() = entry.registry
    internal val order: Long get() = entry.order
    internal val id: Long get() = entry.id

    internal fun attach() = registry.attach(entry)

    internal fun detach() = registry.detach(entry)

    /**
     * 当前帧的邻居列表（最近的最多 4 个）。
     *
     * 会读 `registry.version`：调用方在 observeReads / draw 里读它，邻居一动就自动重算重绘。
     */
    internal fun neighbors(selfRect: MeltRect, density: Float): List<GlassMeltNeighbor> {
        registry.version // 订阅：任何节点移动 / 加入 / 离开都要重算
        GlassMeltClock.geometryEpoch // 订阅：任何图层变换（按压拉伸 / 拖拽）也要重算
        val config = registry.config
        if (!config.enabled) return emptyList()
        val reach = config.reach.value * density
        if (reach <= 0f) return emptyList()
        val maxNeighbors = config.maxNeighbors.coerceIn(0, 4)
        if (maxNeighbors == 0) return emptyList()

        val found = ArrayList<NeighborCandidate>(4)
        val selfCoords = entry.coordinates
        for (other in registry.entries) {
            if (other === entry || other.registry !== registry) continue
            val rect = other.currentRect() ?: continue
            val otherCoords = other.coordinates
            var selfLayout = selfRect
            var otherLayout = rect
            if (selfCoords != null && otherCoords != null &&
                selfCoords.isAttached && otherCoords.isAttached
            ) {
                val common = findCommonAncestor(selfCoords, otherCoords)
                val a = common?.let { mappedLayoutRect(entry, selfRect, it) }
                val b = common?.let { mappedLayoutRect(other, rect, it) }
                if (a != null && b != null) {
                    selfLayout = a
                    otherLayout = b
                }
            }
            val gap = GlassMeltMath.gap(selfLayout, otherLayout)
            // 层叠关系不融：一个完全包住另一个（按钮嵌在卡片 / 搜索框里、不可见的录制副本与本体同位）、
            // 或几乎整个叠在一起（弹窗盖面板）。两块并排的玻璃被按住拉近时只是部分相交，
            // 仍然按负间隙融合（gap < reach）。
            if (gap < 0f && (isNested(selfLayout, otherLayout) || isNested(otherLayout, selfLayout) ||
                    containmentRatio(selfLayout, otherLayout) > 0.85f)
            ) continue
            val soft = GlassMeltMath.softness(gap, reach)
            if (soft > 0.05f) {
                found.add(NeighborCandidate(other, rect, gap, soft))
            }
        }
        found.sortBy { it.gap }
        val count = min(found.size, maxNeighbors)
        val out = ArrayList<GlassMeltNeighbor>(count)
        val selfDistScale = 0.5f * (selfRect.sx + selfRect.sy)
        for (i in 0 until count) {
            val c = found[i]
            // 软度在布局系按 reach 算，shader 的并集场在 root 视觉系里跑：乘两节点共用的视觉缩放
            // （取双方均值保证两块玻璃算出同一个并集场，桥面分界不露缝）。
            val pairScale = 0.5f * (selfDistScale + 0.5f * (c.rect.sx + c.rect.sy))
            out.add(
                GlassMeltNeighbor(
                    // 中心偏移是 root px，shader 里先乘自身缩放换算到自身局部系再参与并集
                    centerX = c.rect.cx - selfRect.cx,
                    centerY = c.rect.cy - selfRect.cy,
                    // 局部布局半宽高：G2 场在邻居自己的未缩放局部系里求值，再按缩放映射
                    halfWidth = c.rect.localHx,
                    halfHeight = c.rect.localHy,
                    cornerRadius = c.rect.radius,
                    softness = c.soft * pairScale,
                    above = c.rect.order > selfRect.order,
                    scaleX = c.rect.sx,
                    scaleY = c.rect.sy,
                    distScale = 0.5f * (c.rect.sx + c.rect.sy),
                    geometry = packNeighborGeometry(c.rect.radius, c.rect.localHx * 2f, c.rect.localHy * 2f),
                    appearance = c.entry.appearance,
                    pressLight = c.entry.pressLight?.snapshot(),
                ),
            )
        }
        return out
    }

    /** 阴影用：邻居在节点本地坐标（左上角为原点，未缩放布局 px）里的圆角矩形。 */
    internal fun neighborBoxesLocal(width: Float, height: Float, density: Float): List<NeighborBox> {
        val rect = entry.currentRect() ?: return emptyList()
        val list = neighbors(rect, density)
        if (list.isEmpty()) return emptyList()
        // root 偏移 / 自身缩放 → 节点本地 px；邻居自己的缩放也要乘回它的视觉尺寸
        val invSx = 1f / rect.sx
        val invSy = 1f / rect.sy
        return list.map { n ->
            val cx = width * 0.5f + n.centerX * invSx
            val cy = height * 0.5f + n.centerY * invSy
            val hx = n.halfWidth * n.scaleX * invSx
            val hy = n.halfHeight * n.scaleY * invSy
            NeighborBox(
                left = cx - hx,
                top = cy - hy,
                right = cx + hx,
                bottom = cy + hy,
                radius = n.cornerRadius * ((n.scaleX * invSx + n.scaleY * invSy) * 0.5f),
            )
        }
    }

    private class NeighborCandidate(
        val entry: GlassMeltEntry,
        val rect: MeltRect,
        val gap: Float,
        val soft: Float,
    )
}

/** [inner] 是否完全落在 [outer] 里（留 1px 容差）：嵌套的玻璃层不是相邻控件，不参与融球。 */
private fun isNested(inner: MeltRect, outer: MeltRect): Boolean =
    inner.layoutCx - inner.localHx >= outer.layoutCx - outer.localHx - 1f &&
        inner.layoutCx + inner.localHx <= outer.layoutCx + outer.localHx + 1f &&
        inner.layoutCy - inner.localHy >= outer.layoutCy - outer.localHy - 1f &&
        inner.layoutCy + inner.localHy <= outer.layoutCy + outer.localHy + 1f

/** 交集面积 / 较小矩形面积：接近 1 表示一个几乎完全叠在另一个里。 */
private fun containmentRatio(a: MeltRect, b: MeltRect): Float {
    val ox = (min(a.layoutCx + a.localHx, b.layoutCx + b.localHx) -
        max(a.layoutCx - a.localHx, b.layoutCx - b.localHx)).coerceAtLeast(0f)
    val oy = (min(a.layoutCy + a.localHy, b.layoutCy + b.localHy) -
        max(a.layoutCy - a.localHy, b.layoutCy - b.localHy)).coerceAtLeast(0f)
    val areaA = 4f * a.localHx * a.localHy
    val areaB = 4f * b.localHx * b.localHy
    val minArea = min(areaA, areaB)
    if (minArea <= 1e-3f) return 0f
    return ox * oy / minArea
}

internal data class NeighborBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val radius: Float,
)

/**
 * 打包一个邻居的 G2 几何（28 个 float），布局与 shader 的 uNearA..G 一致。
 * 和 applySoftGlass / applySizeAndRadius 灌自身几何走同一份 G2FieldCache，数值逐位相同。
 */
internal fun packNeighborGeometry(radiusPx: Float, width: Float, height: Float): FloatArray {
    val maxR = min(width, height) * 0.5f
    val r = radiusPx.coerceIn(0f, maxR.coerceAtLeast(0f))
    val geom = G2FieldCache.corner(r, width, height)
    val cap = G2FieldCache.capsule(width, height)
    val ext = geom.extentUniform
    val bezA = geom.bezierAUniform
    val bezB = geom.bezierBUniform
    val ends = geom.endsUniform
    val arc = geom.arcUniform
    val capA = cap.arcStartUniform
    val capBez = cap.bezierUniform
    val out = FloatArray(28)
    out[0] = ext[0]; out[1] = ext[1]; out[2] = bezA[0]; out[3] = bezA[1]
    out[4] = bezA[2]; out[5] = bezA[3]; out[6] = bezB[0]; out[7] = bezB[1]
    out[8] = bezB[2]; out[9] = bezB[3]; out[10] = ends[0]; out[11] = ends[1]
    out[12] = ends[2]; out[13] = ends[3]; out[14] = arc[0]; out[15] = arc[1]
    out[16] = arc[2]; out[17] = arc[3]
    out[18] = if (isCapsule(r, width, height)) 1f else 0f
    out[19] = cap.edgeUniform
    out[20] = cap.radiusUniform
    out[21] = cap.axisUniform
    out[22] = capA[0]; out[23] = capA[1]
    out[24] = capBez[0]; out[25] = capBez[1]; out[26] = capBez[2]; out[27] = capBez[3]
    return out
}

/** 节点令牌：融球节点各自一份 shader 实例（uniform 互不覆盖），由全局自增数生成。 */
private var meltTokenSeq = 0L

internal fun nextGlassMeltToken(): Long = ++meltTokenSeq

/**
 * 形状的圆角半径（px）：shader 里邻居是圆角矩形场，需要这个半径。
 *
 * 库自己的 G2 形状直接取角值；其余 Shape 退到 Outline.Rounded，再不行按直角处理。
 */
internal fun Shape.meltCornerRadiusPx(size: Size, density: Density): Float {
    if (!(size.width > 1f) || !(size.height > 1f)) return 0f
    val maxR = min(size.width, size.height) * 0.5f
    if (this is ContinuousRoundedRectangle) {
        return try {
            topStart.toPx(size, density).coerceIn(0f, maxR)
        } catch (_: Exception) {
            0f
        }
    }
    return when (val outline = try {
        createOutline(size, LayoutDirection.Ltr, density)
    } catch (_: Exception) {
        null
    }) {
        is Outline.Rounded -> outline.roundRect.topLeftCornerRadius.x.coerceIn(0f, maxR)
        is Outline.Rectangle -> 0f
        else -> 0f
    }
}