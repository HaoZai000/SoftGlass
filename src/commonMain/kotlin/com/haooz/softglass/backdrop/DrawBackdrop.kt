package com.haooz.softglass.backdrop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Offset
import com.haooz.softglass.backdrop.backdrops.LayerBackdrop
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.backdrop.shadow.Shadow
import com.haooz.softglass.backdrop.shadow.ShadowElement
import com.haooz.softglass.glass.GlassMeltAppearance
import com.haooz.softglass.glass.GlassMeltUniforms
import com.haooz.softglass.glass.GlassPressLightState
import com.haooz.softglass.internal.LiveShaderBuildScope
import com.haooz.softglass.internal.ShapeProvider
import com.haooz.softglass.internal.recordLayer
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.GlassTransformTracker
import com.haooz.softglass.melt.GlassMeltRegistry
import com.haooz.softglass.melt.LocalGlassMeltRegistry
import com.haooz.softglass.melt.meltCornerRadiusPx
import com.haooz.softglass.melt.nextGlassMeltToken
import com.haooz.softglass.platform.isRenderEffectSupported
import com.haooz.softglass.platform.isRuntimeShaderEffectSupported
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

private val DefaultShadow = { Shadow.Default }

/** 当前绘制节点应使用的按压光源；由上层按压组件注入，drawBackdrop 自动接入，无需逐处传参。 */
val LocalGlassPressLight = staticCompositionLocalOf<GlassPressLightState?> { null }

/**
 * 采样 + 效果链 + 按形状裁剪的玻璃表面。
 *
 * [shadow] 默认开一盏柔和投影，传 `null` 关掉。
 * @param melt 是否参与融球
 * @param bud 水滴链状态：最多 4 颗圆水滴从面板末端冒出并融进主体（搜索框那种效果）。
 */
@Composable
fun Modifier.drawBackdrop(
    backdrop: GlassBackdrop,
    shape: () -> Shape,
    effects: GlassEffectScope.() -> Unit,
    shadow: (() -> Shadow?)? = DefaultShadow,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onDrawBackdrop: (DrawScope.(DrawScope.() -> Unit) -> Unit)? = null,
    melt: Boolean = false,
    bud: GlassBudState? = null,
    pressLight: GlassPressLightState? = LocalGlassPressLight.current,
    /** 与同一控件的 [glassMeltShadow] 共用；传入后由调用方负责挂载生命周期。 */
    meltBinding: GlassMeltBinding? = null,
): Modifier {
    val registry = if (melt) LocalGlassMeltRegistry.current ?: GlassMeltRegistry.shared else null
    val ownedBinding = if (registry != null) remember(registry) { GlassMeltBinding(registry.newEntry()) } else null
    val binding = if (melt) meltBinding ?: ownedBinding else null
    val ownsBinding = meltBinding == null
    // layerBlock 既是采样层的逆变换来源，也是节点自身的图层变换（按钮随滚动渐显靠 alpha、
    // 按压拉伸靠 scaleX/scaleY）。包一层玻璃几何时钟：图层块每跑一次（拖拽改 scale 时逐帧），
    // 就通知所有融球节点按最新 boundsInRoot 重算邻居。
    val base = if (layerBlock != null) {
        val tracker = remember { GlassTransformTracker() }
        graphicsLayer {
            layerBlock()
            if (binding != null && tracker.update(this)) {
                binding.notifyGeometryChanged(tracker.positionChanged)
            }
        }
    } else this
    // 投影与玻璃共用一份形状，轮廓才能严丝合缝。
    val shapeProvider = ShapeProvider(shape)
    val surface = if (shadow != null) base.then(ShadowElement(shapeProvider, shadow, binding)) else base
    return surface then DrawBackdropElement(
        backdrop = backdrop,
        shapeProvider = shapeProvider,
        effects = effects,
        layerBlock = layerBlock,
        onDrawSurface = onDrawSurface,
        onDrawBackdrop = onDrawBackdrop,
        meltBinding = binding,
        bud = bud,
        pressLight = pressLight,
        ownsBinding = ownsBinding,
    )
}

private class DrawBackdropElement(
    val backdrop: GlassBackdrop,
    val shapeProvider: ShapeProvider,
    val effects: GlassEffectScope.() -> Unit,
    val layerBlock: (GraphicsLayerScope.() -> Unit)?,
    val onDrawSurface: (DrawScope.() -> Unit)?,
    val onDrawBackdrop: (DrawScope.(DrawScope.() -> Unit) -> Unit)?,
    val meltBinding: GlassMeltBinding?,
    val bud: GlassBudState?,
    val pressLight: GlassPressLightState?,
    val ownsBinding: Boolean,
) : ModifierNodeElement<DrawBackdropNode>() {

    override fun create(): DrawBackdropNode = DrawBackdropNode(
        backdrop, shapeProvider, effects, layerBlock, onDrawSurface, onDrawBackdrop, meltBinding, bud, pressLight, ownsBinding,
    )
    override fun update(node: DrawBackdropNode) {
        node.backdrop = backdrop
        node.shapeProvider = shapeProvider
        node.effects = effects
        node.layerBlock = layerBlock
        node.onDrawSurface = onDrawSurface
        node.onDrawBackdrop = onDrawBackdrop
        val bindingChanged = node.meltBinding !== meltBinding
        if (bindingChanged) {
            if (node.ownsBinding) node.meltBinding?.detach()
            node.meltBinding = meltBinding
            node.ownsBinding = ownsBinding
            if (node.linked && node.ownsBinding) meltBinding?.attach()
        }
        node.bud = bud
        if (bindingChanged || node.pressLight !== pressLight) {
            node.pressLight = pressLight
            node.meltBinding?.entry?.updatePressLight(pressLight)
            node.invalidateDraw()
        }
        node.updateGeometryListener()
        node.invalidateDrawCache()
    }
    override fun InspectorInfo.inspectableProperties() {
        name = "drawBackdrop"
        properties["backdrop"] = backdrop
        properties["shapeProvider"] = shapeProvider
        properties["effects"] = effects
        properties["layerBlock"] = layerBlock
        properties["onDrawSurface"] = onDrawSurface
        properties["onDrawBackdrop"] = onDrawBackdrop
        properties["meltBinding"] = meltBinding
        properties["bud"] = bud
        properties["pressLight"] = pressLight
    }
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DrawBackdropElement) return false
        if (backdrop != other.backdrop) return false
        if (shapeProvider.innerShape != other.shapeProvider.innerShape) return false
        if (effects != other.effects) return false
        if (layerBlock != other.layerBlock) return false
        if (onDrawSurface != other.onDrawSurface) return false
        if (onDrawBackdrop != other.onDrawBackdrop) return false
        if (meltBinding !== other.meltBinding) return false
        if (bud !== other.bud) return false
        if (pressLight !== other.pressLight) return false
        return true
    }
    override fun hashCode(): Int {
        var result = backdrop.hashCode()
        result = 31 * result + shapeProvider.innerShape.hashCode()
        result = 31 * result + effects.hashCode()
        result = 31 * result + (layerBlock?.hashCode() ?: 0)
        result = 31 * result + (onDrawSurface?.hashCode() ?: 0)
        result = 31 * result + (onDrawBackdrop?.hashCode() ?: 0)
        result = 31 * result + (meltBinding?.hashCode() ?: 0)
        result = 31 * result + (bud?.hashCode() ?: 0)
        result = 31 * result + (pressLight?.hashCode() ?: 0)
        return result
    }
}

val LocalGlassInTransit = compositionLocalOf { false }

private class DrawBackdropNode(
    var backdrop: GlassBackdrop,
    var shapeProvider: ShapeProvider,
    var effects: GlassEffectScope.() -> Unit,
    var layerBlock: (GraphicsLayerScope.() -> Unit)?,
    var onDrawSurface: (DrawScope.() -> Unit)?,
    var onDrawBackdrop: (DrawScope.(DrawScope.() -> Unit) -> Unit)?,
    var meltBinding: GlassMeltBinding?,
    var bud: GlassBudState?,
    var pressLight: GlassPressLightState?,
    var ownsBinding: Boolean,
) : LayoutModifierNode, DrawModifierNode, GlobalPositionAwareModifierNode,
    ObserverModifierNode, CompositionLocalConsumerModifierNode, Modifier.Node() {
    private val effectScope = object : GlassEffectScopeImpl() {
        override val shape: Shape get() = shapeProvider.innerShape
    }
    private var graphicsLayer: GraphicsLayer? = null
    private var clipPathCache: Path? = null
    private var clipPathRadius = Float.NaN
    private var clipPathW = Float.NaN
    private var clipPathH = Float.NaN
    private var layoutCoordinates: LayoutCoordinates? = null
    private var lastSource: LayoutCoordinates? = null
    private var lastDelta: Offset? = null
    private var lastWindowX = Float.NaN
    private var lastWindowY = Float.NaN
    private var lastSize = IntSize.Zero
    private var padding by mutableFloatStateOf(0f)

    /** 是否挂在树上（Modifier.Node 的生命周期回调配对用）。 */
    var linked: Boolean = false
        private set
    private var geometryBinding: GlassMeltBinding? = null
    private var geometryRegistry: GlassMeltRegistry? = null

    /** 融球节点各自的 shader 实例令牌：同尺寸节点的邻居 / 水滴 uniform 不会互相覆盖。 */
    private val meltToken: Long = nextGlassMeltToken()
    private var lastMeltRadius = 0f
    private val sourceBlock: DrawScope.() -> Unit = {
        with(backdrop) {
            drawBackdrop(density = effectScope, coordinates = layoutCoordinates, layerBlock = layerBlock)
        }
    }
    private val recordBackdropBlock: DrawScope.() -> Unit = {
        val canvas = drawContext.canvas
        val pad = padding.toInt().toFloat()
        if (pad != 0f) canvas.translate(pad, pad)
        val custom = onDrawBackdrop
        if (custom != null) custom(this, sourceBlock) else sourceBlock()
        if (pad != 0f) canvas.translate(-pad, -pad)
    }
    private val drawBackdropLayer: DrawScope.() -> Unit = drawBackdropLayer@{
        val layer = graphicsLayer
        val padding = padding

        // 无效果、无外扩时直接在当前 canvas 采样，不建离屏层。
        if (layer == null || (padding == 0f && layer.renderEffect == null)) {
            val canvas = drawContext.canvas
            canvas.save()
            canvas.clipRect(0f, 0f, size.width, size.height)
            with(backdrop) {
                drawBackdrop(density = effectScope, coordinates = layoutCoordinates, layerBlock = layerBlock)
            }
            canvas.restore()
            return@drawBackdropLayer
        }
        recordLayer(
            this@DrawBackdropNode,
            layer,
            size = IntSize(
                size.width.toInt() + padding.toInt() * 2,
                size.height.toInt() + padding.toInt() * 2,
            ),
            block = recordBackdropBlock,
        )
        layer.topLeft = if (padding != 0f) IntOffset(-padding.toInt(), -padding.toInt()) else IntOffset.Zero
        drawLayer(layer)
    }
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.place(IntOffset.Zero)
        }
    }
    override fun ContentDrawScope.draw() {
        backdrop.contentVersion
        if (effectScope.update(this)) observeEffects()
        // Android 12 / 12L 能模糊，但没有负责融球、水滴和按压光轮廓的运行时着色器。
        // 保留外扩采样，在合成时按控件轮廓裁掉多余的模糊区域。
        if ((meltBinding == null && bud == null && pressLight == null) ||
            !isRuntimeShaderEffectSupported()
        ) {
            clipToOwnShape { drawCardContents() }
            return
        }
        val p = padding
        val budState = bud
        if (budState != null && p > 0f) {
            val drops = budState.frameDrops()
            if (drops.isEmpty()) {
                clipRect(-p, -p, size.width + p, size.height + p) { drawBackdropLayer() }
            } else {
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                // 节点四周留 24px 安全边：模糊 / 折射 / Mirror 平铺在裁剪边界内仍与整层一致。
                val m = 24f
                var l = -m
                var t = -m
                var r = size.width + m
                var b = size.height + m
                for (i in drops.indices) {
                    val d = drops[i]
                    val rad = max(d.radiusX, d.radiusY) + d.softness + m
                    l = min(l, cx + d.x - rad)
                    t = min(t, cy + d.y - rad)
                    r = max(r, cx + d.x + rad)
                    b = max(b, cy + d.y + rad)
                }
                clipRect(
                    max(l, -p),
                    max(t, -p),
                    min(r, size.width + p),
                    min(b, size.height + p),
                ) { drawBackdropLayer() }
            }
        } else {
            // 滤镜外扩再留 32px，边缘折射/反射采样跨过采样层边时结果与整层不裁逐像素一致。
            val e = 32f
            clipRect(-p - e, -p - e, size.width + p + e, size.height + p + e) { drawBackdropLayer() }
        }
        clipToOwnShape {
            onDrawSurface?.invoke(this)
            drawContent()
        }
    }
    private fun ContentDrawScope.clipToOwnShape(block: ContentDrawScope.() -> Unit) {
        val contentScope = this
        when (val outline = shapeProvider.shape.createOutline(size, layoutDirection, this)) {
            is Outline.Rectangle -> clipRect(
                outline.rect.left, outline.rect.top, outline.rect.right, outline.rect.bottom,
            ) { contentScope.block() }
            is Outline.Rounded -> {
                val roundRect = outline.roundRect
                val w = size.width
                val h = size.height
                val radius = roundRect.topLeftCornerRadius.x
                var path = clipPathCache
                if (path == null || clipPathW != w || clipPathH != h || clipPathRadius != radius) {
                    path = Path().apply { addRoundRect(roundRect) }
                    clipPathCache = path
                    clipPathW = w
                    clipPathH = h
                    clipPathRadius = radius
                }
                clipPath(path) { contentScope.block() }
            }
            is Outline.Generic -> clipPath(outline.path) { contentScope.block() }
        }
    }
    private fun ContentDrawScope.drawCardContents() {
        drawBackdropLayer()
        onDrawSurface?.invoke(this)
        drawContent()
    }
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached || !isAttached) return
        val layoutSize = coordinates.size
        // 相同背景和按钮一起移动时，窗口坐标每帧都变，但采样位置、按钮间距没变。
        // 平时也记录相对采样层的坐标，转场中允许 0.5px 浮点容差，避免缩放/拖动首帧反复重采样。
        val source = (backdrop as? LayerBackdrop)?.layerCoordinates
        val inTransit = currentValueOf(LocalGlassInTransit)
        if (source != null && source.isAttached) {
            val delta = try {
                source.localPositionOf(coordinates)
            } catch (_: Exception) {
                null
            }?.takeIf { it.x.isFinite() && it.y.isFinite() }
            val prevDelta = lastDelta
            val sameDelta = delta != null && prevDelta != null &&
                abs(delta.x - prevDelta.x) < 0.5f &&
                abs(delta.y - prevDelta.y) < 0.5f
            if (inTransit && coordinates === layoutCoordinates && layoutSize == lastSize &&
                source === lastSource && sameDelta
            ) {
                return
            }
            lastSource = source
            lastDelta = delta
        } else {
            lastSource = null
            lastDelta = null
        }
        if (meltBinding != null && layoutSize.width > 1 && layoutSize.height > 1) {
            val shapeRadius = shapeProvider.innerShape.meltCornerRadiusPx(
                Size(layoutSize.width.toFloat(), layoutSize.height.toFloat()),
                requireDensity(),
            )
            if (shapeRadius > 0f) meltBinding?.entry?.updateRadius(shapeRadius)
        }
        meltBinding?.entry?.onPositioned(coordinates)
        if (backdrop.isCoordinatesDependent) {
            layoutCoordinates = coordinates
            val pos = try {
                coordinates.positionInWindow()
            } catch (_: Exception) {
                null
            }
            if (pos != null && (pos.x != lastWindowX || pos.y != lastWindowY)) {
                lastWindowX = pos.x
                lastWindowY = pos.y
                invalidateDraw()
            }
            val size = coordinates.size
            if (size != lastSize) {
                lastSize = size
                invalidateDraw()
            }
        } else if (layoutCoordinates != null) {
            layoutCoordinates = null
            invalidateDraw()
        }
    }
    private val geometryListener: () -> Unit = {
        invalidateDrawCache()
        invalidateDraw()
    }

    /** 只有本组融球开启的节点才订阅组内图层变换；光斑走自己的版本，不触发几何重算。 */
    fun updateGeometryListener() {
        val melt = meltBinding?.registry?.config
        val meltActive = melt != null && melt.enabled && melt.reach.value > 0f && melt.maxNeighbors > 0
        val targetBinding = if (linked && meltActive) meltBinding else null
        val targetRegistry = targetBinding?.registry
        if (targetBinding === geometryBinding && targetRegistry === geometryRegistry) return
        geometryBinding?.removeGeometryListener(geometryListener)
        geometryRegistry?.removeGeometryListener(geometryListener)
        geometryBinding = targetBinding
        geometryRegistry = targetRegistry
        targetBinding?.addGeometryListener(geometryListener)
        targetRegistry?.addGeometryListener(geometryListener)
    }
    override fun onObservedReadsChanged() {
        invalidateDrawCache()
        invalidateDraw()
    }
    fun invalidateDrawCache() {
        observeEffects()
    }
    private fun observeEffects() {
        observeReads { updateEffects() }
    }
    private fun updateEffects() {
        if (!isRenderEffectSupported()) {
            graphicsLayer?.apply {
                renderEffect = null
                compositingStrategy = CompositingStrategy.Auto
            }
            padding = 0f
            return
        }
        val size = effectScope.size
        if (!(size.width > 0f) || !(size.height > 0f)) return
        val density = effectScope.density
        val shapeRadius = shapeProvider.innerShape.meltCornerRadiusPx(size, Density(density))
        lastMeltRadius = shapeRadius
        if (shapeRadius > 0f) meltBinding?.entry?.updateRadius(shapeRadius)
        val frame = buildMeltFrame(size, density)
        val meltPad = meltPaddingPx(frame, density)
        var appliedRadius = Float.NaN
        var appliedAppearance: GlassMeltAppearance? = null
        LiveShaderBuildScope.withMelt(frame, meltToken) {
            effectScope.applyEffects(meltPad, effects)
            appliedRadius = LiveShaderBuildScope.appliedRadius
            appliedAppearance = LiveShaderBuildScope.appliedAppearance
        }
        if (appliedAppearance != null) meltBinding?.entry?.updateAppearance(appliedAppearance)
        val useRadius = if (appliedRadius.isFinite() && appliedRadius > 0f) appliedRadius else shapeRadius
        meltBinding?.entry?.updateRadius(useRadius)
        val effect = effectScope.renderEffect
        if (effect != null || effectScope.padding != 0f) {
            val layer = obtainGraphicsLayer()
            // 带 RenderEffect 的玻璃节点启用 Offscreen 缓存：窗口其他区域动效重绘时复用
            // 已算好的模糊+折射纹理，只有 recordLayer 重新采样时才重跑着色器。
            layer.compositingStrategy = if (effect != null) {
                CompositingStrategy.Offscreen
            } else {
                CompositingStrategy.Auto
            }
            layer.renderEffect = effect
        } else {
            graphicsLayer?.apply {
                renderEffect = null
                compositingStrategy = CompositingStrategy.Auto
            }
        }
        padding = effectScope.padding
    }

    /** 当前帧融球参数；没有邻居、水滴、光斑时返回 null，只有光斑时由调用方选择轻量高光程序。 */
    private fun buildMeltFrame(size: Size, density: Float): GlassMeltUniforms? {
        val binding = meltBinding
        val bud = bud
        val ownLight = pressLight
        if (binding == null && bud == null && ownLight == null) return null
        var neighbors: List<com.haooz.softglass.melt.GlassMeltNeighbor> = emptyList()
        var sx = 1f
        var sy = 1f
        // 自己是光源时光斑逐帧变化只失效这个节点；有邻居时 neighbors() 再订阅那些光源。
        ownLight?.version
        if (binding != null && size.width > 0f && size.height > 0f) {
            // currentRect() 实时读 boundsInRoot：自带按压缩放 / 拖拽位移，rAF 级准确
            val rect = binding.entry.currentRect()
            if (rect != null) {
                sx = rect.sx
                sy = rect.sy
                neighbors = binding.neighbors(rect, density)
            }
        }
        val drops = bud?.frameDrops() ?: emptyList()
        val selfLight = ownLight?.snapshot()
        if (neighbors.isEmpty() && drops.isEmpty() && selfLight == null) return null
        return GlassMeltUniforms(
            neighbors = neighbors,
            drops = drops,
            fadePx = 1.5f * density,
            selfScaleX = sx,
            selfScaleY = sy,
            selfDistScale = 0.5f * (sx + sy),
            selfLight = selfLight,
        )
    }
    private fun meltPaddingPx(frame: GlassMeltUniforms?, density: Float): Float {
        var pad = 0f
        if (frame?.neighbors?.isNotEmpty() == true) meltBinding?.let {
            val reach = it.registry.config.reach.value * density
            // 分界线在两块玻璃中间：每块最多要画到 reach / 2 再留几个像素给外鼓与抗锯齿
            pad = max(pad, reach * 0.5f + 4f)
        }
        if (frame?.drops?.isNotEmpty() == true) bud?.let { pad = max(pad, it.paddingPx) }
        return if (pad > 0f) ceil(pad) else 0f
    }
    private fun obtainGraphicsLayer(): GraphicsLayer =
        graphicsLayer ?: requireGraphicsContext().createGraphicsLayer().also { graphicsLayer = it }
    override fun onAttach() {
        linked = true
        if (ownsBinding) meltBinding?.attach()
        updateGeometryListener()
        meltBinding?.entry?.updatePressLight(pressLight)
        meltBinding?.entry?.let { entry ->
            // 已经拿到过坐标（同节点重挂）时先把上一次的圆角补上
            lastMeltRadius = entry.radius
        }
        observeEffects()
    }
    override fun onDetach() {
        linked = false
        geometryBinding?.removeGeometryListener(geometryListener)
        geometryBinding = null
        geometryRegistry?.let { registry ->
            registry.removeGeometryListener(geometryListener)
            geometryRegistry = null
        }
        meltBinding?.entry?.updatePressLight(null)
        if (ownsBinding) meltBinding?.detach()
        graphicsLayer?.let { layer ->
            requireGraphicsContext().releaseGraphicsLayer(layer)
            graphicsLayer = null
        }
        effectScope.reset()
        layoutCoordinates = null
        lastSource = null
        lastDelta = null
        clipPathCache = null
    }
}
