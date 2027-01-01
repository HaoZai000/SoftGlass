package com.haooz.softglass.melt

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.Stable
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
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
 * 默认 8dp。间隙越小桥越粗，小于等于 0.9×reach 时软度拉满。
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
 * 融球由组件显式开启（`drawBackdrop(melt = true)` / `softGlass(meltEnabled = true)`），
 * 实色控件用 [solidMeltSurface] 加入，和玻璃分开配对。未放入 [GlassMeltGroup] 时使用共享注册表，
 * 用 `GlassMeltGroup(config = GlassMeltConfig(enabled = false)) { ... }` 关闭子树的融合。
 * 同组内的部分重叠仍会融合，嵌套或交叠超过较小布局面积 85% 时跳过。
 * 叠放的页面或弹窗应各用一个 [GlassMeltGroup]，以免上下层仍挂载的控件相互配对。
 * 孤立的玻璃没有邻居时使用原来的着色器和边距。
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

private val noShaderGeometry = FloatArray(0)

/** 邻居给 shader 的参数（本节点面板中心为原点，px）。 */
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
    /** 构造时传入的公共高光快照；内部活跃邻居会在读取时取实时快照。 */
    pressLight: GlassPressLightSnapshot? = null,
) {
    // 0..1 的连接进度用于外观和光斑。即使颜色权重带有最小宽度，接近阈值也能归零。
    internal var engagement = 1f
    internal var solidColor = Color.Unspecified
    internal var pressLightState: GlassPressLightState? = null
    private val initialPressLight = pressLight
    val pressLight: GlassPressLightSnapshot? get() = pressLightState?.snapshot() ?: initialPressLight
}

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
 * 和 `graphicsLayer(block)` 一样，但每次图层变换更新都会通知融球几何重算。
 *
 * 按压缩放 / 拖拽拉伸的玻璃控件请用它代替 `Modifier.graphicsLayer`，否则融球仍按旧位置计算。
 * 单纯缩放且没有活动邻居时不广播整组。
 */
fun Modifier.glassTransform(block: GraphicsLayerScope.() -> Unit): Modifier = composed {
    val registry = LocalGlassMeltRegistry.current ?: GlassMeltRegistry.shared
    val tracker = remember { GlassTransformTracker() }
    graphicsLayer {
        block()
        if (tracker.update(this)) registry.bumpGeometry(tracker.positionChanged)
    }
}

/** 带明确句柄的形变：位移通知本组，孤立缩放只更新本节点的缓存。 */
fun Modifier.glassTransform(
    binding: GlassMeltBinding?,
    block: GraphicsLayerScope.() -> Unit,
): Modifier = composed {
    if (binding == null) {
        graphicsLayer(block)
    } else {
        val tracker = remember { GlassTransformTracker() }
        graphicsLayer {
            block()
            if (tracker.update(this)) binding.notifyGeometryChanged(tracker.positionChanged)
        }
    }
}

/**
 * 记录图层上一次真正生效的几何变换，只有缩放 / 位移 / 旋转 / 原点变了才通知融球。
 */
internal class GlassTransformTracker {
    private var sx = Float.NaN
    private var sy = Float.NaN
    private var tx = Float.NaN
    private var ty = Float.NaN
    private var rot = Float.NaN
    private var ox = Float.NaN
    private var oy = Float.NaN
    /** 位移 / 旋转 / 原点变化会改变控件的布局映射；纯缩放不改变融球判定。 */
    var positionChanged = false
        private set
    fun update(scope: GraphicsLayerScope): Boolean {
        positionChanged = scope.translationX != tx || scope.translationY != ty ||
            scope.rotationZ != rot ||
            scope.transformOrigin.pivotFractionX != ox || scope.transformOrigin.pivotFractionY != oy
        val changed = scope.scaleX != sx || scope.scaleY != sy || positionChanged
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

/** 静态玻璃与实色共用定位节点。显式 binding 可能比控件活得久，移除修饰符时也要注销位置。 */
internal fun Modifier.glassMeltGeometry(
    binding: GlassMeltBinding,
    color: Color = Color.Unspecified,
    shape: Shape? = null,
): Modifier = this then GlassMeltGeometryElement(binding, color, shape)

private data class GlassMeltGeometryElement(
    val binding: GlassMeltBinding,
    val color: Color,
    val shape: Shape?,
) : ModifierNodeElement<GlassMeltGeometryNode>() {
    override fun create() = GlassMeltGeometryNode(this)
    override fun update(node: GlassMeltGeometryNode) = node.update(this)
    override fun InspectorInfo.inspectableProperties() {
        name = "glassMeltGeometry"
    }
}

private class GlassMeltGeometryNode(
    private var element: GlassMeltGeometryElement,
) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    private val listener: () -> Unit = { invalidateDraw() }
    private var coordinates: LayoutCoordinates? = null

    override fun onAttach() = attachBinding()

    private fun attachBinding() {
        val binding = element.binding
        binding.entry.updateSolidColor(element.color)
        // 实色表面自己观察邻居，位移不需要整组重录绘制层。
        if (element.color == Color.Unspecified && binding.registry.meltActive) {
            binding.registry.addGeometryListener(listener)
        }
    }

    private fun releaseBinding() {
        val binding = element.binding
        binding.registry.removeGeometryListener(listener)
        binding.entry.clearPosition(coordinates)
    }

    override fun onDetach() {
        releaseBinding()
        coordinates = null
    }

    fun update(value: GlassMeltGeometryElement) {
        val changed = value.binding !== element.binding ||
            (value.color == Color.Unspecified) != (element.color == Color.Unspecified)
        if (changed && isAttached) releaseBinding()
        element = value
        if (!isAttached) return
        if (changed) attachBinding() else value.binding.entry.updateSolidColor(value.color)
        coordinates?.let { onGloballyPositioned(it) }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!isAttached || !coordinates.isAttached) return
        this.coordinates = coordinates
        val entry = element.binding.entry
        element.shape?.let { shape ->
            val size = Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())
            entry.updateRadius(shape.meltCornerRadiusPx(size, requireDensity()))
        }
        entry.onPositioned(coordinates)
    }

    override fun ContentDrawScope.draw() = drawContent()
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

    /** 本组图层变换时钟；不跨 [GlassMeltGroup] 传播，避免一个页面按压拖动让其它页面重算。 */
    internal var geometryEpoch by mutableIntStateOf(0)
        private set
    private val geometryListeners = ArrayList<() -> Unit>()
    private var geometryListenerSnapshot: Array<() -> Unit> = emptyArray()
    private var activeNeighborBindings = 0

    internal val meltActive: Boolean
        get() = config.enabled && config.reach.value > 0f && config.maxNeighbors > 0
    internal val hasActiveNeighborBindings: Boolean
        get() = activeNeighborBindings > 0

    internal fun addGeometryListener(listener: () -> Unit) {
        if (geometryListeners.none { it === listener }) {
            geometryListeners.add(listener)
            geometryListenerSnapshot = geometryListeners.toTypedArray()
        }
    }

    internal fun removeGeometryListener(listener: () -> Unit) {
        if (geometryListeners.remove(listener)) geometryListenerSnapshot = geometryListeners.toTypedArray()
    }

    internal fun updateNeighborActivity(active: Boolean) {
        activeNeighborBindings = if (active) {
            activeNeighborBindings + 1
        } else {
            (activeNeighborBindings - 1).coerceAtLeast(0)
        }
    }

    /** 图层块在绘制期执行，那里写 snapshot state 不会自动通知观察者，所以显式失效本组节点。 */
    internal fun bumpGeometry(positionChanged: Boolean = false) {
        if (!meltActive || (geometryListeners.isEmpty() && entries.isEmpty())) return
        if (!positionChanged && activeNeighborBindings == 0) return
        Snapshot.withoutReadObservation { geometryEpoch++ }
        val snapshot = geometryListenerSnapshot
        for (i in snapshot.indices) snapshot[i]()
    }
    private var nextId = 1L
    private var nextOrder = 1L
    internal fun newEntry(): GlassMeltEntry = GlassMeltEntry(this, nextId++, nextOrder++)
    internal fun attach(entry: GlassMeltEntry) {
        if (entry !in entries) {
            entries.add(entry)
            bump()
        }
    }
    internal fun detach(entry: GlassMeltEntry) {
        if (entries.remove(entry)) bump()
    }
    internal fun bump() {
        Snapshot.withoutReadObservation { version++ }
    }
}

internal class GlassMeltEntry(
    val registry: GlassMeltRegistry,
    val id: Long,
    val order: Long,
) {
    internal var binding: GlassMeltBinding? = null
    var coordinates: LayoutCoordinates? = null
    var radius = 0f
        private set

    // 实色和玻璃共用位置、分组和筛选规则，但互不作为邻居。
    var solidColor = Color.Unspecified
        private set

    fun updateSolidColor(value: Color) {
        if (solidColor == value) return
        solidColor = value
        registry.bump()
    }

    fun clearPosition(coords: LayoutCoordinates?) {
        if (coordinates !== coords || coords == null) return
        coordinates = null
        pendingMove = false
        binding?.clearNeighbors()
        solidColor = Color.Unspecified
        appearance = null
        pressLight = null
        positionedParent = null
        chainCoordsRef = null
        chain.clear()
        mappedCoordsRef = null
        mappedCommon.fill(null)
        rectCoordsRef = null
        rectCacheValid = false
        registry.bump()
    }

    /** 本节点当前材质外观快照，由 applySoftGlass 上报；邻居融球着色按它混合。 */
    var appearance: GlassMeltAppearance? = null

    /** 本节点按压高光状态：owner 与融球邻居的 shader 都会读取。 */
    var pressLight: GlassPressLightState? = null
    fun updateAppearance(value: GlassMeltAppearance?) {
        if (appearance == value) return
        appearance = value
        // 没有已成立的融球对时，邻居 shader 不存在；值先缓存，成桥后再读取。
        if (registry.hasActiveNeighborBindings) registry.bump()
    }
    fun updatePressLight(value: GlassPressLightState?) {
        if (pressLight === value) return
        pressLight = value
        if (registry.hasActiveNeighborBindings) registry.bump()
    }

    /** onGloballyPositioned 上报：布局位置 / 尺寸变了就 bump，让邻居重算。 */
    fun onPositioned(coords: LayoutCoordinates) {
        if (!coords.isAttached) return
        val rootPosition = rootAnchor(coords)
        val unchanged = coordinates === coords && rootPosition != null &&
            positionedRootX == rootPosition.x && positionedRootY == rootPosition.y &&
            positionedWidth == coords.size.width && positionedHeight == coords.size.height &&
            positionedParent === coords.parentLayoutCoordinates
        coordinates = coords
        if (unchanged) return
        if (rootPosition != null) {
            positionedRootX = rootPosition.x
            positionedRootY = rootPosition.y
            positionedWidth = coords.size.width
            positionedHeight = coords.size.height
            positionedParent = coords.parentLayoutCoordinates
        } else {
            positionedRootX = Float.NaN
            positionedRootY = Float.NaN
            positionedWidth = -1
            positionedHeight = -1
            positionedParent = null
        }
        registry.bump()
    }
    private fun rootAnchor(coords: LayoutCoordinates): Offset? = try {
        coords.positionInRoot()
    } catch (_: Exception) {
        null
    }

    private var pendingMove = false
    fun markLayerMove() {
        pendingMove = solidColor != Color.Unspecified
    }

    private var positionedRootX = Float.NaN
    private var positionedRootY = Float.NaN
    private var positionedWidth = -1
    private var positionedHeight = -1
    private var positionedParent: LayoutCoordinates? = null

    /** shader 实际使用的圆角（G2 场半径）；自己在算自己时用的就是这个值，邻居必须一致。 */
    fun updateRadius(cornerRadius: Float) {
        if (!cornerRadius.isFinite() || cornerRadius < 0f) return
        if (cornerRadius == radius) return
        radius = cornerRadius
        if (registry.hasActiveNeighborBindings) registry.bump()
    }
    private var packedRadius = Float.NaN
    private var packedWidth = Float.NaN
    private var packedHeight = Float.NaN
    private var packedGeometryCache: FloatArray? = null

    /**
     * 邻居 G2 几何（28 个 float）按尺寸 / 圆角记忆化。
     * 面板动画期间尺寸圆角逐帧不变，邻居每帧重打包纯属重复分配与拷贝；
     * 返回的数组只读共享，调用方不得修改。
     */
    fun packedGeometry(radiusPx: Float, width: Float, height: Float): FloatArray {
        val cached = packedGeometryCache
        if (cached != null &&
            packedRadius == radiusPx && packedWidth == width && packedHeight == height
        ) {
            return cached
        }
        val geometry = packNeighborGeometry(radiusPx, width, height)
        packedRadius = radiusPx
        packedWidth = width
        packedHeight = height
        packedGeometryCache = geometry
        return geometry
    }

    // ---- 每状态几何缓存：同一 (registry.version, geometryEpoch) 下所有邻居扫描共享 ----

    private var chainVersion = Int.MIN_VALUE
    private var chainCoordsRef: LayoutCoordinates? = null
    private val chain = ArrayList<LayoutCoordinates>(12)

    /**
     * 自身到根的祖先链（index 0 是自身，末尾是根）。
     *
     * 树结构 / 挂载变化必然伴随 onPositioned → registry.version 递增，因此按
     * (version, coordinates) 记忆化；同状态下各节点各次邻居扫描共用一份，与逐对走
     * parentLayoutCoordinates 求最近公共祖先的结果逐项一致。
     */
    fun ancestorChain(version: Int): List<LayoutCoordinates>? {
        val coords = coordinates ?: return null
        if (!coords.isAttached) return null
        if (chainVersion == version && chainCoordsRef === coords) return chain
        chain.clear()
        var node: LayoutCoordinates? = coords
        while (node != null) {
            chain.add(node)
            node = node.parentLayoutCoordinates
        }
        chainVersion = version
        chainCoordsRef = coords
        return chain
    }
    private var mappedVersion = Int.MIN_VALUE
    private var mappedEpoch = Long.MIN_VALUE
    private var mappedCoordsRef: LayoutCoordinates? = null
    private val mappedCommon = arrayOfNulls<LayoutCoordinates>(2)
    private val mappedHx = FloatArray(2)
    private val mappedHy = FloatArray(2)
    private val mappedCx = FloatArray(2)
    private val mappedCy = FloatArray(2)
    private val mappedValid = BooleanArray(2)
    private var mappedCursor = 0

    /** [mappedCenterIn] 最近一次成功换算的结果；调用方在返回 true 后立即读取。 */
    var mappedCenterX = 0f
        private set
    var mappedCenterY = 0f
        private set

    /**
     * 本节点在 [common] 局部系里的布局中心（相对自身左上角偏移 [hx] / [hy]）。
     *
     * 只由 (version, epoch, 节点坐标对象, 公共祖先, 偏移) 决定：同一状态下不同邻居的
     * 扫描会反复问同一对 (节点, 公共祖先)，这里最多记两个公共祖先，结果与逐次现算
     * `common.localPositionOf(...)` 完全一致；换算抛异常时返回 false，调用方按原逻辑回退。
     */
    fun mappedCenterIn(
        common: LayoutCoordinates,
        hx: Float,
        hy: Float,
        version: Int,
        epoch: Long,
    ): Boolean {
        val coords = coordinates ?: return false
        if (!coords.isAttached) return false
        if (mappedVersion != version || mappedEpoch != epoch || mappedCoordsRef !== coords) {
            mappedVersion = version
            mappedEpoch = epoch
            mappedCoordsRef = coords
            mappedValid[0] = false
            mappedValid[1] = false
        }
        if (mappedValid[0] && mappedCommon[0] === common && mappedHx[0] == hx && mappedHy[0] == hy) {
            mappedCenterX = mappedCx[0]
            mappedCenterY = mappedCy[0]
            return true
        }
        if (mappedValid[1] && mappedCommon[1] === common && mappedHx[1] == hx && mappedHy[1] == hy) {
            mappedCenterX = mappedCx[1]
            mappedCenterY = mappedCy[1]
            return true
        }
        val center = try {
            common.localPositionOf(coords, Offset(hx, hy))
        } catch (_: Exception) {
            return false
        }
        if (!center.x.isFinite() || !center.y.isFinite()) return false
        val slot = when {
            !mappedValid[0] -> 0
            !mappedValid[1] -> 1
            else -> (mappedCursor++).and(1)
        }
        mappedValid[slot] = true
        mappedCommon[slot] = common
        mappedHx[slot] = hx
        mappedHy[slot] = hy
        mappedCx[slot] = center.x
        mappedCy[slot] = center.y
        mappedCenterX = center.x
        mappedCenterY = center.y
        return true
    }
    private var rectVersion = Int.MIN_VALUE
    private var rectEpoch = Long.MIN_VALUE
    private var rectCoordsRef: LayoutCoordinates? = null
    private var rectRadiusCache = Float.NaN
    private var rectWidthCache = -1
    private var rectHeightCache = -1
    private var rectCache: MeltRect? = null
    private var rectCacheValid = false
    internal var transformEpoch by mutableIntStateOf(0)
        private set

    /** 节点自己的图层变换时钟；用于只失效本节点而不广播整组。 */
    fun invalidateTransform() {
        Snapshot.withoutReadObservation { transformEpoch++ }
    }

    /** 全局 fallback 时钟和本节点定向时钟合并成一个无碰撞缓存键。 */
    internal fun geometryCacheKey(): Long {
        val registryEpoch = registry.geometryEpoch
        return (registryEpoch.toLong() shl 32) xor
            (transformEpoch.toLong() and 0xFFFF_FFFFL)
    }

    /**
     * 实时视觉 rect：包含图层位移 / 缩放，排除祖先的裁剪。
     * 融球判定用的布局中心由 `neighbors` 按双方公共祖先坐标逐对换算，避免把自身缩放算进去。
     *
     * 结果只由 (registry.version, geometryEpoch, 坐标对象, 圆角) 决定；绘制层、阴影层、
     * 效果链在同一状态下复用结果，避免反复换算根坐标。
     */
    fun currentRect(): MeltRect? {
        val coords = coordinates ?: return null
        if (!coords.isAttached) return null
        val version = registry.version
        val epoch = geometryCacheKey()
        val lw = coords.size.width.toFloat()
        val lh = coords.size.height.toFloat()
        if (rectCacheValid && rectVersion == version && rectEpoch == epoch &&
            rectCoordsRef === coords && rectRadiusCache == radius &&
            rectWidthCache == coords.size.width && rectHeightCache == coords.size.height
        ) {
            return rectCache
        }
        if (lw <= 1f || lh <= 1f) {
            rectCacheValid = false
            return null
        }
        val b = try {
            // 滚到屏幕边缘后可见面积缩小，几何中心和实际缩放不应跟着改变。
            coords.findRootCoordinates().localBoundingBoxOf(coords, clipBounds = false)
        } catch (_: Exception) {
            rectCacheValid = false
            return null
        }
        if (!b.isFinite || b.width <= 1f || b.height <= 1f) {
            rectCacheValid = false
            return null
        }
        if (pendingMove) {
            pendingMove = false
            // 图层位移可能先于 onGloballyPositioned 生效。只认实际读到的锚点，
            // 若布局回调给出不同位置，仍按正常路径通知，避免漏掉同帧的重新布局。
            rootAnchor(coords)?.let {
                positionedRootX = it.x
                positionedRootY = it.y
            }
        }
        val sx = (b.width / lw).coerceAtLeast(0.01f)
        val sy = (b.height / lh).coerceAtLeast(0.01f)
        val rect = MeltRect(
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
        rectVersion = version
        rectEpoch = epoch
        rectCoordsRef = coords
        rectRadiusCache = radius
        rectWidthCache = coords.size.width
        rectHeightCache = coords.size.height
        rectCache = rect
        rectCacheValid = true
        return rect
    }
}

/** 两条祖先链（0 是自身，末尾是根）从根往下对齐后取最深的公共节点，与逐对走链一致。 */
private fun commonAncestorFromChains(
    a: List<LayoutCoordinates>,
    b: List<LayoutCoordinates>,
): LayoutCoordinates? {
    var i = a.size - 1
    var j = b.size - 1
    var common: LayoutCoordinates? = null
    while (i >= 0 && j >= 0 && a[i] === b[j]) {
        common = a[i]
        i--
        j--
    }
    return common
}

/**
 * 融球节点与 [GlassMeltGroup] 之间的句柄：注册表归属、当前几何、邻居计算都在这里。
 *
 * 由 `drawBackdrop` / `softGlass` 按节点创建一次（`remember`），节点 attach / detach 时挂上 / 摘掉。
 */
@Stable
class GlassMeltBinding internal constructor(internal val entry: GlassMeltEntry) {

    init {
        entry.binding = this
    }

    internal val registry: GlassMeltRegistry get() = entry.registry
    internal val order: Long get() = entry.order
    internal val id: Long get() = entry.id
    internal fun attach() {
        entry.binding = this
        registry.attach(entry)
    }
    internal fun notifyGeometryChanged(positionChanged: Boolean) {
        val current = registry
        if (!current.meltActive) return
        // 位移可能随时建立或解除连接，须在两边绘制之前一起失效。
        // 只有缩放且当前没有邻居时，更新自己的缓存即可。
        if (positionChanged || current.hasActiveNeighborBindings) {
            if (positionChanged) entry.markLayerMove()
            current.bumpGeometry(positionChanged)
        } else {
            entry.invalidateTransform()
        }
    }
    internal fun detach() {
        clearNeighbors()
        if (entry.binding === this) entry.binding = null
        registry.detach(entry)
    }
    internal fun clearNeighbors() {
        updateNeighborActivity(false)
        cachedNeighborsVersion = Int.MIN_VALUE
        cachedNeighborsEpoch = Long.MIN_VALUE
        cachedNeighbors = emptyList()
    }
    private var hasActiveNeighbors = false

    private fun updateNeighborActivity(active: Boolean) {
        if (hasActiveNeighbors == active) return
        hasActiveNeighbors = active
        registry.updateNeighborActivity(active)
    }

    /**
     * 当前帧的邻居列表（最近的最多 4 个）。
     *
     * 会读 `registry.version`：调用方在 observeReads / draw 里读它，邻居一动就自动重算重绘。
     */
    internal fun neighbors(selfRect: MeltRect, density: Float): List<GlassMeltNeighbor> {
        val config = registry.config
        if (!config.enabled) return emptyList()
        val reach = config.reach.value * density
        if (reach <= 0f) return emptyList()
        val maxNeighbors = config.maxNeighbors.coerceIn(0, 4)
        if (maxNeighbors == 0) return emptyList()
        val version = registry.version // 订阅：任何节点移动 / 加入 / 离开都要重算
        val epoch = entry.geometryCacheKey()

        // 同一状态下绘制层 / 阴影层 / 效果链会各调一次：按状态与自身几何缓存一份结果，
        // 命中时直接返回上一次的只读列表（调用方不得修改）。
        if (cachedNeighborsVersion == version && cachedNeighborsEpoch == epoch &&
            cachedNeighborsDensity == density &&
            cachedSelfCx == selfRect.cx && cachedSelfCy == selfRect.cy &&
            cachedSelfHx == selfRect.hx && cachedSelfHy == selfRect.hy &&
            cachedSelfRadius == selfRect.radius && cachedSelfOrder == selfRect.order &&
            cachedSelfSx == selfRect.sx && cachedSelfSy == selfRect.sy &&
            cachedSelfLocalHx == selfRect.localHx && cachedSelfLocalHy == selfRect.localHy
        ) {
            return cachedNeighbors
        }

        // 只维护有序的最近 maxNeighbors 个候选：按 gap 升序、相等时保持注册表遍历顺序
        // （与原先 found.sortBy 的稳定排序结果一致），不再分配候选对象 / ArrayList / 排序闭包。
        var foundCount = 0
        val entries = registry.entries
        val selfCoords = entry.coordinates
        val selfChain = if (selfCoords != null && selfCoords.isAttached) {
            entry.ancestorChain(version)
        } else null
        var entryIndex = 0
        while (entryIndex < entries.size) {
            val other = entries[entryIndex++]
            if (other === entry || other.registry !== registry) continue
            if ((other.solidColor == Color.Unspecified) != (entry.solidColor == Color.Unspecified)) continue

            // 先用布局中心筛掉远处节点，避免为它们逐个计算根坐标下的视觉边界。
            var rect: MeltRect? = null
            var gap = Float.NaN
            var layoutMapped = false
            val otherCoords = other.coordinates
            if (selfChain != null && otherCoords != null && otherCoords.isAttached) {
                val lw = otherCoords.size.width.toFloat()
                val lh = otherCoords.size.height.toFloat()
                if (lw <= 1f || lh <= 1f) continue
                val otherChain = other.ancestorChain(version)
                val common = if (otherChain != null) {
                    commonAncestorFromChains(selfChain, otherChain)
                } else null
                if (common != null) {
                    // 布局中心换算按 (状态, 节点, 公共祖先) 记忆化：同状态下所有邻居扫描共用，
                    // 不再每对都走一次 localPositionOf。
                    if (entry.mappedCenterIn(common, selfRect.localHx, selfRect.localHy, version, epoch)) {
                        val selfCx = entry.mappedCenterX
                        val selfCy = entry.mappedCenterY
                        if (other.mappedCenterIn(common, lw * 0.5f, lh * 0.5f, version, other.geometryCacheKey())) {
                            val otherCx = other.mappedCenterX
                            val otherCy = other.mappedCenterY
                            val selfHx = selfRect.localHx
                            val selfHy = selfRect.localHy
                            val otherHx = lw * 0.5f
                            val otherHy = lh * 0.5f
                            gap = max(
                                abs(otherCx - selfCx) - selfHx - otherHx,
                                abs(otherCy - selfCy) - selfHy - otherHy,
                            )
                            if (gap < 0f && (
                                    isNestedValues(
                                        selfCx, selfCy, selfHx, selfHy,
                                        otherCx, otherCy, otherHx, otherHy,
                                    ) ||
                                        isNestedValues(
                                            otherCx, otherCy, otherHx, otherHy,
                                            selfCx, selfCy, selfHx, selfHy,
                                        ) ||
                                        containmentRatioValues(
                                            selfCx, selfCy, selfHx, selfHy,
                                            otherCx, otherCy, otherHx, otherHy,
                                        ) > 0.85f
                                    )
                            ) continue
                            layoutMapped = true
                        }
                    }
                } else {
                    // 两个独立的 Compose 根或窗口没有共同坐标系。
                    continue
                }
            }
            if (!layoutMapped) {
                rect = other.currentRect() ?: continue
                val otherLayout = rect
                gap = GlassMeltMath.gap(selfRect, otherLayout)
                if (gap < 0f && (isNested(selfRect, otherLayout) || isNested(otherLayout, selfRect) ||
                        containmentRatio(selfRect, otherLayout) > 0.85f)
                ) continue
            }
            val soft = GlassMeltMath.softness(gap, reach)
            if (soft > 0.05f) {
                val candidateRect = rect ?: (other.currentRect() ?: continue)
                // 缩小的实色控件可能仍完全包在底面内。此时连投影都不能按未缩放尺寸提前擦除。
                if (entry.solidColor != Color.Unspecified && gap < 0f) {
                    val x = abs(selfRect.cx - candidateRect.cx)
                    val y = abs(selfRect.cy - candidateRect.cy)
                    val w = selfRect.hx - candidateRect.hx
                    val h = selfRect.hy - candidateRect.hy
                    if ((x <= w && y <= h) || (x <= -w && y <= -h)) continue
                }
                var pos = 0
                while (pos < foundCount && candGaps[pos].compareTo(gap) <= 0) pos++
                if (pos < maxNeighbors) {
                    val newCount = if (foundCount < maxNeighbors) foundCount + 1 else foundCount
                    var j = newCount - 1
                    while (j > pos) {
                        candEntries[j] = candEntries[j - 1]
                        candRects[j] = candRects[j - 1]
                        candGaps[j] = candGaps[j - 1]
                        candSofts[j] = candSofts[j - 1]
                        j--
                    }
                    candEntries[pos] = other
                    candRects[pos] = candidateRect
                    candGaps[pos] = gap
                    candSofts[pos] = soft
                    foundCount = newCount
                }
            }
        }
        if (foundCount == 0) {
            cachedNeighbors = emptyList()
        } else {
            // 距离只用于选取最近的几块。平滑并集与运算顺序有关，距离交叉时仍按绘制顺序合并。
            for (i in 1 until foundCount) {
                val candidate = candEntries[i]!!
                val rect = candRects[i]
                val softness = candSofts[i]
                var j = i
                while (j > 0 && candEntries[j - 1]!!.order > candidate.order) {
                    candEntries[j] = candEntries[j - 1]
                    candRects[j] = candRects[j - 1]
                    candSofts[j] = candSofts[j - 1]
                    j--
                }
                candEntries[j] = candidate
                candRects[j] = rect
                candSofts[j] = softness
            }
            // 组内远处节点移动也会改变版本。实际输入未变时保留列表身份，绘制节点可复用效果链。
            var changes = if (cachedNeighbors.size == foundCount) null else ArrayList<GlassMeltNeighbor>(foundCount)
            val selfDistScale = 0.5f * (selfRect.sx + selfRect.sy)
            for (i in 0 until foundCount) {
                val cEntry = candEntries[i]!!
                val cRect = candRects[i]!!
                candEntries[i] = null
                candRects[i] = null
                // 软度在布局系按 reach 算，shader 的并集场在 root 视觉系里跑：乘两节点共用的视觉缩放
                // （取双方均值保证两块玻璃算出同一个并集场，桥面分界不露缝）。
                val pairScale = 0.5f * (selfDistScale + 0.5f * (cRect.sx + cRect.sy))
                val dx = cRect.cx - selfRect.cx
                val dy = cRect.cy - selfRect.cy
                // 一侧淡入时，先让连接随较透明的一侧长出来。两侧同透明度时保留完整的连接，
                // 投影擦除也使用这份软度，避免第一帧在不透明表面上挖出整条颈部。
                val visibility = if (entry.solidColor == Color.Unspecified) 1f else {
                    val a = entry.solidColor.alpha
                    val b = cEntry.solidColor.alpha
                    if (a == b) 1f else min(a, b) / max(a, b)
                }
                val softness = candSofts[i] * pairScale * visibility
                val engagement = (candSofts[i] / (2f * reach)).coerceIn(0f, 1f)
                val above = cRect.order > selfRect.order
                val old = cachedNeighbors.getOrNull(i)
                if (old != null && old.centerX == dx && old.centerY == dy &&
                    old.halfWidth == cRect.localHx && old.halfHeight == cRect.localHy &&
                    old.cornerRadius == cRect.radius && old.scaleX == cRect.sx && old.scaleY == cRect.sy &&
                    old.softness == softness && old.engagement == engagement && old.above == above &&
                    old.solidColor == cEntry.solidColor && old.appearance === cEntry.appearance &&
                    old.pressLightState === cEntry.pressLight
                ) {
                    changes?.add(old)
                    continue
                }
                if (changes == null) {
                    changes = ArrayList(foundCount)
                    for (j in 0 until i) changes.add(cachedNeighbors[j])
                }
                changes.add(
                    GlassMeltNeighbor(
                        // 中心偏移是 root px，shader 里先乘自身缩放换算到自身局部系再参与并集
                        centerX = dx,
                        centerY = dy,
                        // 局部布局半宽高：G2 场在邻居自己的未缩放局部系里求值，再按缩放映射
                        halfWidth = cRect.localHx,
                        halfHeight = cRect.localHy,
                        cornerRadius = cRect.radius,
                        softness = softness,
                        above = above,
                        scaleX = cRect.sx,
                        scaleY = cRect.sy,
                        distScale = 0.5f * (cRect.sx + cRect.sy),
                        geometry = if (cEntry.solidColor != Color.Unspecified) noShaderGeometry
                        else cEntry.packedGeometry(cRect.radius, cRect.localHx * 2f, cRect.localHy * 2f),
                        appearance = cEntry.appearance,
                    ).also {
                        it.engagement = engagement
                        it.solidColor = cEntry.solidColor
                        it.pressLightState = cEntry.pressLight
                    },
                )
            }
            if (changes != null) cachedNeighbors = changes
        }
        updateNeighborActivity(foundCount > 0)
        cachedNeighborsVersion = registry.version
        cachedNeighborsEpoch = entry.geometryCacheKey()
        cachedNeighborsDensity = density
        cachedSelfCx = selfRect.cx
        cachedSelfCy = selfRect.cy
        cachedSelfHx = selfRect.hx
        cachedSelfHy = selfRect.hy
        cachedSelfRadius = selfRect.radius
        cachedSelfOrder = selfRect.order
        cachedSelfSx = selfRect.sx
        cachedSelfSy = selfRect.sy
        cachedSelfLocalHx = selfRect.localHx
        cachedSelfLocalHy = selfRect.localHy
        return cachedNeighbors
    }

    private val candEntries = arrayOfNulls<GlassMeltEntry>(4)
    private val candRects = arrayOfNulls<MeltRect>(4)
    private val candGaps = FloatArray(4)
    private val candSofts = FloatArray(4)

    // neighbors() 结果缓存键：状态（version / epoch）+ 自身几何 + density
    private var cachedNeighborsVersion = Int.MIN_VALUE
    private var cachedNeighborsEpoch = Long.MIN_VALUE
    private var cachedNeighborsDensity = Float.NaN
    private var cachedSelfCx = Float.NaN
    private var cachedSelfCy = Float.NaN
    private var cachedSelfHx = Float.NaN
    private var cachedSelfHy = Float.NaN
    private var cachedSelfRadius = Float.NaN
    private var cachedSelfOrder = Long.MIN_VALUE
    private var cachedSelfSx = Float.NaN
    private var cachedSelfSy = Float.NaN
    private var cachedSelfLocalHx = Float.NaN
    private var cachedSelfLocalHy = Float.NaN
    private var cachedNeighbors: List<GlassMeltNeighbor> = emptyList()

    /** 阴影用：邻居在节点本地坐标（左上角为原点，未缩放布局 px）里的圆角矩形。 */
    internal fun neighborBoxesLocal(width: Float, height: Float, density: Float): List<NeighborBox> {
        val rect = entry.currentRect() ?: return emptyList()
        val list = neighbors(rect, density)
        if (list.isEmpty()) return emptyList()
        // root 偏移 / 自身缩放 → 节点本地 px；邻居自己的缩放也要乘回它的视觉尺寸
        val invSx = 1f / rect.sx
        val invSy = 1f / rect.sy
        val boxes = ArrayList<NeighborBox>(list.size)
        for (i in list.indices) {
            val n = list[i]
            val cx = width * 0.5f + n.centerX * invSx
            val cy = height * 0.5f + n.centerY * invSy
            val hx = n.halfWidth * n.scaleX * invSx
            val hy = n.halfHeight * n.scaleY * invSy
            boxes.add(
                NeighborBox(
                    left = cx - hx,
                    top = cy - hy,
                    right = cx + hx,
                    bottom = cy + hy,
                    radius = n.cornerRadius * ((n.scaleX * invSx + n.scaleY * invSy) * 0.5f),
                ),
            )
        }
        return boxes
    }

}

/** [inner] 是否完全落在 [outer] 里（留 1px 容差）：嵌套的玻璃层不是相邻控件，不参与融球。 */
private fun isNested(inner: MeltRect, outer: MeltRect): Boolean = isNestedValues(
    inner.layoutCx, inner.layoutCy, inner.localHx, inner.localHy,
    outer.layoutCx, outer.layoutCy, outer.localHx, outer.localHy,
)

private fun isNestedValues(
    innerCx: Float,
    innerCy: Float,
    innerHx: Float,
    innerHy: Float,
    outerCx: Float,
    outerCy: Float,
    outerHx: Float,
    outerHy: Float,
): Boolean =
    innerCx - innerHx >= outerCx - outerHx - 1f &&
        innerCx + innerHx <= outerCx + outerHx + 1f &&
        innerCy - innerHy >= outerCy - outerHy - 1f &&
        innerCy + innerHy <= outerCy + outerHy + 1f

/** 交集面积 / 较小矩形面积：接近 1 表示一个几乎完全叠在另一个里。 */
private fun containmentRatio(a: MeltRect, b: MeltRect): Float = containmentRatioValues(
    a.layoutCx, a.layoutCy, a.localHx, a.localHy,
    b.layoutCx, b.layoutCy, b.localHx, b.localHy,
)

private fun containmentRatioValues(
    aCx: Float,
    aCy: Float,
    aHx: Float,
    aHy: Float,
    bCx: Float,
    bCy: Float,
    bHx: Float,
    bHy: Float,
): Float {
    val ox = (min(aCx + aHx, bCx + bHx) -
        max(aCx - aHx, bCx - bHx)).coerceAtLeast(0f)
    val oy = (min(aCy + aHy, bCy + bHy) -
        max(aCy - aHy, bCy - bHy)).coerceAtLeast(0f)
    val areaA = 4f * aHx * aHy
    val areaB = 4f * bHx * bHy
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
