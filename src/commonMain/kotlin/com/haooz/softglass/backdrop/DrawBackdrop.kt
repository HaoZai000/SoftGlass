package com.haooz.softglass.backdrop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.haooz.softglass.backdrop.backdrops.LayerBackdrop
import com.haooz.softglass.backdrop.backdrops.readBackdropTransform
import com.haooz.softglass.backdrop.shadow.Shadow
import com.haooz.softglass.backdrop.shadow.ShadowElement
import com.haooz.softglass.glass.drawBounds
import com.haooz.softglass.glass.GlassMeltAppearance
import com.haooz.softglass.glass.GlassMeltUniforms
import com.haooz.softglass.glass.GlassPressLightState
import com.haooz.softglass.internal.LiveShaderBuildScope
import com.haooz.softglass.internal.recordLayer
import com.haooz.softglass.internal.ShapeProvider
import com.haooz.softglass.melt.GlassBudState
import com.haooz.softglass.melt.GlassMeltBinding
import com.haooz.softglass.melt.GlassMeltNeighbor
import com.haooz.softglass.melt.GlassMeltRegistry
import com.haooz.softglass.melt.glassTransform
import com.haooz.softglass.melt.GlassTransformTracker
import com.haooz.softglass.melt.LocalGlassMeltRegistry
import com.haooz.softglass.melt.meltCornerRadiusPx
import com.haooz.softglass.melt.rememberGlassMeltBinding
import com.haooz.softglass.melt.solidMeltSurface
import com.haooz.softglass.platform.isRenderEffectSupported
import com.haooz.softglass.platform.isRuntimeShaderEffectSupported
import com.haooz.softglass.platform.retainsChildLayers
import com.haooz.softglass.shape.Continuity
import com.haooz.softglass.shape.ContinuousRoundedRectangle
import kotlin.math.abs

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
    val registry = if (melt && meltBinding == null) LocalGlassMeltRegistry.current ?: GlassMeltRegistry.shared else null
    val ownedBinding = if (registry != null) remember(registry) { GlassMeltBinding(registry.newEntry()) } else null
    val binding = if (melt) meltBinding ?: ownedBinding else null
    val ownsBinding = meltBinding == null
    // 采样变换直接取自布局坐标。图层的位移或拉伸同时需要通知融球邻居。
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

/**
 * 带材质开关的融球控件。传入 [solidColor] 直接绘制实色表面，传 [Color.Unspecified] 使用玻璃链。
 * [onDrawSurface] 只负责额外的按压蒙层等，两条路径都在内容之前、形状内部绘制。
 */
@Composable
fun Modifier.drawMeltSurface(
    backdrop: GlassBackdrop,
    shape: () -> Shape,
    effects: GlassEffectScope.() -> Unit,
    solidColor: Color,
    shadow: (() -> Shadow?)? = DefaultShadow,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    melt: Boolean = true,
    meltBinding: GlassMeltBinding? = null,
    bud: GlassBudState? = null,
): Modifier {
    if (solidColor == Color.Unspecified) {
        return drawBackdrop(
            backdrop, shape, effects, shadow, layerBlock, onDrawSurface,
            melt = melt, bud = bud, meltBinding = meltBinding,
        )
    }
    val binding = if (melt && solidColor.alpha > 0f) meltBinding ?: rememberGlassMeltBinding() else null
    val base = if (layerBlock != null) glassTransform(binding, layerBlock) else this
    val surface = if (shadow == null) base else {
        base.then(ShadowElement(ShapeProvider(shape), shadow, binding, solidBud = bud))
    }
    return surface.solidMeltSurface(
        solidColor, shape(), meltBinding = binding, melt = binding != null, bud = bud,
    ).then(if (onDrawSurface != null) Modifier.drawBehind(onDrawSurface) else Modifier)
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
            node.clearMeltPosition()
            if (node.ownsBinding) node.meltBinding?.detach()
            node.meltBinding = meltBinding
            node.ownsBinding = ownsBinding
            if (node.linked && node.ownsBinding) meltBinding?.attach()
            meltBinding?.entry?.updateSolidColor(Color.Unspecified)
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
    private var clipRoundRect: RoundRect? = null
    private var layoutCoordinates: LayoutCoordinates? = null
    private var lastSource: LayoutCoordinates? = null
    private val lastPlacement = Matrix()
    private var lastSize = IntSize.Zero
    private var padding = 0f
    private var shaderClipsBackdrop = false
    private var outputBounds: Rect? = null
    private var extraRight = 0

    /** 是否挂在树上（Modifier.Node 的生命周期回调配对用）。 */
    var linked: Boolean = false
        private set
    private var meltCoordinates: LayoutCoordinates? = null
    private var geometryRegistry: GlassMeltRegistry? = null

    private var lastNeighbors: List<GlassMeltNeighbor> = emptyList()
    private var meltScaleX = 1f
    private var meltScaleY = 1f
    private var effectsDirty = true
    private var recordedSource: LayerBackdrop? = null
    private var recordedVersion = 0
    private var recordedScaleX = 1f
    private var recordedScaleY = 1f
    private val recordedTransform = Matrix()
    private val sampleTransform = Matrix()
    private var recordedSize = IntSize.Zero
    private var recordedPadding = 0
    private val sourceBlock: DrawScope.() -> Unit = {
        with(backdrop) {
            drawBackdrop(density = effectScope, coordinates = layoutCoordinates, layerBlock = layerBlock)
        }
    }
    private fun DrawScope.drawSource() {
        val custom = onDrawBackdrop
        if (custom != null) custom(this, sourceBlock) else sourceBlock()
    }
    private val recordBackdropBlock: DrawScope.() -> Unit = {
        val canvas = drawContext.canvas
        val pad = padding.toInt().toFloat()
        if (pad != 0f) canvas.translate(pad, pad)
        try {
            val source = backdrop
            if (source is LayerBackdrop && onDrawBackdrop == null) {
                with(source) { drawAt(sampleTransform) }
            } else {
                drawSource()
            }
        } finally {
            if (pad != 0f) canvas.translate(-pad, -pad)
        }
    }
    private val drawBackdropLayer: DrawScope.() -> Unit = drawBackdropLayer@{
        val layer = graphicsLayer
        val padding = padding

        // 无效果、无外扩时直接在当前 canvas 采样，不建离屏层。
        if (layer == null || (padding == 0f && layer.renderEffect == null)) {
            clipRect { drawSource() }
            return@drawBackdropLayer
        }
        val pad = padding.toInt()
        val extent = IntSize(size.width.toInt() + pad * 2 + extraRight, size.height.toInt() + pad * 2)
        // 自定义绘制回调可能读取任意快照，只有直接采样图层才可复用。
        val source = if (onDrawBackdrop == null) backdrop as? LayerBackdrop else null
        val version = source?.contentVersion ?: 0
        if (source != null && !source.updateTransform(layoutCoordinates, sampleTransform)) return@drawBackdropLayer
        // Android 硬件画布录下的是子 RenderNode 的引用。首帧后只换背景内容无需重录采样指令。
        val changed = recordedVersion != version &&
            (recordedVersion == 0 || !drawContext.canvas.retainsChildLayers())
        if (source == null || recordedSource !== source || changed ||
            recordedScaleX != source.recordedScaleX || recordedScaleY != source.recordedScaleY ||
            recordedSize != extent || recordedPadding != pad ||
            !recordedTransform.values.contentEquals(sampleTransform.values)
        ) {
            recordedSource = null
            // 失败时不回放上一帧的内容，下次绘制仍会重试。
            if (!recordLayer(this@DrawBackdropNode, layer, extent, recordBackdropBlock)) return@drawBackdropLayer
            layer.topLeft = IntOffset(-pad, -pad)
            recordedVersion = version
            if (source != null) {
                recordedTransform.setFrom(sampleTransform)
                recordedScaleX = source.recordedScaleX
                recordedScaleY = source.recordedScaleY
            }
            recordedSize = extent
            recordedPadding = pad
            recordedSource = source
        }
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
        val geometryChanged = updateMeltGeometry(density)
        if (effectScope.update(this) || effectsDirty || geometryChanged) {
            // 位置回调、光源和快照可在同一帧多次失效。等图层变换真正生效后统一求值。
            effectsDirty = false
            observeReads { updateEffects() }
        }
        // 无 shader 的模糊链（包括 API 31/32）即使有光源或融球句柄也必须裁剪。
        if (!shaderClipsBackdrop) {
            clipToOwnShape { drawCardContents() }
            return
        }
        // 滤镜输入仍保留模糊边距，输出只覆盖本节点和当前桥面、水滴。
        val bounds = outputBounds
        if (bounds == null) {
            clipRect { drawBackdropLayer() }
        } else {
            clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) { drawBackdropLayer() }
        }
        clipToOwnShape {
            onDrawSurface?.invoke(this)
            drawContent()
        }
    }
    private inline fun ContentDrawScope.clipToOwnShape(block: ContentDrawScope.() -> Unit) {
        val contentScope = this
        when (val outline = shapeProvider.shape.createOutline(size, layoutDirection, this)) {
            is Outline.Rectangle -> clipRect(
                outline.rect.left, outline.rect.top, outline.rect.right, outline.rect.bottom,
            ) { contentScope.block() }
            is Outline.Rounded -> {
                val roundRect = outline.roundRect
                var path = clipPathCache
                if (path == null || clipRoundRect != roundRect) {
                    path = Path().apply { addRoundRect(roundRect) }
                    clipPathCache = path
                    clipRoundRect = roundRect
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
        if (backdrop.isCoordinatesDependent) {
            val source = (backdrop as? LayerBackdrop)?.layerCoordinates?.takeIf { it.isAttached }
            val reference = source ?: coordinates.findRootCoordinates()
            val valid = reference.readBackdropTransform(coordinates, sampleTransform)
            val sameNode = coordinates === layoutCoordinates && layoutSize == lastSize && source === lastSource
            if (valid && sameNode && source != null && (meltBinding == null || meltCoordinates === coordinates) &&
                currentValueOf(LocalGlassInTransit) &&
                sameTransitPlacement()
            ) return
            // 左上角固定时也可能发生缩放或旋转，单独比较位置会把上一帧纹理拉伸。
            if (!valid || !sameNode || !sampleTransform.values.contentEquals(lastPlacement.values)) {
                if (valid) lastPlacement.setFrom(sampleTransform)
                invalidateDraw()
            }
            lastSource = source
            lastSize = layoutSize
            layoutCoordinates = coordinates
        } else if (layoutCoordinates != null) {
            layoutCoordinates = null
            lastSource = null
            invalidateDraw()
        }
        if (meltBinding != null && layoutSize.width > 1 && layoutSize.height > 1) {
            val shapeRadius = shapeProvider.innerShape.meltCornerRadiusPx(
                Size(layoutSize.width.toFloat(), layoutSize.height.toFloat()),
                requireDensity(),
            )
            meltBinding?.entry?.updateRadius(shapeRadius)
        }
        meltCoordinates = if (meltBinding != null) coordinates else null
        meltBinding?.entry?.onPositioned(coordinates)
    }

    private fun sameTransitPlacement(): Boolean {
        val current = sampleTransform.values
        val previous = lastPlacement.values
        for (i in current.indices) {
            if (current[i] == previous[i]) continue
            // 页面转场只对平移分量保留半像素容差。
            if (i !in 12..13 || abs(current[i] - previous[i]) >= 0.5f) return false
        }
        return true
    }

    private val geometryListener: () -> Unit = { if (linked) invalidateDraw() }

    /** 只有本组融球开启的节点才订阅组内图层变换；光斑走自己的版本，不触发几何重算。 */
    fun updateGeometryListener() {
        val registry = meltBinding?.registry?.takeIf { linked && it.meltActive }
        if (registry === geometryRegistry) return
        geometryRegistry?.removeGeometryListener(geometryListener)
        geometryRegistry = registry
        registry?.addGeometryListener(geometryListener)
    }
    fun clearMeltPosition() {
        meltBinding?.entry?.clearPosition(meltCoordinates)
        meltCoordinates = null
    }
    override fun onObservedReadsChanged() = invalidateDrawCache()

    fun invalidateDrawCache() {
        // 绘制过程中发出的 invalidateDraw 可能被父图层合并。下一次失效仍然要请求重绘。
        effectsDirty = true
        if (linked) invalidateDraw()
    }

    private fun updateEffects() {
        if (!isRenderEffectSupported()) {
            graphicsLayer?.apply {
                renderEffect = null
                compositingStrategy = CompositingStrategy.Auto
            }
            padding = 0f
            shaderClipsBackdrop = false
            return
        }
        val size = effectScope.size
        if (!(size.width > 0f) || !(size.height > 0f)) return
        val density = effectScope.density
        val shapeRadius = if (meltBinding != null) {
            shapeProvider.innerShape.meltCornerRadiusPx(size, effectScope)
        } else 0f
        val frame = if (isRuntimeShaderEffectSupported()) buildMeltFrame(density) else null
        // 水滴通常只在右侧。左上原点仍由 padding 决定，右侧按实际水滴补宽。
        val bounds = frame?.takeIf { it.neighbors.isNotEmpty() || it.drops.isNotEmpty() }?.drawBounds(size)
        val meltPad = if (bounds != null) maxOf(-bounds.left, -bounds.top, bounds.bottom - size.height) else 0f
        var appliedRadius = Float.NaN
        var appliedAppearance: GlassMeltAppearance? = null
        LiveShaderBuildScope.withMelt(frame, meltBinding != null) {
            effectScope.applyEffects(meltPad, effects)
            appliedRadius = LiveShaderBuildScope.appliedRadius
            appliedAppearance = LiveShaderBuildScope.appliedAppearance
        }
        meltBinding?.entry?.updateAppearance(appliedAppearance)
        val useRadius = if (appliedRadius.isFinite()) appliedRadius else shapeRadius
        meltBinding?.entry?.updateRadius(useRadius)
        val effect = effectScope.renderEffect
        // 相同的 G2 轮廓由 shader 做一次抗锯齿。无邻居时开关融球不应改变边缘透明度。
        shaderClipsBackdrop = effect != null && appliedRadius.isFinite() &&
            (bounds != null || matchesGlassOutline(size, appliedRadius))
        if (effect != null || effectScope.padding != 0f) {
            val layer = obtainGraphicsLayer()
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
        outputBounds = if (shaderClipsBackdrop) bounds else null
        extraRight = if (bounds != null && shaderClipsBackdrop && frame.drops.isNotEmpty()) {
            (bounds.right - size.width - meltPad).toInt().coerceAtLeast(0)
        } else 0
    }

    private fun matchesGlassOutline(size: Size, radius: Float): Boolean {
        val shape = shapeProvider.innerShape as? ContinuousRoundedRectangle ?: return false
        if (shape.continuity != Continuity.Default) return false
        val corner = shape.topStart
        if (corner != shape.topEnd || corner != shape.bottomStart || corner != shape.bottomEnd) return false
        return abs(shape.meltCornerRadiusPx(size, effectScope) - radius) < 0.001f
    }

    // 在 draw 中订阅组版本，只有当前面板的几何或邻居参数变化时才更新渲染效果。
    private fun updateMeltGeometry(density: Float): Boolean {
        val binding = meltBinding
        val rect = if (binding != null && isRuntimeShaderEffectSupported()) binding.entry.currentRect() else null
        val neighbors = if (rect != null && binding != null) binding.neighbors(rect, density) else emptyList()
        val sx = rect?.sx ?: 1f
        val sy = rect?.sy ?: 1f
        val changed = neighbors !== lastNeighbors || (neighbors.isNotEmpty() || bud != null) &&
            (sx != meltScaleX || sy != meltScaleY)
        lastNeighbors = neighbors
        meltScaleX = sx
        meltScaleY = sy
        return changed
    }

    private fun buildMeltFrame(density: Float): GlassMeltUniforms? {
        val bud = bud
        val ownLight = pressLight
        val neighbors = lastNeighbors
        // 光斑和水滴可以只改变外观而不移动节点，保留对当前光源和动画的独立观察。
        ownLight?.version
        for (i in neighbors.indices) neighbors[i].pressLightState?.version
        val drops = bud?.frameDrops() ?: emptyList()
        val selfLight = ownLight?.snapshot()
        if (neighbors.isEmpty() && drops.isEmpty() && selfLight == null) return null
        return GlassMeltUniforms(
            neighbors = neighbors,
            drops = drops,
            fadePx = 1.5f * density,
            selfScaleX = meltScaleX,
            selfScaleY = meltScaleY,
            selfDistScale = 0.5f * (meltScaleX + meltScaleY),
            selfLight = selfLight,
        )
    }
    private fun obtainGraphicsLayer(): GraphicsLayer =
        graphicsLayer ?: requireGraphicsContext().createGraphicsLayer().also { graphicsLayer = it }
    override fun onAttach() {
        linked = true
        if (ownsBinding) meltBinding?.attach()
        meltBinding?.entry?.updateSolidColor(Color.Unspecified)
        updateGeometryListener()
        meltBinding?.entry?.updatePressLight(pressLight)
        effectsDirty = true
    }
    override fun onDetach() {
        linked = false
        clearMeltPosition()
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
        lastNeighbors = emptyList()
        meltScaleX = 1f
        meltScaleY = 1f
        recordedSource = null
        layoutCoordinates = null
        lastSize = IntSize.Zero
        lastSource = null
        lastPlacement.reset()
        clipPathCache = null
        clipRoundRect = null
        shaderClipsBackdrop = false
        outputBounds = null
        extraRight = 0
        padding = 0f
    }
}
