package com.mrtt.client

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.mrtt.client.ui.loadFlag
import com.mrtt.client.ui.rememberMotionAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import kotlin.math.max

/** Где на экране стоит кнопка: вокруг неё рисуется планета. */
internal object LookStage {
    val button = mutableStateOf<Rect?>(null)
}

/** Местное время. Обновляется в начале минуты, а перед Новым годом — каждую секунду. */
@Composable
internal fun rememberLocalTime(): LocalDateTime {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var now by remember { mutableStateOf(LocalDateTime.now()) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                now = LocalDateTime.now()
                val closing = now.monthValue == 12 && now.dayOfMonth == 31 && now.hour == 23 && now.minute == 59
                delay(if (closing) 1_000L - now.nano / 1_000_000 else 60_000L - now.second * 1_000L - now.nano / 1_000_000 + 20)
            }
        }
    }
    return now
}

/** Куда попадает снимок: center crop с увеличением и сдвигом; края экрана всегда закрыты. */
internal fun pictureRect(imageW: Float, imageH: Float, w: Float, h: Float, crop: PictureCrop): RectF {
    val scale = max(w / imageW, h / imageH) * crop.zoom
    val width = imageW * scale; val height = imageH * scale
    val left = (w / 2 - crop.x * width).coerceIn(w - width, 0f)
    val top = (h / 2 - crop.y * height).coerceIn(h - height, 0f)
    return RectF(left, top, left + width, top + height)
}

/** Своя картинка с диска, уже размытая. */
@Composable
internal fun rememberLookPicture(look: LookSettings): Bitmap? {
    val context = LocalContext.current
    val source by produceState<Bitmap?>(null, look.picture, look.pictureVersion) {
        value = if (look.picture) withContext(Dispatchers.IO) { runCatching { LookPicture.load(context) }.getOrNull() } else null
    }
    return rememberBlurred(source, look.pictureBlur)
}

@Composable
internal fun rememberBlurred(source: Bitmap?, strength: Float): Bitmap? {
    val blurred by produceState<Bitmap?>(null, source, strength) {
        value = source?.let { withContext(Dispatchers.Default) { runCatching { LookPicture.blur(it, strength) }.getOrDefault(it) } }
    }
    return blurred
}

/**
 * Фон снизу вверх: своя картинка или время суток, планета, праздник.
 * Кнопка и текст всегда рисуются над ним.
 */
@Composable
internal fun LookBackdrop(modifier: Modifier, look: LookSettings, holiday: Holiday?, picture: Bitmap?, showPlanet: Boolean,
    profile: ConnectionProfile? = null, drawHoliday: Boolean = true) {
    val background = MaterialTheme.colorScheme.background
    val day = background.luminance() > .5f
    val now = rememberLocalTime()
    val minute = now.hour * 60 + now.minute
    Box(modifier.background(background).clipToBounds()) {
        if (picture != null) {
            Box(Modifier.fillMaxSize().drawWithCache {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                val crop = if (size.width > size.height) look.wide else look.tall
                val target = pictureRect(picture.width.toFloat(), picture.height.toFloat(), size.width, size.height, crop)
                onDrawBehind {
                    drawContext.canvas.nativeCanvas.drawBitmap(picture, null, target, paint)
                    // Приглушаем цветом темы: на светлой текст тёмный, на тёмной светлый.
                    drawRect(background, alpha = look.pictureDim.coerceIn(0f, 1f))
                }
            })
        } else if (look.timeOfDay) {
            Box(Modifier.fillMaxSize().drawWithCache {
                val sky = SkyArt(size.width, size.height, 1.dp.toPx(), day)
                onDrawBehind { sky.draw(drawContext.canvas.nativeCanvas, minute) }
            })
        } else if (day) {
            Box(Modifier.fillMaxSize().drawWithCache {
                val colors = listOf(Color(0x1A46465A), Color.Transparent)
                val shades = if (size.width <= 0f) emptyList() else listOf(
                    Brush.radialGradient(colors, Offset(size.width * .92f, size.height * .10f), size.width * .85f),
                    Brush.radialGradient(colors, Offset(size.width * .02f, size.height * .48f), size.width * .80f),
                    Brush.radialGradient(colors, Offset(size.width * .80f, size.height * .95f), size.width * .90f),
                )
                onDrawBehind { shades.forEach { drawRect(it) } }
            })
        }
        if (showPlanet && look.planet && profile != null) PlanetLayer(profile, day)
        if (drawHoliday && holiday != null && look.holidayBackground) HolidayLayer(holiday, day, now)
    }
}

/**
 * Праздник отдельно от остального фона. Он движется всё время, а стеклянное меню размывает
 * всё, что под ним: пока снег входил в этот снимок, размытие пересчитывалось на каждый кадр.
 */
@Composable
internal fun HolidayBackdrop(modifier: Modifier, look: LookSettings, holiday: Holiday?) {
    if (holiday == null || !look.holidayBackground) return
    val day = MaterialTheme.colorScheme.background.luminance() > .5f
    Box(modifier.clipToBounds()) { HolidayLayer(holiday, day, rememberLocalTime()) }
}

private const val HOLIDAY_FRAME_PAUSE_MS = 42L

@Composable
private fun HolidayLayer(holiday: Holiday, day: Boolean, now: LocalDateTime) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val allowed = rememberMotionAllowed()
    var frame by remember { mutableLongStateOf(7_300L) }
    LaunchedEffect(lifecycle, allowed) {
        if (allowed) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // 20 кадров в секунду: украшения движутся медленно. Между кадрами экран не будим.
            while (isActive) {
                withFrameMillis { frame = it }
                delay(HOLIDAY_FRAME_PAUSE_MS)
            }
        }
    }
    val glow = eveningGlow(now)
    val midnight = holiday == Holiday.NEW_YEAR && now.monthValue == 1 && now.dayOfMonth == 1 && now.hour == 0 && now.minute < 10
    val countdown = if (holiday == Holiday.NEW_YEAR) newYearCountdown(now) else null
    val ink = MaterialTheme.colorScheme.primary
    // Свой слой: новый кадр не перерисовывает остальной экран.
    Box(Modifier.fillMaxSize().graphicsLayer { }.drawWithCache {
        val scene = if (size.minDimension < 1f) null else HolidayScene(context, holiday, size.width, size.height, 1.dp.toPx(), day)
        val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = size.minDimension * .5f
            isFakeBoldText = true
            color = android.graphics.Color.argb(90, (ink.red * 255).toInt(), (ink.green * 255).toInt(), (ink.blue * 255).toInt())
        }
        onDrawBehind {
            val canvas = drawContext.canvas.nativeCanvas
            scene?.draw(canvas, frame / 1000.0, glow, midnight)
            if (countdown != null) canvas.drawText(countdown.toString(), size.width / 2, size.height * .88f, number)
        }
    })
}

/** Как далеко продвинулось подключение: линия планеты показывает настоящий ход. */
internal fun connectionProgress(pipeline: ConnectionPipelineState, running: Boolean, connecting: Boolean): Float {
    if (running) return 1f
    if (!connecting) return 0f
    val steps = pipeline.stepsToShow()
    val done = steps.count { it in pipeline.completed }
    // До конца линия доходит, только когда VPN подключился.
    return (.06f + .86f * done / steps.size.coerceAtLeast(1)).coerceAtMost(.92f)
}

@Composable
private fun PlanetLayer(profile: ConnectionProfile, day: Boolean) {
    val context = LocalContext.current
    val saved by remember(context) { ProfileCountries.flow(context) }.collectAsStateWithLifecycle()
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val starting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val pipeline by TunnelManager.connectionPipeline.collectAsStateWithLifecycle()
    val countries = ProfileCountries.route(saved.orEmpty(), profile)
    val busy = starting || reconnecting
    val target = connectionProgress(pipeline, running && !reconnecting, busy)
    val allowed = rememberMotionAllowed()
    val way = remember { Animatable(0f) }
    val shown = remember { Animatable(0f) }
    LaunchedEffect(target, allowed) {
        if (!allowed || target < way.value) way.snapTo(target) else way.animateTo(target, tween(900))
    }
    LaunchedEffect(running || busy, allowed) {
        val goal = if (running || busy) 1f else 0f
        if (allowed) shown.animateTo(goal, tween(700)) else shown.snapTo(goal)
    }
    // Страна неизвестна — планеты нет.
    val globe by produceState<Globe?>(null, countries) {
        value = if (countries.isEmpty()) null else withContext(Dispatchers.IO) {
            runCatching { Globe.build(context, countries) }.getOrNull()
        }
    }
    val art = globe ?: return
    val ink = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize().drawWithCache {
        onDrawBehind {
            if (shown.value <= .01f) return@onDrawBehind
            val button = LookStage.button.value ?: return@onDrawBehind
            val radius = minOf(button.width * .74f, size.width * .47f, size.height * .47f)
            planet(art, button.center, radius, way.value, shown.value, ink, day)
        }
    })
}

private class Globe(val land: Path, val stops: List<GlobePoint>, val flags: List<ImageBitmap?>, val view: GlobeView) {
    companion object {
        fun build(context: android.content.Context, countries: List<String>): Globe? {
            val route = countries.mapNotNull { country -> WorldMap.center(context, country)?.let { country to it } }
            if (route.isEmpty()) return null
            val home = WorldMap.center(context, phoneCountry(context)) ?: return null
            val stops = listOf(home) + route.map { it.second }
            val view = GlobeView.over(stops)
            val land = Path()
            for (outline in WorldMap.land(context)) {
                if (outline.none { view.project(it).second }) continue
                outline.forEachIndexed { index, point ->
                    val at = view.clamped(point)
                    if (index == 0) land.moveTo(at.x, at.y) else land.lineTo(at.x, at.y)
                }
                land.close()
            }
            return Globe(land, stops, route.map { loadFlag(context, it.first) }, view)
        }
    }
}

private fun DrawScope.planet(globe: Globe, center: Offset, radius: Float, way: Float, alpha: Float, ink: Color, day: Boolean) {
    val sea = if (day) Color(0xFF7FB2E5) else Color(0xFF3B6FB5)
    drawCircle(Brush.radialGradient(listOf(sea.copy(alpha = .10f), sea.copy(alpha = .26f)), center, radius), radius, center, alpha)
    drawCircle(ink, radius, center, .28f * alpha, Stroke(1.dp.toPx()))
    val canvas = drawContext.canvas
    canvas.save()
    canvas.translate(center.x, center.y)
    canvas.scale(radius, radius)
    drawPath(globe.land, ink, .17f * alpha)
    canvas.restore()

    // Линия через все страны; у каждого отрезка своя доля пути.
    val parts = globe.stops.size - 1
    val steps = 36
    val line = Path()
    var tip: Offset? = null
    var started = false
    for (i in 0..(parts * steps)) {
        val at = i.toFloat() / (parts * steps)
        if (at > way) break
        val part = (i / steps).coerceAtMost(parts - 1)
        val local = (i - part * steps).toDouble() / steps
        val (point, front) = globe.view.project(arcPoint(globe.stops[part], globe.stops[part + 1], local))
        // Линия летит над поверхностью: в середине отрезка чуть выше.
        val lift = 1f + .10f * (4 * local * (1 - local)).toFloat()
        val spot = center + Offset(point.x * lift, point.y * lift) * radius
        if (!front) { started = false; continue }
        if (started) line.lineTo(spot.x, spot.y) else line.moveTo(spot.x, spot.y)
        started = true
        tip = spot
    }
    drawPath(line, ink, .22f * alpha, Stroke(6.dp.toPx(), cap = StrokeCap.Round))
    drawPath(line, ink, .95f * alpha, Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    fun spot(point: GlobePoint): Offset? = globe.view.project(point).takeIf { it.second }?.let { center + it.first * radius }
    spot(globe.stops.first())?.let { drawCircle(ink, 3.5.dp.toPx(), it, alpha) }
    if (way < 1f) tip?.let {
        drawCircle(ink, 7.dp.toPx(), it, .25f * alpha)
        drawCircle(ink, 3.dp.toPx(), it, alpha)
    }
    globe.flags.forEachIndexed { index, flag ->
        // Флаг загорается, когда линия дошла до страны.
        if (way + .001f < (index + 1f) / parts) return@forEachIndexed
        val at = spot(globe.stops[index + 1]) ?: return@forEachIndexed
        drawCircle(ink, 11.dp.toPx(), at, .22f * alpha)
        if (flag == null) { drawCircle(ink, 4.dp.toPx(), at, alpha); return@forEachIndexed }
        val width = 24.dp.toPx(); val height = 18.dp.toPx()
        drawCircle(ink, 2.5.dp.toPx(), at, alpha)
        drawImage(flag, dstOffset = IntOffset((at.x - width / 2).toInt(), (at.y - height - 5.dp.toPx()).toInt()),
            dstSize = IntSize(width.toInt(), height.toInt()), alpha = alpha)
    }
}
