package com.mrtt.client.ui

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.flow.catch

/** Сгиб, который делит окно: в пикселях окна. */
internal data class WindowFold(val vertical: Boolean, val start: Int, val end: Int)

internal val LocalWindowFold = compositionLocalOf<WindowFold?> { null }

/**
 * Раскладка по размеру окна, а не по модели: так подходят и половина экрана,
 * и плавающее окно, и складные телефоны.
 */
internal data class AppWindowLayout(val width: Int, val height: Int) {
    /** Внешний экранчик раскладушки или совсем маленькое окно. */
    val tiny = height < 400 && width < 420
    val short = height < 480
    /** Меню сбоку: на низком и на широком экране. */
    val rail = !tiny && (width >= 600 || (short && width > height))
    /** Список слева, открытое справа. */
    val twoPanes = width >= 840 && !short
    /** Ещё и состояние подключения в третьей колонке. */
    val threePanes = width >= 1200 && !short

    companion object {
        val RAIL_WIDTH = 84.dp
        /** Шире строки читать неудобно. */
        val MAX_CONTENT = 760.dp
    }
}

@Composable
internal fun rememberAppWindowLayout(): AppWindowLayout {
    val screen = LocalConfiguration.current
    return remember(screen.screenWidthDp, screen.screenHeightDp) { AppWindowLayout(screen.screenWidthDp, screen.screenHeightDp) }
}

/** Сгиб полусогнутого телефона или шарнир между экранами. У ровного раскрытого экрана его нет. */
@Composable
internal fun rememberWindowFold(): WindowFold? {
    val activity = LocalContext.current as? Activity ?: return null
    val fold by produceState<WindowFold?>(null, activity) {
        runCatching { WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity) }.getOrNull()
            ?.catch { }
            ?.collect { info ->
                value = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull { it.isSeparating }?.let {
                    val vertical = it.orientation == FoldingFeature.Orientation.VERTICAL
                    if (vertical) WindowFold(true, it.bounds.left, it.bounds.right) else WindowFold(false, it.bounds.top, it.bounds.bottom)
                }
            }
    }
    return fold
}

/** Две части по разные стороны сгиба; на самом сгибе ничего нет. */
@Composable
internal fun FoldSplit(fold: WindowFold, modifier: Modifier = Modifier, first: @Composable () -> Unit, second: @Composable () -> Unit,
    /** Клавиатура закрыла нижнюю половину: отдать место второй части. */
    hideFirst: Boolean = false) {
    val density = LocalDensity.current
    var origin by remember { mutableStateOf<Offset?>(null) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        val at = origin ?: return@Box
        val gap = 8.dp
        if (fold.vertical) Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(with(density) { (fold.start - at.x).toDp() - gap }.coerceAtLeast(1.dp)).fillMaxHeight()) { first() }
            Spacer(Modifier.width(with(density) { (fold.end - fold.start).toDp() } + gap * 2))
            Box(Modifier.weight(1f).fillMaxHeight()) { second() }
        } else Column(Modifier.fillMaxSize()) {
            Box(Modifier.height(if (hideFirst) 0.dp else with(density) { (fold.start - at.y).toDp() - gap }.coerceAtLeast(1.dp)).fillMaxWidth()) {
                if (!hideFirst) first()
            }
            Spacer(Modifier.height(if (hideFirst) 0.dp else with(density) { (fold.end - fold.start).toDp() } + gap * 2))
            Box(Modifier.weight(1f).fillMaxWidth()) { second() }
        }
    }
}

/** Содержимое не растягивается на весь планшет. */
@Composable
internal fun ReadableWidth(max: Dp = AppWindowLayout.MAX_CONTENT, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = ((maxWidth - max) / 2).coerceAtLeast(0.dp)
        Box(Modifier.fillMaxSize().padding(horizontal = side)) { content() }
    }
}

internal data class RailItem(val label: String, val icon: ImageVector, val selected: Boolean, val badge: Int, val onClick: () -> Unit)

/** Меню сбоку. На низком экране подписи прячутся, а если не хватает и этого, меню прокручивается. */
@Composable
internal fun NavigationSideRail(items: List<RailItem>, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(26.dp)
    BoxWithConstraints(modifier.width(AppWindowLayout.RAIL_WIDTH).fillMaxHeight().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        val cell = ((maxHeight - 8.dp) / items.size.coerceAtLeast(1)).coerceIn(38.dp, 66.dp)
        // На низком экране строки чуть ниже, зато видны все разделы: спрятанный за прокруткой никто не найдёт.
        val labels = cell >= 54.dp
        Column(Modifier.width(72.dp).mrttGlass(shape).clip(shape).verticalScroll(rememberScrollState()).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            for (item in items) {
                val color = if (item.selected) colors.primary else colors.onSurfaceVariant
                Column(
                    Modifier.fillMaxWidth().height(cell).clip(RoundedCornerShape(20.dp))
                        .background(if (item.selected) colors.primary.copy(alpha = .14f) else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable(role = Role.Tab, onClickLabel = item.label, onClick = item.onClick)
                        .semantics(mergeDescendants = true) { selected = item.selected },
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box {
                        Icon(item.icon, if (labels) null else item.label, Modifier.size(22.dp), tint = color)
                        if (item.badge > 0) Box(Modifier.align(Alignment.TopEnd).size(8.dp)
                            .background(colors.error, androidx.compose.foundation.shape.CircleShape))
                    }
                    // Подпись не растёт вместе с крупным шрифтом телефона: иначе она не влезет в меню.
                    if (labels) Text(item.label, Modifier.padding(top = 3.dp), color = color, maxLines = 1, softWrap = false,
                        overflow = TextOverflow.Clip, textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = with(LocalDensity.current) { 10.dp.toSp() }, lineHeight = 13.sp),
                        fontWeight = if (item.selected) FontWeight.SemiBold else FontWeight.Medium)
                }
            }
        }
    }
}
