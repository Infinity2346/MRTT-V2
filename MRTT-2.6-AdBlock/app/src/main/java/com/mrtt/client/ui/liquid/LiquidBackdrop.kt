// SPDX-License-Identifier: GPL-3.0-only
// Liquid Glass backdrop engine and AGSL shaders adapted from:
// - Kyant0/AndroidLiquidGlass (Apache-2.0): https://github.com/Kyant0/AndroidLiquidGlass
// - tiann/KernelSU (GPL-3.0): https://github.com/tiann/KernelSU
package com.mrtt.client.ui

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

internal val isLiquidBlurSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

internal val isLiquidShaderSupported: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

/** Нижний отступ, занимаемый плавающей панелью навигации (для прокручиваемых вкладок). */
internal val LocalNavBarBottomReserve = compositionLocalOf { 0.dp }

internal class LiquidLayerTransform {
    var scaleX: Float = 1f
    var scaleY: Float = 1f

    fun reset() {
        scaleX = 1f
        scaleY = 1f
    }
}

@Stable
internal interface LiquidBackdrop {
    fun DrawScope.drawBackdrop(
        coordinates: LayoutCoordinates?,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
    )
}

@Composable
internal fun rememberLayerLiquidBackdrop(
    graphicsLayer: GraphicsLayer = rememberGraphicsLayer(),
): LayerLiquidBackdrop = remember(graphicsLayer) { LayerLiquidBackdrop(graphicsLayer) }

@Stable
internal class LayerLiquidBackdrop(
    val graphicsLayer: GraphicsLayer,
) : LiquidBackdrop {
    internal var layerCoordinates: LayoutCoordinates? by mutableStateOf(null)

    override fun DrawScope.drawBackdrop(
        coordinates: LayoutCoordinates?,
        scaleX: Float,
        scaleY: Float,
    ) {
        val target = coordinates ?: return
        val source = layerCoordinates ?: return
        if (!target.isAttached || !source.isAttached) return
        if (graphicsLayer.size.width <= 0 || graphicsLayer.size.height <= 0) return

        val sx = if (abs(scaleX) > 1e-4f) scaleX else 1f
        val sy = if (abs(scaleY) > 1e-4f) scaleY else 1f
        withTransform({
            if (sx != 1f || sy != 1f) {
                scale(1f / sx, 1f / sy, Offset.Zero)
            }
            val offset = try {
                source.localPositionOf(target, Offset.Zero)
            } catch (_: IllegalArgumentException) {
                target.positionInWindow() - source.positionInWindow()
            }
            translate(-offset.x, -offset.y)
        }) {
            drawLayer(graphicsLayer)
        }
    }
}

@Stable
internal class CombinedLiquidBackdrop(
    private val first: LiquidBackdrop,
    private val second: LiquidBackdrop,
) : LiquidBackdrop {
    override fun DrawScope.drawBackdrop(
        coordinates: LayoutCoordinates?,
        scaleX: Float,
        scaleY: Float,
    ) {
        with(first) { drawBackdrop(coordinates, scaleX, scaleY) }
        with(second) { drawBackdrop(coordinates, scaleX, scaleY) }
    }
}

@Composable
internal fun rememberCombinedLiquidBackdrop(
    first: LiquidBackdrop,
    second: LiquidBackdrop,
): LiquidBackdrop = remember(first, second) { CombinedLiquidBackdrop(first, second) }

/**
 * Записывает отрисовку узла в [LayerLiquidBackdrop], чтобы соседние «стеклянные» элементы
 * могли размывать и преломлять содержимое позади себя.
 * При [drawToScreen] = false слой только записывается в offscreen-буфер и не рисуется поверх
 * родителя (без `alpha(0f)`, чтобы HWUI не пропускал запись дисплей-листа).
 * На API < 31 запись пропускается без лишних накладных расходов.
 */
internal fun Modifier.layerLiquidBackdrop(
    backdrop: LayerLiquidBackdrop,
    drawToScreen: Boolean = true,
): Modifier = if (isLiquidBlurSupported) {
    this then LayerLiquidBackdropElement(backdrop, drawToScreen)
} else {
    this
}

private class LayerLiquidBackdropElement(
    val backdrop: LayerLiquidBackdrop,
    val drawToScreen: Boolean,
) : ModifierNodeElement<LayerLiquidBackdropNode>() {
    override fun create() = LayerLiquidBackdropNode(backdrop, drawToScreen)

    override fun update(node: LayerLiquidBackdropNode) {
        if (node.backdrop != backdrop) {
            node.backdrop.layerCoordinates = null
            node.backdrop = backdrop
        }
        node.drawToScreen = drawToScreen
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "layerLiquidBackdrop"
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is LayerLiquidBackdropElement &&
                backdrop == other.backdrop &&
                drawToScreen == other.drawToScreen
            )

    override fun hashCode(): Int = 31 * backdrop.hashCode() + drawToScreen.hashCode()
}

private class LayerLiquidBackdropNode(
    var backdrop: LayerLiquidBackdrop,
    var drawToScreen: Boolean,
) : DrawModifierNode, GlobalPositionAwareModifierNode, Modifier.Node() {

    override fun ContentDrawScope.draw() {
        val w = size.width.toInt()
        val h = size.height.toInt()
        if (w > 0 && h > 0) {
            // Используем DrawScope-перегрузку record(IntSize), т.к. метод-член GraphicsLayer.record
            // выбрасывает исключение при записи drawContent() в LayoutNodeDrawScope.
            backdrop.graphicsLayer.record(IntSize(w, h)) {
                this@draw.drawContent()
            }
            if (drawToScreen) {
                drawLayer(backdrop.graphicsLayer)
            }
        } else if (drawToScreen) {
            drawContent()
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            val changed = backdrop.layerCoordinates !== coordinates
            backdrop.layerCoordinates = coordinates
            if (changed) invalidateDraw()
        }
    }

    override fun onDetach() {
        backdrop.layerCoordinates = null
    }
}

internal class LiquidEffectScope : Density {
    override var density: Float = 1f
    override var fontScale: Float = 1f
    var size: Size = Size.Zero
    var layoutDirection: LayoutDirection = LayoutDirection.Ltr
    var shape: Shape = androidx.compose.foundation.shape.CircleShape

    var paddingPx: Float = 0f
    internal var saturation: Float = 1f
    internal var blurRadiusX: Float = 0f
    internal var blurRadiusY: Float = 0f
    internal var refractionHeight: Float = 0f
    internal var refractionAmount: Float = 0f
    internal var depthEffect: Boolean = false
    internal var chromaticAberration: Float = 0f

    internal fun reset(scope: DrawScope, shape: Shape) {
        density = scope.density
        fontScale = scope.fontScale
        size = scope.size
        layoutDirection = scope.layoutDirection
        this.shape = shape
        paddingPx = 0f
        saturation = 1f
        blurRadiusX = 0f
        blurRadiusY = 0f
        refractionHeight = 0f
        refractionAmount = 0f
        depthEffect = false
        chromaticAberration = 0f
    }

    fun vibrancy(saturation: Float = 1.5f) {
        this.saturation = saturation
    }

    fun blur(radiusX: Float, radiusY: Float = radiusX) {
        if (radiusX > 0f && radiusY > 0f) {
            blurRadiusX = radiusX
            blurRadiusY = radiusY
            val pad = maxOf(radiusX, radiusY) * 2f
            if (paddingPx < pad) paddingPx = pad
        }
    }

    fun lens(
        refractionHeight: Float,
        refractionAmount: Float,
        depthEffect: Boolean = false,
        chromaticAberration: Float = 0f,
    ) {
        if (refractionHeight >= 0.5f && refractionAmount >= 0.5f) {
            this.refractionHeight = refractionHeight
            this.refractionAmount = refractionAmount
            this.depthEffect = depthEffect
            this.chromaticAberration = chromaticAberration.coerceAtLeast(0f)
            if (paddingPx < refractionAmount) paddingPx = refractionAmount
        }
    }
}

internal fun Modifier.drawLiquidBackdrop(
    backdrop: LiquidBackdrop,
    shape: Shape,
    effects: LiquidEffectScope.() -> Unit,
    layerTransform: (LiquidLayerTransform.() -> Unit)? = null,
    shadowElevationPx: (() -> Float)? = null,
    ambientShadowColor: Color = Color.Black,
    spotShadowColor: Color = Color.Black,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    onDrawFront: (DrawScope.() -> Unit)? = null,
): Modifier {
    val transformAndClip = Modifier.graphicsLayer {
        this.shape = shape
        this.clip = true
        this.compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
        if (shadowElevationPx != null) {
            this.shadowElevation = shadowElevationPx().coerceAtLeast(0f)
            this.ambientShadowColor = ambientShadowColor
            this.spotShadowColor = spotShadowColor
        }
        if (layerTransform != null) {
            val t = LiquidLayerTransform()
            t.layerTransform()
            this.scaleX = t.scaleX
            this.scaleY = t.scaleY
        }
    }
    return this then transformAndClip then DrawLiquidBackdropElement(
        backdrop = backdrop,
        shape = shape,
        effects = effects,
        layerTransform = layerTransform,
        onDrawSurface = onDrawSurface,
        onDrawFront = onDrawFront,
    )
}

private class DrawLiquidBackdropElement(
    val backdrop: LiquidBackdrop,
    val shape: Shape,
    val effects: LiquidEffectScope.() -> Unit,
    val layerTransform: (LiquidLayerTransform.() -> Unit)?,
    val onDrawSurface: (DrawScope.() -> Unit)?,
    val onDrawFront: (DrawScope.() -> Unit)?,
) : ModifierNodeElement<DrawLiquidBackdropNode>() {
    override fun create() = DrawLiquidBackdropNode(
        backdrop, shape, effects, layerTransform, onDrawSurface, onDrawFront
    )

    override fun update(node: DrawLiquidBackdropNode) {
        node.backdrop = backdrop
        node.shape = shape
        node.effects = effects
        node.layerTransform = layerTransform
        node.onDrawSurface = onDrawSurface
        node.onDrawFront = onDrawFront
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "drawLiquidBackdrop"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DrawLiquidBackdropElement) return false
        return backdrop == other.backdrop &&
            shape == other.shape &&
            effects == other.effects &&
            layerTransform == other.layerTransform &&
            onDrawSurface == other.onDrawSurface &&
            onDrawFront == other.onDrawFront
    }

    override fun hashCode(): Int {
        var r = backdrop.hashCode()
        r = 31 * r + shape.hashCode()
        r = 31 * r + effects.hashCode()
        r = 31 * r + (layerTransform?.hashCode() ?: 0)
        r = 31 * r + (onDrawSurface?.hashCode() ?: 0)
        r = 31 * r + (onDrawFront?.hashCode() ?: 0)
        return r
    }
}

private data class EffectCacheKey(
    val width: Float,
    val height: Float,
    val layoutDirection: LayoutDirection,
    val shape: Shape,
    val paddingInt: Int,
    val saturation: Float,
    val blurX: Float,
    val blurY: Float,
    val refractionHeight: Float,
    val refractionAmount: Float,
    val depthEffect: Boolean,
    val chromaticAberration: Float,
)

private class DrawLiquidBackdropNode(
    var backdrop: LiquidBackdrop,
    var shape: Shape,
    var effects: LiquidEffectScope.() -> Unit,
    var layerTransform: (LiquidLayerTransform.() -> Unit)?,
    var onDrawSurface: (DrawScope.() -> Unit)?,
    var onDrawFront: (DrawScope.() -> Unit)?,
) : DrawModifierNode, GlobalPositionAwareModifierNode, Modifier.Node() {

    private val effectScope = LiquidEffectScope()
    private val transform = LiquidLayerTransform()
    private var graphicsLayer: GraphicsLayer? = null
    private var layoutCoordinates: LayoutCoordinates? by mutableStateOf(null)
    private var lastEffectKey: EffectCacheKey? = null
    private var cachedRenderEffect: RenderEffect? = null
    private val shaderCache = HashMap<String, Any>(2)

    override fun ContentDrawScope.draw() {
        val w = size.width.toInt()
        val h = size.height.toInt()
        val layer = graphicsLayer

        if (isLiquidBlurSupported && layer != null && w > 0 && h > 0) {
            effectScope.reset(this, shape)
            effectScope.effects()
            val padInt = ceil(effectScope.paddingPx).toInt().coerceAtLeast(0)

            val key = EffectCacheKey(
                width = size.width,
                height = size.height,
                layoutDirection = layoutDirection,
                shape = shape,
                paddingInt = padInt,
                saturation = effectScope.saturation,
                blurX = effectScope.blurRadiusX,
                blurY = effectScope.blurRadiusY,
                refractionHeight = effectScope.refractionHeight,
                refractionAmount = effectScope.refractionAmount,
                depthEffect = effectScope.depthEffect,
                chromaticAberration = effectScope.chromaticAberration,
            )
            if (key != lastEffectKey) {
                lastEffectKey = key
                cachedRenderEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    buildRenderEffect(effectScope, padInt, shaderCache)
                } else {
                    null
                }
                layer.renderEffect = cachedRenderEffect
            }

            transform.reset()
            layerTransform?.invoke(transform)

            layer.record(IntSize(w + padInt * 2, h + padInt * 2)) {
                val canvas = drawContext.canvas
                if (padInt != 0) canvas.translate(padInt.toFloat(), padInt.toFloat())
                with(backdrop) {
                    drawBackdrop(layoutCoordinates, transform.scaleX, transform.scaleY)
                }
                if (padInt != 0) canvas.translate(-padInt.toFloat(), -padInt.toFloat())
            }
            layer.topLeft = if (padInt != 0) IntOffset(-padInt, -padInt) else IntOffset.Zero
            drawLayer(layer)
        }

        onDrawSurface?.invoke(this)
        drawContent()
        onDrawFront?.invoke(this)
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            layoutCoordinates = coordinates
            invalidateDraw()
        }
    }

    override fun onAttach() {
        graphicsLayer = requireGraphicsContext().createGraphicsLayer()
    }

    override fun onDetach() {
        graphicsLayer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        graphicsLayer = null
        layoutCoordinates = null
        lastEffectKey = null
        cachedRenderEffect = null
        shaderCache.clear()
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private fun buildRenderEffect(
    scope: LiquidEffectScope,
    paddingInt: Int,
    shaderCache: MutableMap<String, Any>,
): RenderEffect? {
    var current: AndroidRenderEffect? = null

    if (scope.saturation != 1f) {
        val matrix = ColorMatrix().apply { setSaturation(scope.saturation) }
        val filter = ColorMatrixColorFilter(matrix)
        current = AndroidRenderEffect.createColorFilterEffect(filter)
    }

    if (scope.blurRadiusX > 0f && scope.blurRadiusY > 0f) {
        val blur = AndroidRenderEffect.createBlurEffect(
            scope.blurRadiusX,
            scope.blurRadiusY,
            Shader.TileMode.CLAMP,
        )
        current = if (current != null) AndroidRenderEffect.createChainEffect(blur, current) else blur
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        scope.refractionHeight >= 0.5f &&
        scope.refractionAmount >= 0.5f
    ) {
        val radii = cornerRadiiPx(scope.shape, scope.size, scope.layoutDirection, scope)
        val lens = buildLensEffect(
            size = scope.size,
            paddingPx = paddingInt.toFloat(),
            radii = radii,
            refractionHeight = scope.refractionHeight,
            refractionAmount = scope.refractionAmount,
            depthEffect = scope.depthEffect,
            chromaticAberration = scope.chromaticAberration,
            shaderCache = shaderCache,
        )
        current = if (current != null) AndroidRenderEffect.createChainEffect(lens, current) else lens
    }

    return current?.asComposeRenderEffect()
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildLensEffect(
    size: Size,
    paddingPx: Float,
    radii: FloatArray,
    refractionHeight: Float,
    refractionAmount: Float,
    depthEffect: Boolean,
    chromaticAberration: Float,
    shaderCache: MutableMap<String, Any>,
): AndroidRenderEffect {
    val dispersion = chromaticAberration > 0f
    val key = if (dispersion) "lens_disp" else "lens"
    val shader = (shaderCache[key] as? RuntimeShader) ?: RuntimeShader(
        if (dispersion) ROUNDED_RECT_REFRACTION_DISPERSION_AGSL else ROUNDED_RECT_REFRACTION_AGSL
    ).also { shaderCache[key] = it }

    shader.setFloatUniform("size", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
    shader.setFloatUniform("offset", -paddingPx, -paddingPx)
    shader.setFloatUniform("cornerRadii", radii)
    shader.setFloatUniform("refractionHeight", refractionHeight)
    shader.setFloatUniform("refractionAmount", -refractionAmount)
    shader.setFloatUniform("depthEffect", if (depthEffect) 1f else 0f)
    if (dispersion) {
        shader.setFloatUniform("chromaticAberration", chromaticAberration)
    }
    return AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
}

private fun cornerRadiiPx(
    shape: Shape,
    size: Size,
    layoutDirection: LayoutDirection,
    density: Density,
): FloatArray {
    val maxR = (size.minDimension / 2f).coerceAtLeast(0f)
    val corner = shape as? CornerBasedShape ?: return FloatArray(4) { maxR }
    val isLtr = layoutDirection == LayoutDirection.Ltr
    val tl = (if (isLtr) corner.topStart else corner.topEnd).toPx(size, density).coerceAtMost(maxR)
    val tr = (if (isLtr) corner.topEnd else corner.topStart).toPx(size, density).coerceAtMost(maxR)
    val br = (if (isLtr) corner.bottomEnd else corner.bottomStart).toPx(size, density).coerceAtMost(maxR)
    val bl = (if (isLtr) corner.bottomStart else corner.bottomEnd).toPx(size, density).coerceAtMost(maxR)
    return floatArrayOf(tl, tr, br, bl)
}

@Composable
internal fun rememberLiquidRimRenderer(): LiquidRimRenderer = remember { LiquidRimRenderer() }

/**
 * Рисует зеркальный световой контур «жидкого стекла» по краю формы:
 * на API 33+ используется направленный AGSL-шейдер по градиенту SDF,
 * на API 28–32 — мягкий диагональный градиентный штрих.
 */
internal class LiquidRimRenderer {
    private var shader: Any? = null

    fun draw(
        scope: DrawScope,
        shape: Shape,
        color: Color,
        angleDegrees: Float = 45f,
        falloff: Float = 1.25f,
        strokeWidth: Dp = 1.dp,
        alpha: Float = 1f,
        blendMode: BlendMode = BlendMode.Plus,
    ) {
        if (alpha <= 0.005f || scope.size.width <= 0f || scope.size.height <= 0f) return
        val outline = shape.createOutline(scope.size, scope.layoutDirection, scope)
        // Внешняя половина обводки срезается clip-маской контейнера, поэтому задаём удвоенную ширину.
        val stroke = Stroke(width = with(scope) { strokeWidth.toPx() } * 2f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            drawWithShader(scope, outline, shape, color, angleDegrees, falloff, stroke, alpha, blendMode)
        } else {
            val rad = angleDegrees * (PI / 180.0).toFloat()
            val dx = cos(rad) * scope.size.width * 0.5f
            val dy = sin(rad) * scope.size.height * 0.5f
            val cx = scope.size.width * 0.5f
            val cy = scope.size.height * 0.5f
            val brush = Brush.linearGradient(
                colorStops = arrayOf(
                    0.0f to color,
                    0.35f to color.copy(alpha = color.alpha * 0.22f),
                    0.65f to color.copy(alpha = color.alpha * 0.16f),
                    1.0f to color.copy(alpha = color.alpha * 0.65f),
                ),
                start = Offset(cx - dx, cy - dy),
                end = Offset(cx + dx, cy + dy),
            )
            scope.drawOutline(outline, brush = brush, alpha = alpha, style = stroke, blendMode = blendMode)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawWithShader(
        scope: DrawScope,
        outline: Outline,
        shape: Shape,
        color: Color,
        angleDegrees: Float,
        falloff: Float,
        stroke: Stroke,
        alpha: Float,
        blendMode: BlendMode,
    ) {
        val rs = (shader as? RuntimeShader)
            ?: RuntimeShader(SPECULAR_RIM_AGSL).also { shader = it }
        rs.setFloatUniform("size", scope.size.width.coerceAtLeast(1f), scope.size.height.coerceAtLeast(1f))
        rs.setFloatUniform("cornerRadii", cornerRadiiPx(shape, scope.size, scope.layoutDirection, scope))
        rs.setColorUniform("color", color.copy(alpha = 1f).toArgb())
        rs.setFloatUniform("angle", angleDegrees * (PI / 180.0).toFloat())
        rs.setFloatUniform("falloff", falloff)
        scope.drawOutline(
            outline = outline,
            brush = ShaderBrush(rs),
            alpha = (alpha * color.alpha).coerceIn(0f, 1f),
            style = stroke,
            blendMode = blendMode,
        )
    }
}

@Immutable
internal data class LiquidInnerShadow(
    val radius: Dp = 8.dp,
    val offset: DpOffset = DpOffset(0.dp, radius * 0.5f),
    val color: Color = Color.Black.copy(alpha = 0.18f),
    val alpha: Float = 1f,
)

internal fun Modifier.liquidInnerShadow(
    shape: Shape,
    shadow: () -> LiquidInnerShadow?,
): Modifier = if (isLiquidBlurSupported) this then LiquidInnerShadowElement(shape, shadow) else this

private class LiquidInnerShadowElement(
    val shape: Shape,
    val shadow: () -> LiquidInnerShadow?,
) : ModifierNodeElement<LiquidInnerShadowNode>() {
    override fun create() = LiquidInnerShadowNode(shape, shadow)

    override fun update(node: LiquidInnerShadowNode) {
        node.shape = shape
        node.shadow = shadow
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "liquidInnerShadow"
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is LiquidInnerShadowElement && shape == other.shape && shadow == other.shadow)

    override fun hashCode(): Int = 31 * shape.hashCode() + shadow.hashCode()
}

private val InnerShadowClearPaint = Paint().apply { blendMode = BlendMode.Clear }

private class LiquidInnerShadowNode(
    var shape: Shape,
    var shadow: () -> LiquidInnerShadow?,
) : DrawModifierNode, Modifier.Node() {

    private var shadowLayer: GraphicsLayer? = null
    private val paint = Paint()
    private val clipPath = Path()
    private var prevRadius = Float.NaN

    override fun ContentDrawScope.draw() {
        drawContent()
        val s = shadow() ?: return
        if (s.alpha <= 0.005f) return
        val w = size.width.toInt()
        val h = size.height.toInt()
        if (w <= 0 || h <= 0) return
        val layer = shadowLayer ?: return
        val radius = s.radius.toPx()
        if (radius <= 0.5f) return

        val ox = s.offset.x.toPx()
        val oy = s.offset.y.toPx()
        val outline = shape.createOutline(size, layoutDirection, this)
        clipPath.reset()
        when (outline) {
            is Outline.Rectangle -> clipPath.addRect(outline.rect)
            is Outline.Rounded -> clipPath.addRoundRect(outline.roundRect)
            is Outline.Generic -> clipPath.addPath(outline.path)
        }

        paint.color = s.color
        layer.alpha = s.alpha.coerceIn(0f, 1f)
        if (prevRadius != radius && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            layer.renderEffect = AndroidRenderEffect
                .createBlurEffect(radius, radius, Shader.TileMode.DECAL)
                .asComposeRenderEffect()
            prevRadius = radius
        }

        layer.record(IntSize(w, h)) {
            val canvas = drawContext.canvas
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawPath(clipPath, paint)
            canvas.translate(ox, oy)
            canvas.drawPath(clipPath, InnerShadowClearPaint)
            canvas.translate(-ox, -oy)
            canvas.restore()
        }

        val canvas = drawContext.canvas
        canvas.save()
        canvas.clipPath(clipPath)
        drawLayer(layer)
        canvas.restore()
    }

    override fun onAttach() {
        shadowLayer = requireGraphicsContext().createGraphicsLayer().apply {
            compositingStrategy = CompositingStrategy.Offscreen
        }
    }

    override fun onDetach() {
        shadowLayer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        shadowLayer = null
    }
}

private const val ROUNDED_RECT_SDF_AGSL = """
float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        return coord.y <= 0.0 ? radii.y : radii.z;
    } else {
        return coord.y <= 0.0 ? radii.x : radii.w;
    }
}

float2 safeSign(float2 v) {
    return float2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0);
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float2 s = safeSign(coord);
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        float2 pos = max(cornerCoord, 0.0);
        float len = length(pos);
        return len > 0.0001 ? s * (pos / len) : s * float2(0.7071, 0.7071);
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return s * float2(gradX, 1.0 - gradX);
    }
}
"""

private const val ROUNDED_RECT_REFRACTION_AGSL = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;

$ROUNDED_RECT_SDF_AGSL

float circleMap(float x) {
    float c = clamp(x, 0.0, 1.0);
    return 1.0 - sqrt(max(0.0, 1.0 - c * c));
}

half4 main(float2 coord) {
    float2 halfSize = max(size * 0.5, float2(0.5));
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - (-sd) / max(refractionHeight, 0.001)) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float cLen = length(centeredCoord);
    float2 centerDir = cLen > 0.0001 ? (centeredCoord / cLen) : float2(0.0);
    float2 rawGrad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * centerDir;
    float gLen = length(rawGrad);
    float2 grad = gLen > 0.0001 ? (rawGrad / gLen) : float2(0.0, -1.0);

    return content.eval(coord + d * grad);
}
"""

private const val ROUNDED_RECT_REFRACTION_DISPERSION_AGSL = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;

$ROUNDED_RECT_SDF_AGSL

float circleMap(float x) {
    float c = clamp(x, 0.0, 1.0);
    return 1.0 - sqrt(max(0.0, 1.0 - c * c));
}

half4 main(float2 coord) {
    float2 halfSize = max(size * 0.5, float2(0.5));
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - (-sd) / max(refractionHeight, 0.001)) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float cLen = length(centeredCoord);
    float2 centerDir = cLen > 0.0001 ? (centeredCoord / cLen) : float2(0.0);
    float2 rawGrad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * centerDir;
    float gLen = length(rawGrad);
    float2 grad = gLen > 0.0001 ? (rawGrad / gLen) : float2(0.0, -1.0);

    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / max(halfSize.x * halfSize.y, 1.0));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);

    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;

    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;

    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;

    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;

    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;

    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;

    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;

    return color;
}
"""

private const val SPECULAR_RIM_AGSL = """
uniform float2 size;
uniform float4 cornerRadii;
layout(color) uniform half4 color;
uniform float angle;
uniform float falloff;

$ROUNDED_RECT_SDF_AGSL

half4 main(float2 coord) {
    float2 halfSize = max(size * 0.5, float2(0.5));
    float2 centeredCoord = coord - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);

    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
    float2 normal = float2(cos(angle), sin(angle));
    float d = dot(grad, normal);
    float intensity = pow(clamp(abs(d), 0.0, 1.0), falloff);
    return color * intensity;
}
"""
