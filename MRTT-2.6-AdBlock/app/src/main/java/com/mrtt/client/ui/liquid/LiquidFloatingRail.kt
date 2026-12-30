// SPDX-License-Identifier: GPL-3.0-only
// Vertical variant of LiquidFloatingBottomBar (see it for the original sources and licences).
package com.mrtt.client.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val RAIL_PANEL_WIDTH = 72.dp

private fun lerp(start: Float, stop: Float, fraction: Float): Float = start + (stop - start) * fraction

/**
 * Меню сбоку из того же стекла, что и нижнее: капля ездит за пальцем вверх и вниз.
 * [cell] — высота одного раздела; все разделы видны сразу, без прокрутки.
 */
@Composable
internal fun LiquidFloatingRail(
    selectedIndex: Int,
    tabsCount: Int,
    cell: Dp,
    backdrop: LiquidBackdrop,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onHoverTabChanged: ((Int) -> Unit)? = null,
    content: @Composable ColumnScope.(activateTab: (Int) -> Unit) -> Unit,
) {
    if (tabsCount <= 0) return

    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.luminance() < 0.5f
    val blurEnabled = isLiquidBlurSupported
    val panelShape = RoundedCornerShape(26.dp)
    val pillShape = RoundedCornerShape(22.dp)

    val accentColor = colors.primary
    val unselectedColor = colors.onSurfaceVariant
    val containerColor = if (blurEnabled) {
        if (isDark) colors.surface.copy(alpha = 0.56f) else Color.White.copy(alpha = 0.68f)
    } else {
        if (isDark) colors.surface.copy(alpha = 0.92f) else Color.White.copy(alpha = 0.92f)
    }

    val tabsBackdrop = rememberLayerLiquidBackdrop()
    val combinedBackdrop = rememberCombinedLiquidBackdrop(backdrop, tabsBackdrop)
    val baseRim = rememberLiquidRimRenderer()
    val pillRim = rememberLiquidRimRenderer()

    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val edgePx = with(density) { 4.dp.toPx() }
    val rubberBandPx = with(density) { 4.dp.toPx() }
    var totalHeightPx by remember { mutableFloatStateOf(0f) }
    var tabHeightPx by remember { mutableFloatStateOf(0f) }

    val clampedSelected = selectedIndex.coerceIn(0, tabsCount - 1)
    var currentIndex by remember(tabsCount) { mutableIntStateOf(clampedSelected) }
    var lastHoveredIndex by remember(tabsCount) { mutableIntStateOf(clampedSelected) }
    var dragValue by remember(tabsCount) { mutableFloatStateOf(clampedSelected.toFloat()) }
    val onSelectedUpdated by rememberUpdatedState(onSelected)
    val onHoverUpdated by rememberUpdatedState(onHoverTabChanged)

    val offsetAnimation = remember { Animatable(0f) }
    val panelOffset by remember(rubberBandPx) {
        derivedStateOf { liquidRubberBandOffset(offsetAnimation.value, totalHeightPx, rubberBandPx) }
    }

    val dampedDrag = remember(scope, tabsCount, density) {
        DampedDragAnimation(
            animationScope = scope,
            initialValue = clampedSelected.toFloat(),
            valueRange = 0f..(tabsCount - 1).toFloat(),
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.24f,
            canStartDrag = { size, _ -> size.width > 0 && size.height > 0 },
            onDragStarted = { size, position ->
                val w = if (totalHeightPx > 0f) totalHeightPx else size.height.toFloat()
                if (w > 0f && totalHeightPx != w) {
                    totalHeightPx = w
                    tabHeightPx = ((w - edgePx * 2f) / tabsCount).coerceAtLeast(0f)
                }
                val idx = liquidTabIndexAtX(position.y, w, edgePx, tabsCount, isLtr = true)
                dragValue = idx.toFloat()
                if (idx != lastHoveredIndex) {
                    lastHoveredIndex = idx
                    onHoverUpdated?.invoke(idx)
                }
                updateValue(dragValue)
            },
            onDragStopped = {
                val targetIndex = dragValue.roundToInt().coerceIn(0, tabsCount - 1)
                dragValue = targetIndex.toFloat()
                lastHoveredIndex = targetIndex
                if (currentIndex != targetIndex) {
                    currentIndex = targetIndex
                    onSelectedUpdated(targetIndex)
                }
                updateValue(dragValue)
                scope.launch {
                    offsetAnimation.animateTo(0f, spring(dampingRatio = 1f, stiffness = 320f, visibilityThreshold = 0.5f))
                }
            },
            onDragCancelled = {
                dragValue = currentIndex.toFloat()
                lastHoveredIndex = currentIndex
                updateValue(dragValue)
                scope.launch {
                    offsetAnimation.animateTo(0f, spring(dampingRatio = 1f, stiffness = 320f, visibilityThreshold = 0.5f))
                }
            },
            onDrag = { size, dragAmount ->
                val w = if (totalHeightPx > 0f) totalHeightPx else size.height.toFloat()
                val tw = if (tabHeightPx > 0f) tabHeightPx else ((w - edgePx * 2f) / tabsCount).coerceAtLeast(0f)
                if (tw > 0f && dragAmount.y != 0f) {
                    dragValue = (dragValue + dragAmount.y / tw).coerceIn(0f, (tabsCount - 1).toFloat())
                    val hovered = dragValue.roundToInt().coerceIn(0, tabsCount - 1)
                    if (hovered != lastHoveredIndex) {
                        lastHoveredIndex = hovered
                        onHoverUpdated?.invoke(hovered)
                    }
                    updateValue(dragValue)
                    scope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.y)
                    }
                }
            },
        )
    }

    LaunchedEffect(clampedSelected) {
        if (currentIndex != clampedSelected) {
            currentIndex = clampedSelected
            lastHoveredIndex = clampedSelected
            dragValue = clampedSelected.toFloat()
            dampedDrag.animateToValue(clampedSelected.toFloat())
        }
    }

    fun activateTab(index: Int) {
        if (index !in 0 until tabsCount) return
        lastHoveredIndex = index
        dragValue = index.toFloat()
        if (currentIndex != index) {
            currentIndex = index
            onHoverUpdated?.invoke(index)
            onSelectedUpdated(index)
        }
        dampedDrag.animateToValue(index.toFloat())
    }

    val interactiveHighlight = remember(scope, isDark, dampedDrag) {
        LiquidInteractiveHighlight(
            animationScope = scope,
            tint = if (isDark) Color.White else colors.primary,
            position = { size, _ ->
                Offset(size.width * 0.5f, (dampedDrag.value + 0.5f) * tabHeightPx + edgePx)
            },
        )
    }

    val panelHeight = cell * tabsCount + 8.dp
    val baseRimColor = if (isDark) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.88f)
    val baseSubtleStroke = if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.09f)

    val baseShadowPx = with(density) { (if (isDark) 12.dp else 10.dp).toPx() }
    val pillShadowMaxPx = with(density) { (if (isDark) 10.dp else 8.dp).toPx() }

    Box(
        modifier = modifier
            .width(RAIL_PANEL_WIDTH)
            // Жёстко ограничиваем высоту контейнера, чтобы перехват касаний не выходил за пределы панели.
            // Обработчики жестов вешаем на неподвижный внешний Box, чтобы rubber-band и масштаб не сдвигали координаты пальца.
            .height(panelHeight)
            .onGloballyPositioned { coords ->
                val w = coords.size.height.toFloat()
                if (w > 0f) {
                    val nextTab = ((w - edgePx * 2f) / tabsCount).coerceAtLeast(0f)
                    if (w != totalHeightPx) totalHeightPx = w
                    if (nextTab != tabHeightPx) tabHeightPx = nextTab
                }
            }
            .then(interactiveHighlight.gestureModifier)
            .then(dampedDrag.modifier)
            // Поглощаем нажатия и свайпы в фазе Main строго в пределах панели, чтобы они не проваливались в контент снизу.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        event.changes.forEach { it.consume() }
                        if (event.changes.none { it.pressed }) break
                    }
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        // 1. Базовая стеклянная капсула панели и невыбранные вкладки.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(panelHeight)
                .selectableGroup()
                .graphicsLayer { translationY = panelOffset }
                .then(
                    if (blurEnabled) {
                        Modifier.drawLiquidBackdrop(
                            backdrop = backdrop,
                            shape = panelShape,
                            effects = {
                                paddingPx = maxOf(paddingPx, 32.dp.toPx())
                                vibrancy(1.5f)
                                blur(8.dp.toPx())
                                lens(
                                    refractionHeight = 20.dp.toPx(),
                                    refractionAmount = 18.dp.toPx(),
                                )
                            },
                            layerTransform = {
                                val w = totalHeightPx.coerceAtLeast(1f)
                                val s = lerp(1f, 1f + with(density) { 10.dp.toPx() } / w, dampedDrag.pressProgress)
                                scaleX = s
                                scaleY = s
                            },
                            shadowElevationPx = { baseShadowPx },
                            ambientShadowColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.14f),
                            spotShadowColor = Color.Black.copy(alpha = if (isDark) 0.55f else 0.18f),
                            onDrawSurface = {
                                @Suppress("UNUSED_VARIABLE")
                                val track = panelOffset
                                drawRect(containerColor)
                            },
                            onDrawFront = {
                                baseRim.draw(
                                    scope = this,
                                    shape = panelShape,
                                    color = baseSubtleStroke,
                                    angleDegrees = -45f,
                                    falloff = 0.2f,
                                    strokeWidth = 0.75.dp,
                                    blendMode = BlendMode.SrcOver,
                                )
                                baseRim.draw(
                                    scope = this,
                                    shape = panelShape,
                                    color = baseRimColor,
                                    angleDegrees = 45f,
                                    falloff = 1.3f,
                                    strokeWidth = 1.dp,
                                    blendMode = if (isDark) BlendMode.Plus else BlendMode.SrcOver,
                                )
                            },
                        )
                    } else {
                        Modifier
                            .shadow(
                                elevation = if (isDark) 12.dp else 10.dp,
                                shape = panelShape,
                                clip = false,
                                ambientColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.14f),
                                spotColor = Color.Black.copy(alpha = if (isDark) 0.55f else 0.18f),
                            )
                            .background(containerColor, panelShape)
                            .mrttGlass(panelShape)
                    }
                )
                .then(interactiveHighlight.modifier)
                .padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CompositionLocalProvider(
                LocalContentColor provides unselectedColor,
                LocalLiquidTabActive provides false,
                LocalLiquidTabScale provides { 1f },
            ) {
                content(::activateTab)
            }
        }

        // 2. Offscreen-слой с акцентными иконками/подписями той же геометрии — записывается в tabsBackdrop
        //    без вывода на экран (drawToScreen = false, без alpha(0f)), чтобы линза-капля преломляла и
        //    увеличивала активную иконку поверх капсулы без двоения.
        if (blurEnabled) {
            CompositionLocalProvider(
                LocalLiquidTabScale provides { lerp(1f, 1.18f, dampedDrag.pressProgress) },
                LocalLiquidTabActive provides true,
                LocalContentColor provides accentColor,
            ) {
                Column(
                    modifier = Modifier
                        .clearAndSetSemantics {}
                        .fillMaxWidth()
                        .height(panelHeight)
                        .graphicsLayer { translationY = panelOffset }
                        .layerLiquidBackdrop(tabsBackdrop, drawToScreen = false)
                        .drawLiquidBackdrop(
                            backdrop = backdrop,
                            shape = panelShape,
                            effects = {
                                paddingPx = maxOf(paddingPx, 32.dp.toPx())
                                vibrancy(1.5f)
                                blur(8.dp.toPx())
                                lens(
                                    refractionHeight = 20.dp.toPx(),
                                    refractionAmount = 18.dp.toPx(),
                                )
                            },
                            onDrawSurface = {
                                @Suppress("UNUSED_VARIABLE")
                                val track = panelOffset + dampedDrag.pressProgress
                                drawRect(containerColor)
                            },
                        )
                        .then(interactiveHighlight.modifier)
                        .padding(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    content = { content(::activateTab) },
                )
            }
        }

        // 3. Движущаяся стеклянная капля-индикатор: в покое — аккуратная матовая пилюля,
        //    при удержании/перетаскивании — увеличивается в линзу с преломлением, дисперсией и желейной физикой.
        if (tabHeightPx > 0f) {
            val pillWidth = RAIL_PANEL_WIDTH - 8.dp
            if (blurEnabled) {
                Box(
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .width(pillWidth)
                        .height(cell)
                        .graphicsLayer {
                            val offset = dampedDrag.value * tabHeightPx
                            translationY = offset + panelOffset
                        }
                        .drawLiquidBackdrop(
                            backdrop = combinedBackdrop,
                            shape = pillShape,
                            effects = {
                                val progress = dampedDrag.pressProgress
                                paddingPx = maxOf(paddingPx, 18.dp.toPx())
                                lens(
                                    refractionHeight = 10.dp.toPx() * progress,
                                    refractionAmount = 14.dp.toPx() * progress,
                                    depthEffect = true,
                                    chromaticAberration = 0.48f,
                                )
                            },
                            layerTransform = {
                                val v = (dampedDrag.velocity / 10f).coerceIn(-1f, 1f)
                                val stretch = (abs(v) * 0.16f).coerceIn(0f, 0.16f)
                                scaleX = dampedDrag.scaleX * (1f - stretch * 0.42f)
                                scaleY = dampedDrag.scaleY * (1f + stretch)
                            },
                            shadowElevationPx = { pillShadowMaxPx * dampedDrag.pressProgress },
                            ambientShadowColor = Color.Black.copy(alpha = if (isDark) 0.45f else 0.22f),
                            spotShadowColor = Color.Black.copy(alpha = if (isDark) 0.55f else 0.30f),
                            onDrawSurface = {
                                // Читаем смещение в фазе отрисовки, чтобы сэмпл подложки обновлялся на каждом кадре сдвига.
                                @Suppress("UNUSED_VARIABLE")
                                val track = dampedDrag.value + panelOffset
                                val progress = dampedDrag.pressProgress
                                val idleTint = if (isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.085f)
                                drawRect(color = idleTint, alpha = (1f - progress).coerceIn(0f, 1f))
                                val activeTint = if (isDark) Color.White.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.22f)
                                drawRect(color = activeTint, alpha = progress.coerceIn(0f, 1f))
                            },
                            onDrawFront = {
                                val progress = dampedDrag.pressProgress
                                val angleShift = (dampedDrag.velocity * 10f).coerceIn(-35f, 35f)
                                if (!isDark) {
                                    pillRim.draw(
                                        scope = this,
                                        shape = pillShape,
                                        color = Color.Black.copy(alpha = lerp(0.08f, 0.12f, progress)),
                                        angleDegrees = -45f + angleShift,
                                        falloff = 0.35f,
                                        strokeWidth = 0.85.dp,
                                        blendMode = BlendMode.SrcOver,
                                    )
                                }
                                pillRim.draw(
                                    scope = this,
                                    shape = pillShape,
                                    color = Color.White.copy(alpha = if (isDark) lerp(0.32f, 0.78f, progress) else lerp(0.68f, 0.96f, progress)),
                                    angleDegrees = 45f + angleShift,
                                    falloff = 1.15f,
                                    strokeWidth = 1.15.dp,
                                    blendMode = if (isDark) BlendMode.Plus else BlendMode.SrcOver,
                                )
                            },
                        )
                        .liquidInnerShadow(pillShape) {
                            val progress = dampedDrag.pressProgress
                            if (progress <= 0.01f) null
                            else LiquidInnerShadow(
                                radius = 7.dp * progress,
                                offset = DpOffset(0.dp, 2.dp * progress),
                                color = Color.Black.copy(alpha = if (isDark) 0.26f else 0.14f),
                                alpha = progress,
                            )
                        },
                )
            } else {
                // Фолбэк для Android 9–10 (API 28–30): та же пружинная механика и плавная смена цвета по краю пилюли.
                val contentHeight = cell * tabsCount
                Box(
                    modifier = Modifier
                        .padding(vertical = 4.dp)
                        .graphicsLayer {
                            val offset = dampedDrag.value * tabHeightPx
                            translationY = offset + panelOffset
                            val v = (dampedDrag.velocity / 10f).coerceIn(-1f, 1f)
                            val stretch = (abs(v) * 0.12f).coerceIn(0f, 0.12f)
                            scaleX = dampedDrag.scaleX * (1f - stretch * 0.42f)
                            scaleY = dampedDrag.scaleY * (1f + stretch)
                        }
                        .clip(pillShape)
                        .background(if (isDark) Color.White.copy(alpha = 0.14f) else colors.primary.copy(alpha = 0.12f), pillShape)
                        .mrttGlass(pillShape, selected = true)
                        .width(pillWidth)
                        .height(cell),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    CompositionLocalProvider(
                        LocalContentColor provides accentColor,
                        LocalLiquidTabActive provides true,
                        LocalLiquidTabScale provides { lerp(1f, 1.08f, dampedDrag.pressProgress) },
                    ) {
                        Column(
                            modifier = Modifier
                                .clearAndSetSemantics {}
                                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                                .requiredHeight(contentHeight)
                                .width(pillWidth)
                                .graphicsLayer { translationY = -dampedDrag.value * tabHeightPx },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            content = { content(::activateTab) },
                        )
                    }
                }
            }
        }
    }
}
