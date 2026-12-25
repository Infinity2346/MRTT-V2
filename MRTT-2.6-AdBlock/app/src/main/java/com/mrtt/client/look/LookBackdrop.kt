package com.mrtt.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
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
import com.mrtt.client.ui.slowFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sin
import kotlin.math.sqrt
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

/**
 * Держит последнее готовое значение, пока грузится новое. Без этого фон успевал
 * пропасть и появиться снова: картинка приходит `null`, пока её читают с диска.
 */
@Composable
private fun <T : Any> rememberSteady(enabled: Boolean, vararg keys: Any?, load: suspend () -> T?): T? {
    val steady = remember { mutableStateOf<T?>(null) }
    LaunchedEffect(enabled, *keys) {
        if (!enabled) {
            steady.value = null
            return@LaunchedEffect
        }
        load()?.let { steady.value = it }
    }
    return steady.value
}

/** Своя картинка с диска, уже размытая. */
@Composable
internal fun rememberLookPicture(look: LookSettings): Bitmap? {
    val context = LocalContext.current
    val source = rememberSteady(look.picture, look.picture, look.pictureVersion) {
        withContext(Dispatchers.IO) { runCatching { LookPicture.load(context) }.getOrNull() }
    }
    return rememberBlurred(source, look.pictureBlur)
}

@Composable
internal fun rememberBlurred(source: Bitmap?, strength: Float): Bitmap? =
    rememberSteady(source != null, source, strength) {
        withContext(Dispatchers.Default) { source?.let { runCatching { LookPicture.blur(it, strength) }.getOrDefault(it) } }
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

@Composable
private fun HolidayLayer(holiday: Holiday, day: Boolean, now: LocalDateTime) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val allowed = rememberMotionAllowed()
    var frame by remember { mutableLongStateOf(7_300L) }
    LaunchedEffect(lifecycle, allowed) {
        if (allowed) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) slowFrame { frame = it }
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
    // Моё место: разрешение спрашиваем один раз, дальше берём готовую точку у системы.
    val fix by MyPlace.flow().collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scope.launch(Dispatchers.IO) { MyPlace.load(context) }
    }
    LaunchedEffect(Unit) {
        if (MyPlace.granted(context)) withContext(Dispatchers.IO) { MyPlace.load(context) }
        else if (MyPlace.shouldAsk(context)) ask.launch(android.Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    // Пока новый глобус не готов, остаётся прежний: иначе шар мигает при смене профиля.
    val globe = rememberSteady(countries.isNotEmpty(), countries, profile.id, profile.name, profile.peer, fix) {
        withContext(Dispatchers.IO) {
            runCatching { Globe.build(context, profile, countries, fix ?: HomePlace.of(context)) }.getOrNull()
        }
    }
    val art = globe ?: return
    val ink = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize().drawWithCache {
        onDrawBehind {
            if (shown.value <= .01f) return@onDrawBehind
            val button = LookStage.button.value ?: return@onDrawBehind
            val radius = minOf(button.width * .74f, size.width * .47f, size.height * .47f)
            val view = GlobeView((art.lat + LookSpin.pitch).coerceIn(-85.0, 85.0), art.lon + LookSpin.yaw)
            planet(art, view, button, radius, way.value, shown.value, ink, day)
        }
    })
}

/** Сколько градусов поворота на пиксель сдвига пальцем. */
private const val SpinDegrees = .30f

/** Поворот шара, общий для рисунка и для слоя, который ловит палец. */
internal object LookSpin {
    var yaw by mutableFloatStateOf(0f)
    var pitch by mutableFloatStateOf(0f)

    fun turn(dx: Float, dy: Float) {
        yaw -= dx * SpinDegrees
        pitch = (pitch + dy * SpinDegrees).coerceIn(-60f, 60f)
    }
}

/**
 * Вертит шар пальцем. Вешается на главный экран целиком: касание без движения
 * остаётся нажатием (кнопка подключения, карточки), прокрутка списка тоже работает —
 * она забирает жест раньше, и поворот тогда не начинается.
 */
@Composable
internal fun Modifier.globeSpin(): Modifier {
    val allowed = rememberMotionAllowed()
    val scope = rememberCoroutineScope()
    val spinner = remember { Spinner() }
    return this.pointerInput(allowed) {
        detectDragGestures(
            onDragStart = { spinner.cancel() },
            onDragEnd = { if (allowed) spinner.fling(scope) { dx, dy -> LookSpin.turn(dx, dy) } },
            onDragCancel = { spinner.cancel() },
        ) { change, drag ->
            change.consume()
            spinner.track(drag, change.uptimeMillis)
            LookSpin.turn(drag.x, drag.y)
        }
    }
}

/** Инерция: после броска шар доезжает и останавливается. */
private class Spinner {
    private var vx = 0f
    private var vy = 0f
    private var last = 0L
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
        vx = 0f; vy = 0f; last = 0L
    }

    fun track(delta: Offset, at: Long) {
        val dt = if (last == 0L) 16f else (at - last).coerceIn(4L, 80L).toFloat()
        last = at
        vx = vx * .5f + delta.x / dt * .5f
        vy = vy * .5f + delta.y / dt * .5f
    }

    fun fling(scope: CoroutineScope, move: (Float, Float) -> Unit) {
        if (abs(vx) < .05f && abs(vy) < .05f) return
        val fromX = vx
        val fromY = vy
        job = scope.launch {
            var x = fromX
            var y = fromY
            while (isActive && (abs(x) > .05f || abs(y) > .05f)) {
                move(x * 16f, y * 16f)
                x *= .90f; y *= .90f
                delay(16)
            }
        }
    }
}

/** Контур материка и его «шапка»: по ней видно, попадает ли он в кадр. */
private class Outline(val points: List<GlobePoint>, val center: GlobePoint, val sinCap: Float)

private class Globe(
    val outlines: List<Outline>,
    val regions: List<Outline>,
    val countries: List<Outline>,
    val grid: List<List<GlobePoint>>,
    val home: Place,
    val stops: List<Place>,
    val flags: List<ImageBitmap?>,
    val lat: Double,
    val lon: Double,
) {
    companion object {
        fun build(context: Context, profile: ConnectionProfile, countries: List<String>, place: Place?): Globe? {
            val home = place ?: return null
            val stops = routePlaces(context, countries, profile.name + " " + profile.peer)
            if (stops.isEmpty()) return null
            val (lat, lon) = viewLatLon(listOf(home.point) + stops.map { it.point })
            return Globe(
                outlines(context),
                caps(WorldMap.lines(context, "world/borders_region.txt")),
                caps(WorldMap.lines(context, "world/borders_country.txt")),
                graticule(),
                home, stops, stops.map { loadFlag(context, it.country) }, lat, lon,
            )
        }

        /** Сетка меридианов и параллелей: считается один раз, при повороте только проекция. */
        private fun graticule(): List<List<GlobePoint>> {
            val lines = ArrayList<List<GlobePoint>>()
            var lon = -180
            while (lon < 180) {
                lines += (0..60).map { GlobePoint.at(-90.0 + it * 3.0, lon.toDouble()) }
                lon += 30
            }
            var lat = -60
            while (lat <= 60) {
                lines += (0..120).map { GlobePoint.at(lat.toDouble(), -180.0 + it * 3.0) }
                lat += 30
            }
            return lines
        }

        /** Контуры материков считаем один раз: при повороте остаётся только проекция. */
        private fun outlines(context: Context): List<Outline> = caps(WorldMap.land(context))

        /** Для каждой линии — её середина и угловой размер: по ним линия отсекается за кадром. */
        private fun caps(lines: List<Array<GlobePoint>>): List<Outline> = lines.map { points ->
            val x = points.sumOf { it.x }; val y = points.sumOf { it.y }; val z = points.sumOf { it.z }
            val length = sqrt(x * x + y * y + z * z).coerceAtLeast(1e-6)
            val center = GlobePoint(x / length, y / length, z / length)
            var cap = 0.0
            for (point in points) {
                val angle = acos(point.dot(center).coerceIn(-1.0, 1.0))
                if (angle > cap) cap = angle
            }
            Outline(points.toList(), center, sin(cap).toFloat().coerceIn(0f, 1f))
        }
    }
}

private fun DrawScope.planet(globe: Globe, view: GlobeView, button: Rect, radius: Float, way: Float, alpha: Float, ink: Color, day: Boolean) {
    val center = button.center
    val sea = if (day) Color(0xFF7FB2E5) else Color(0xFF2F5C9B)
    val deep = if (day) Color(0xFF16243A) else Color(0xFF04080F)
    val light = center + Offset(-radius * .34f, -radius * .38f)

    // Атмосфера: тонкое кольцо вокруг шара — дешевле градиента на весь экран.
    drawCircle(ink, radius + 6.dp.toPx(), center, .10f * alpha, Stroke(9.dp.toPx()))
    // Тело шара: тёмная основа и свет сверху слева; к краю темнеет сама.
    drawCircle(deep.copy(alpha = .52f * alpha), radius, center)
    drawCircle(
        Brush.radialGradient(listOf(sea.copy(alpha = .42f * alpha), sea.copy(alpha = .18f * alpha), Color.Transparent), light, radius * 1.55f),
        radius, center,
    )
    drawCircle(ink, radius, center, .22f * alpha, Stroke(1.dp.toPx()))

    // Сетка и берега рисуются линиями: заливка полигонов давала «ленты» через шар,
    // когда точки уходили за горизонт или пересекали 180-й меридиан.
    val dir = view.direction()
    val ball = Path().apply { addOval(Rect(center, radius)) }

    // Отрезок обрывается, если точка ушла за горизонт или скачок по экрану слишком велик.
    fun trace(target: Path, points: List<GlobePoint>, breakAt: Float) {
        var pen = false
        var last: Offset? = null
        for (point in points) {
            val (at, front) = view.project(point)
            if (!front) { pen = false; last = null; continue }
            val spot = center + at * radius
            if (pen && last != null && (spot - last).getDistance() > breakAt) pen = false
            if (pen) target.lineTo(spot.x, spot.y) else target.moveTo(spot.x, spot.y)
            pen = true
            last = spot
        }
    }

    clipPath(ball) {
        // Сетка: меридианы через 30° и параллели через 30°.
        val grid = Path()
        for (line in globe.grid) trace(grid, line, radius * .5f)
        drawPath(grid, ink, .10f * alpha, Stroke(1.dp.toPx()))

        // Границы областей — еле заметно, стран — чуть виднее.
        val regions = Path()
        for (line in globe.regions) {
            if (line.center.dot(dir) < -line.sinCap) continue
            trace(regions, line.points, radius * .6f)
        }
        drawPath(regions, ink, .13f * alpha, Stroke(1.dp.toPx()))

        val countries = Path()
        for (line in globe.countries) {
            if (line.center.dot(dir) < -line.sinCap) continue
            trace(countries, line.points, radius * .6f)
        }
        drawPath(countries, ink, .26f * alpha, Stroke(1.dp.toPx()))

        // Берега: только видимая половина, без заливки и без длинных хорд.
        val coast = Path()
        for (outline in globe.outlines) {
            if (outline.center.dot(dir) < -outline.sinCap) continue
            trace(coast, outline.points, radius * .45f)
        }
        drawPath(coast, ink, .40f * alpha, Stroke(1.4.dp.toPx()))
    }

    // Блик: маленький и дешёвый, добавляет объём.
    drawCircle(Color.White.copy(alpha = .10f * alpha), radius * .18f, light, 1f)

    // Линия от моего города до городов серверов, у каждого отрезка своя доля пути.
    val points = listOf(globe.home.point) + globe.stops.map { it.point }
    val parts = (points.size - 1).coerceAtLeast(1)
    val steps = 36
    val line = Path()
    var tip: Offset? = null
    var started = false
    for (i in 0..(parts * steps)) {
        val at = i.toFloat() / (parts * steps)
        if (at > way) break
        val part = (i / steps).coerceAtMost(parts - 1)
        val local = (i - part * steps).toDouble() / steps
        val (point, front) = view.project(arcPoint(points[part], points[part + 1], local))
        // Линия летит над поверхностью: в середине отрезка чуть выше.
        val lift = 1f + .10f * (4 * local * (1 - local)).toFloat()
        val spot = center + Offset(point.x * lift, point.y * lift) * radius
        if (!front) { started = false; continue }
        if (started) line.lineTo(spot.x, spot.y) else line.moveTo(spot.x, spot.y)
        started = true
        tip = spot
    }
    drawPath(line, ink, .20f * alpha, Stroke(6.dp.toPx(), cap = StrokeCap.Round))
    drawPath(line, ink, .95f * alpha, Stroke(2.dp.toPx(), cap = StrokeCap.Round))

    fun onGlobe(point: GlobePoint, lift: Float = 1f): Offset? =
        view.project(point).takeIf { it.second }?.let { center + it.first * (radius * lift) }

    // Мой город: кольцо, мягкое пятно вокруг (край места) и подпись.
    onGlobe(globe.home.point)?.let { at ->
        drawCircle(ink, 20.dp.toPx(), at, .10f * alpha)
        drawCircle(ink, 20.dp.toPx(), at, .30f * alpha, Stroke(1.dp.toPx()))
        marker(at, ink, alpha)
        if (globe.home.name.isNotEmpty()) {
            cityLabel(globe.home.name, at, ink, alpha, below = true, avoid = button, region = globe.home.region)
        }
    }

    // Города серверов: флаг загорается, когда линия дошла до этого города.
    globe.flags.forEachIndexed { index, flag ->
        if (way + .001f < (index + 1f) / parts) return@forEachIndexed
        val at = onGlobe(globe.stops[index].point) ?: return@forEachIndexed
        if (flag == null) {
            marker(at, ink, alpha)
        } else {
            val width = 22.dp.toPx(); val height = 16.dp.toPx()
            drawCircle(ink, 10.dp.toPx(), at, .20f * alpha)
            drawImage(flag, dstOffset = IntOffset((at.x - width / 2).toInt(), (at.y - height - 6.dp.toPx()).toInt()),
                dstSize = IntSize(width.toInt(), height.toInt()), alpha = alpha)
        }
    }

    // Подпись сервера, до которого линия уже дошла.
    if (way > .01f) {
        val reached = ((way * parts).toInt()).coerceIn(0, parts - 1)
        val stop = globe.stops.getOrNull(reached)
        if (stop != null && stop.name.isNotEmpty()) {
            onGlobe(stop.point)?.let { at -> cityLabel(stop.name, at, ink, alpha, below = false, avoid = button) }
        }
    }

    if (way < 1f) tip?.let {
        drawCircle(ink, 7.dp.toPx(), it, .25f * alpha)
        drawCircle(ink, 3.dp.toPx(), it, alpha)
    }
}

/** Обводка города: кольцо и точка внутри. */
private fun DrawScope.marker(at: Offset, ink: Color, alpha: Float) {
    drawCircle(ink, 9.dp.toPx(), at, .20f * alpha)
    drawCircle(ink, 9.dp.toPx(), at, .90f * alpha, Stroke(1.6.dp.toPx()))
    drawCircle(ink, 2.4.dp.toPx(), at, alpha)
}

/** Подпись города: не уходит за край экрана и не прячется под кнопкой. */
private fun DrawScope.cityLabel(text: String, at: Offset, ink: Color, alpha: Float, below: Boolean, avoid: Rect, region: String = "") {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.dp.toPx()
        isFakeBoldText = true
        color = ink.copy(alpha = (.95f * alpha).coerceIn(0f, 1f)).toArgb()
        val shade = (170 * alpha).toInt().coerceIn(0, 255)
        setShadowLayer(3.dp.toPx(), 0f, 1.dp.toPx(), android.graphics.Color.argb(shade, 0, 0, 0))
    }
    val half = paint.measureText(text) / 2
    val pad = 6.dp.toPx()
    val x = at.x.coerceIn(half + pad, (size.width - half - pad).coerceAtLeast(half + pad))
    val up = at.y - 13.dp.toPx()
    val down = at.y + 20.dp.toPx()
    var y = if (below) down else up
    // Под кнопкой подпись не читается — уводим на другую сторону.
    if (avoid.contains(Offset(x, y))) y = if (below) up else down
    y = y.coerceIn(14.dp.toPx(), size.height - 8.dp.toPx())
    drawContext.canvas.nativeCanvas.drawText(text, x, y, paint)
    // Область/край — второй строкой и мельче, чтобы не спорить с названием города.
    if (region.isNotEmpty()) {
        val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            textSize = 9.dp.toPx()
            color = ink.copy(alpha = (.80f * alpha).coerceIn(0f, 1f)).toArgb()
            val shade = (150 * alpha).toInt().coerceIn(0, 255)
            setShadowLayer(3.dp.toPx(), 0f, 1.dp.toPx(), android.graphics.Color.argb(shade, 0, 0, 0))
        }
        val below2 = if (below) y + 12.dp.toPx() else y - 12.dp.toPx()
        val half2 = small.measureText(region) / 2
        val x2 = at.x.coerceIn(half2 + pad, (size.width - half2 - pad).coerceAtLeast(half2 + pad))
        val y2 = below2.coerceIn(10.dp.toPx(), size.height - 4.dp.toPx())
        drawContext.canvas.nativeCanvas.drawText(region, x2, y2, small)
    }
}
