// Animation and artwork adapted from RawlineMobile, MobileOrbArtwork.kt (GPL-3.0).
// https://github.com/ttrroyy/RawlineMobile/blob/efb110730ee70b9f408472360ef7d576892ef53b/app/src/main/java/io/nekohasekai/sagernet/ui/MobileOrbArtwork.kt
package com.mrtt.client

import android.animation.ValueAnimator
import android.graphics.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.ui.rememberMotionAllowed
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.*

/** Цвет волн: по нему видно, через какой сервис идёт интернет. */
internal fun serviceColor(service: String): Int = when (service) {
    "vk" -> 0xFF2787F5.toInt()
    "max" -> 0xFF9A5BFF.toInt()
    "ok" -> 0xFFFF8A1F.toInt()
    "wb" -> 0xFFE0218A.toInt()
    else -> 0
}

/** Скорость 0..1: 20 КБ/с уже заметны, 12 МБ/с и больше дают самые быстрые волны. */
internal fun speedLevel(bytesPerSecond: Long): Float =
    (ln(1f + bytesPerSecond.coerceAtLeast(0L) / 20_000f) / ln(1f + 12_500_000f / 20_000f)).coerceIn(0f, 1f)

/** Около 25 кадров в секунду, пока волны движутся. */
private const val ORB_PAUSE_MS = 33L
/** Около 8 кадров в секунду, когда интернет не используется и волны почти стоят. */
private const val ORB_STILL_PAUSE_MS = 117L
/** Сразу после подключения свечение и цвет ещё меняются. */
private const val ORB_SMOOTH_NS = 3_000_000_000L

@Composable
internal fun ConnectionOrb(connected: Boolean, busy: Boolean, label: String, modifier: Modifier, look: LookSettings, holiday: Holiday?,
    onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) .93f else 1f,
        androidx.compose.animation.core.spring(dampingRatio = .65f, stiffness = 1500f), label = "orb press")
    var focused by remember { mutableStateOf(false) }
    var frame by remember { mutableLongStateOf(0L) }
    val motion = remember { OrbMotion() }
    val allowed = rememberMotionAllowed()
    val rates by TunnelManager.trafficRates.collectAsStateWithLifecycle()
    val working by TunnelManager.serviceWorkers.collectAsStateWithLifecycle()
    motion.level = if (!look.liveSpeed) -1f else speedLevel(rates.lastOrNull()?.let { it.first + it.second } ?: 0L)
    motion.active = if (look.serviceColor && (connected || busy)) TRANSPORT_SERVICES.filter { (working[it] ?: 0) > 0 } else emptyList()
    LaunchedEffect(lifecycle, connected, busy, allowed) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            motion.lastFrame = 0L
            // Не перерисовываем сложный Canvas на каждом кадре, когда туннель отключён,
            // включена экономия батареи или в Android выключены анимации.
            if (!connected && !busy || !allowed) {
                frame = 0L
                return@repeatOnLifecycle
            }
            // Экран телефона обновляется 120 раз в секунду, а волнам столько не нужно:
            // каждый лишний кадр — это работа процессора и видеоядра.
            val smoothUntil = System.nanoTime() + ORB_SMOOTH_NS
            while (isActive) {
                withFrameMillis { frame = it }
                val still = !busy && motion.level >= 0f && motion.level < .02f && motion.shown < .02f && System.nanoTime() > smoothUntil
                delay(if (still) ORB_STILL_PAUSE_MS else ORB_PAUSE_MS)
            }
        }
    }
    val skin = remember(holiday, look.holidayButton) { holiday?.takeIf { look.holidayButton }?.let(::holidaySkin) }
    Box(modifier.semantics { contentDescription = label }.onFocusChanged { focused = it.isFocused }
        .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
        .graphicsLayer { scaleX = scale.value; scaleY = scale.value }
        .drawWithCache {
            val artwork = OrbArtwork(size.width / 2f, size.height / 2f, (size.minDimension * .27f).coerceAtLeast(1f),
                1.dp.toPx(), colors.background.luminance() > .5f, colors.onSurface.toArgb(), colors.onSurfaceVariant.toArgb(), skin)
            onDrawBehind {
                // Чтение здесь нужно, чтобы цвет менялся и без движения.
                working.size
                artwork.draw(drawContext.canvas.nativeCanvas, motion, frame, connected, busy, focused)
            }
        })
}

private class OrbMotion {
    var lastFrame = 0L
    var wave = 0f
    var spin = 0f
    var lit = 0f
    var angle = 0f
    var phase = 0f
    /** Нужная скорость 0..1; -1 — «Живая скорость» выключена. */
    var level = -1f
    /** Скорость, которая уже видна: меняется плавно. */
    var shown = 0f
    /** Путь волн в кругах. Копится, поэтому смена скорости не даёт рывка. */
    var travel = 0.0
    var tint = 0.0
    var active = emptyList<String>()
    /** Яркость каждого сервиса 0..1: отвалился — цвет гаснет, вернулся — загорается. */
    val weight = FloatArray(TRANSPORT_SERVICES.size)

    fun advance(now: Long, connected: Boolean, busy: Boolean, animated: Boolean) {
        val targetWave = if (connected) 1f else if (busy) .6f else .3f
        val targetSpin = if (busy) 1f else 0f
        val targetLight = if (connected || busy) 1f else 0f
        if (!animated) {
            wave = targetWave; spin = targetSpin; lit = targetLight; shown = level.coerceAtLeast(0f)
            for (i in weight.indices) weight[i] = if (TRANSPORT_SERVICES[i] in active) 1f else 0f
            return
        }
        val dt = if (lastFrame == 0L) 8f else (now - lastFrame).coerceIn(0, 200).toFloat()
        lastFrame = now
        fun ease(value: Float, target: Float, ms: Float): Float {
            val next = value + (target - value) * (1f - exp(-dt / ms))
            return if (abs(next - target) < .004f) target else next
        }
        wave = ease(wave, targetWave, 320f)
        spin = ease(spin, targetSpin, 240f)
        lit = ease(lit, targetLight, 260f)
        shown = ease(shown, level.coerceAtLeast(0f), 900f)
        for (i in weight.indices) weight[i] = ease(weight[i], if (TRANSPORT_SERVICES[i] in active) 1f else 0f, 700f)
        val rate = if (level < 0f || busy) 1f else .12f + 2.3f * shown
        travel += dt * rate / 3400.0
        tint += dt / 2600.0
        angle = (angle + dt * (.14f + .24f * spin)) % 360f
        phase = (phase + dt * (.00035f * (if (level < 0f) 1f else .5f + 2f * shown) + .001f * spin)) % (2f * PI.toFloat())
    }

    /** Сервисы с ещё не погасшим цветом. */
    fun lit(index: Long): Int {
        var count = 0
        for (w in weight) if (w > .02f) count++
        if (count == 0) return -1
        var left = ((index % count) + count) % count
        for (i in weight.indices) if (weight[i] > .02f && left-- == 0L) return i
        return -1
    }
}

private class OrbArtwork(private val x: Float, private val y: Float, private val radius: Float,
    private val dp: Float, private val day: Boolean, private val ink: Int, private val muted: Int, private val skin: HolidaySkin?) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Path()
    private val box = RectF()
    private val tile = Shader.TileMode.CLAMP
    private val rimColor = if (day) Color.BLACK else Color.WHITE
    private val angle = Math.toRadians(241.0).toFloat()
    private val glows = HashMap<Int, RadialGradient>()
    private val body = ComposeShader(ComposeShader(
        RadialGradient(x, y + radius * .62f, radius * 1.5f,
            alpha(Color.WHITE, if (day) 235 else 60), alpha(if (day) Color.rgb(232, 232, 240) else Color.WHITE, if (day) 120 else 16), tile),
        RadialGradient(x + radius * .7f * cos(angle), y + radius * .7f * sin(angle), radius * .8f,
            alpha(Color.WHITE, if (day) 200 else 60), Color.TRANSPARENT, tile), PorterDuff.Mode.SRC_OVER),
        RadialGradient(x, y + radius * 1.05f, radius * .85f, alpha(rimColor, if (day) 22 else 80), Color.TRANSPARENT, tile),
        PorterDuff.Mode.SRC_OVER)
    private val rim = LinearGradient(0f, y - radius, 0f, y + radius,
        alpha(rimColor, if (day) 34 else 190), alpha(rimColor, if (day) 16 else 46), tile)
    private val runner = SweepGradient(x, y, intArrayOf(Color.TRANSPARENT, ink, Color.TRANSPARENT), floatArrayOf(0f, .62f, .63f))
    private val festive = skin?.takeIf { it.dark != 0 }?.let {
        RadialGradient(x - radius * .35f, y - radius * .45f, radius * 1.7f, it.light, it.dark, tile)
    }
    private val theta = FloatArray(ORB_POINTS) { it * (2 * PI / ORB_POINTS).toFloat() }
    private val xs = FloatArray(theta.size) { skin?.outline?.get(it * 2) ?: cos(theta[it]) }
    private val ys = FloatArray(theta.size) { skin?.outline?.get(it * 2 + 1) ?: sin(theta[it]) }
    private val waveSin = FloatArray(theta.size) { sin(8 * theta[it]) }
    private val waveCos = FloatArray(theta.size) { cos(8 * theta[it]) }
    private val curveSin = FloatArray(theta.size) { sin(3 * theta[it]) }
    private val curveCos = FloatArray(theta.size) { cos(3 * theta[it]) }

    private fun glow(color: Int) = glows.getOrPut(color) {
        if (glows.size > 200) glows.clear()
        RadialGradient(x, y, radius * 1.55f, alpha(color, if (color == ink) 34 else 96), Color.TRANSPARENT, tile)
    }

    /** Цвет сервиса с учётом того, что он загорается и гаснет. */
    private fun tint(state: OrbMotion, index: Long): Int {
        val service = state.lit(index)
        return if (service < 0) ink else ColorUtils.blendARGB(ink, serviceColor(TRANSPORT_SERVICES[service]), state.weight[service])
    }

    fun draw(canvas: Canvas, state: OrbMotion, now: Long, connected: Boolean, busy: Boolean, focused: Boolean) {
        val animated = now != 0L
        state.advance(now, connected, busy, animated)
        val wave = state.wave
        val spin = state.spin
        val lit = state.lit
        val fast = if (state.level < 0f) 0f else state.shown
        val colored = state.lit(0L) >= 0
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.BUTT
        if (lit > .01f) repeat(3) { index ->
            // Без движения (экономия батареи) цвет всё равно виден: три неподвижные волны.
            val path = if (animated) state.travel + index / 3.0 else (index + .4) / 3.0
            val cycle = floor(path)
            val travel = (path - cycle).toFloat()
            val strength = (if (colored) 150f else 70f) * (1f + .6f * fast)
            paint.color = alpha(tint(state, 3L * cycle.toLong() - index), ((1f - travel).pow(2) * strength * wave).toInt().coerceIn(0, 255))
            paint.strokeWidth = dp * (if (colored) 1.8f else 1f) * (1f + .8f * fast)
            canvas.drawCircle(x, y, radius * ((if (skin == null) 1.08f else 1.2f) + (.5f + .14f * fast) * travel), paint)
        }
        paint.style = Paint.Style.FILL
        if (lit > .01f) {
            // Свечение плавно переходит от цвета одного сервиса к другому. Шагов 24, чтобы не создавать кисть на каждый кадр.
            val at = if (animated) state.tint else 0.0
            val step = floor(at).toLong()
            val part = ((at - step) * 24).toInt() / 24f
            val color = ColorUtils.blendARGB(tint(state, step), tint(state, step + 1), part * part * (3f - 2f * part))
            paint.shader = glow(color)
            paint.alpha = (255f * lit * (.8f + .2f * fast)).toInt()
            canvas.drawCircle(x, y, radius * 1.55f, paint)
        }
        if (skin != null) decorBehind(canvas, skin.holiday, lit)
        edge.rewind()
        val s8 = sin(state.phase * 8); val c8 = cos(state.phase * 8)
        val s3 = sin(state.phase * 3); val c3 = cos(state.phase * 3)
        val soft = if (skin == null) 1f else .3f
        for (i in theta.indices) {
            val swell = 1f + soft * wave * (.06f * (waveSin[i] * c8 + waveCos[i] * s8) + .02f * (curveSin[i] * c3 - curveCos[i] * s3))
            val px = x + radius * swell * xs[i]
            val py = y + radius * swell * ys[i]
            if (i == 0) edge.moveTo(px, py) else edge.lineTo(px, py)
        }
        edge.close()
        paint.style = Paint.Style.FILL
        // Выключено — тусклее, подключено — в полную силу и со свечением.
        val shine = if (skin != null) (120f + 135f * lit).toInt() else if (day) 255 else (127f + 128f * lit).toInt()
        paint.shader = festive ?: body; paint.alpha = shine
        canvas.drawPath(edge, paint)
        if (skin != null) {
            canvas.save()
            canvas.clipPath(edge)
            decorInside(canvas, skin.holiday, shine)
            canvas.restore()
        }
        paint.style = Paint.Style.STROKE
        if (festive != null && skin != null) {
            paint.shader = null; paint.color = alpha(skin.rim, shine); paint.strokeWidth = 1.6f * dp
        } else {
            paint.shader = rim; paint.alpha = 255; paint.strokeWidth = 1.2f * dp
        }
        canvas.drawPath(edge, paint)
        if (skin != null) decorFront(canvas, skin.holiday, shine, if (animated) now else 0L)
        if (focused) {
            paint.shader = null; paint.style = Paint.Style.STROKE; paint.color = ink; paint.strokeWidth = 2f * dp
            canvas.drawCircle(x, y, radius * 1.2f, paint)
        }
        if (spin > .01f) {
            canvas.save()
            canvas.rotate(state.angle * 2f, x, y)
            paint.style = Paint.Style.STROKE
            paint.shader = runner; paint.alpha = (255f * spin).toInt()
            paint.strokeWidth = 3f * dp; paint.strokeCap = Paint.Cap.ROUND
            val ring = radius * if (skin == null) 1.14f else 1.36f
            box.set(x - ring, y - ring, x + ring, y + ring)
            canvas.drawArc(box, 0f, 225f, false, paint)
            canvas.restore()
        }
        paint.shader = null
        paint.style = Paint.Style.STROKE
        val sign = skin?.glyph?.takeIf { it != 0 }
        paint.color = if (sign != null) alpha(sign, (150f + 105f * lit).toInt()) else ColorUtils.blendARGB(muted, ink, lit)
        paint.strokeWidth = radius * .055f; paint.strokeCap = Paint.Cap.ROUND
        val glyph = radius * .34f
        val gy = y + when (skin?.holiday) { Holiday.VALENTINE, Holiday.SEPTEMBER1 -> -radius * .08f; Holiday.EASTER -> radius * .1f; else -> 0f }
        box.set(x - glyph, gy - glyph, x + glyph, gy + glyph)
        canvas.drawArc(box, -55f, 290f, false, paint)
        canvas.drawLine(x, gy - glyph * 1.3f, x, gy - glyph * .15f, paint)
    }

    private fun fill(color: Int, opacity: Int = 255) {
        paint.shader = null; paint.style = Paint.Style.FILL
        paint.color = alpha(color, Color.alpha(color) * opacity / 255)
    }

    private fun line(color: Int, width: Float, opacity: Int = 255) {
        paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeWidth = radius * width; paint.strokeCap = Paint.Cap.ROUND
        paint.color = alpha(color, Color.alpha(color) * opacity / 255)
    }

    private fun oval(cx: Float, cy: Float, rx: Float, ry: Float) =
        box.set(x + radius * (cx - rx), y + radius * (cy - ry), x + radius * (cx + rx), y + radius * (cy + ry))

    private fun ring(canvas: Canvas, from: Float, sweep: Float, opacity: Int) {
        canvas.save()
        canvas.rotate(-18f, x, y)
        oval(0f, 0f, 1.5f, .38f)
        line(0xFFFFD58A.toInt(), .1f, opacity)
        canvas.drawArc(box, from, sweep, false, paint)
        canvas.restore()
    }

    private fun decorBehind(canvas: Canvas, holiday: Holiday, lit: Float) {
        val shine = (120f + 135f * lit).toInt()
        when (holiday) {
            Holiday.NEW_YEAR, Holiday.OLD_NEW_YEAR -> { // колпачок и петля шара
                line(if (holiday == Holiday.NEW_YEAR) 0xFFFFD36B.toInt() else 0xFFB7C4D6.toInt(), .05f, shine)
                canvas.drawCircle(x, y - radius * 1.22f, radius * .11f, paint)
                fill(if (holiday == Holiday.NEW_YEAR) 0xFFE7B23C.toInt() else 0xFF9AA9BD.toInt(), shine)
                box.set(x - radius * .2f, y - radius * 1.12f, x + radius * .2f, y - radius * .9f)
                canvas.drawRoundRect(box, radius * .05f, radius * .05f, paint)
            }
            Holiday.COSMONAUTICS -> ring(canvas, 180f, 180f, shine)
            Holiday.HALLOWEEN -> {
                line(0xFF5B8C2A.toInt(), .13f, shine)
                canvas.drawLine(x, y - radius * .84f, x + radius * .14f, y - radius * 1.14f, paint)
            }
            Holiday.SEPTEMBER1, Holiday.MAY1 -> Unit
            else -> Unit
        }
    }

    private fun decorInside(canvas: Canvas, holiday: Holiday, shine: Int) {
        when (holiday) {
            Holiday.NEW_YEAR -> {
                line(0xCCFFE4A3.toInt(), .05f, shine)
                oval(0f, -.98f, 1.25f, .5f); canvas.drawArc(box, 20f, 140f, false, paint)
                oval(0f, .2f, 1.25f, .5f); canvas.drawArc(box, 20f, 140f, false, paint)
            }
            Holiday.OLD_NEW_YEAR -> {
                line(0xCC5E7FA8.toInt(), .035f, shine)
                for (i in 0 until 6) {
                    val a = i * PI.toFloat() / 3f
                    canvas.drawLine(x + radius * .52f * cos(a), y + radius * .52f * sin(a), x + radius * .86f * cos(a), y + radius * .86f * sin(a), paint)
                }
            }
            Holiday.EASTER -> {
                line(0xFFFFF176.toInt(), .1f, shine)
                oval(0f, -.8f, 1.3f, .42f); canvas.drawArc(box, 20f, 140f, false, paint)
                line(0xFF5C6BC0.toInt(), .07f, shine)
                for (i in -4..3) {
                    val up = if (i % 2 == 0) .62f else .74f
                    val next = if (i % 2 == 0) .74f else .62f
                    canvas.drawLine(x + radius * i * .22f, y + radius * up, x + radius * (i + 1) * .22f, y + radius * next, paint)
                }
            }
            Holiday.MAY1 -> {
                line(0x99E4FFD9.toInt(), .035f, shine)
                canvas.drawLine(x, y - radius * 1.1f, x, y - radius * .56f, paint)
                canvas.drawLine(x, y + radius * .5f, x, y + radius * 1.1f, paint)
            }
            Holiday.SUMMER -> {
                line(0xCCFFFFFF.toInt(), .06f, shine)
                oval(0f, 0f, .8f, .8f); canvas.drawArc(box, 195f, 55f, false, paint)
            }
            Holiday.HALLOWEEN -> {
                line(0x66A33F00, .045f, shine)
                oval(0f, 0f, .56f, .98f); canvas.drawOval(box, paint)
            }
            Holiday.BIRTHDAY -> {
                fill(0xFFFFF6FB.toInt(), shine)
                box.set(x - radius * 1.2f, y - radius * 1.2f, x + radius * 1.2f, y - radius * .5f)
                canvas.drawRect(box, paint)
                for (i in -2..2) canvas.drawCircle(x + radius * .42f * i, y - radius * .52f, radius * .21f, paint)
            }
            Holiday.COSMONAUTICS -> {
                line(0x55FFFFFF, .09f, shine)
                oval(0f, -.5f, 1.2f, .22f); canvas.drawArc(box, 10f, 160f, false, paint)
                oval(0f, .35f, 1.2f, .26f); canvas.drawArc(box, 10f, 160f, false, paint)
            }
            else -> Unit
        }
    }

    private fun decorFront(canvas: Canvas, holiday: Holiday, shine: Int, now: Long) {
        when (holiday) {
            Holiday.COSMONAUTICS -> ring(canvas, 0f, 180f, shine)
            Holiday.RUSSIA -> {
                oval(0f, 0f, 1.12f, 1.12f)
                paint.strokeCap = Paint.Cap.BUTT
                val turn = -90f + (now % 60_000L) * .006f
                for ((i, color) in intArrayOf(0xFFFFFFFF.toInt(), 0xFF2F63D8.toInt(), 0xFFE53935.toInt()).withIndex()) {
                    line(color, .1f, shine)
                    paint.strokeCap = Paint.Cap.BUTT
                    canvas.drawArc(box, turn + i * 120f, 118f, false, paint)
                }
            }
            Holiday.BIRTHDAY -> { // свеча горит, когда подключено
                fill(0xFF7EC8F2.toInt(), shine)
                box.set(x - radius * .06f, y - radius * 1.12f, x + radius * .06f, y - radius * .74f)
                canvas.drawRoundRect(box, radius * .03f, radius * .03f, paint)
                if (shine > 200) {
                    val sway = .02f * sin(now / 130f)
                    fill(0xFFFFB300.toInt()); oval(sway, -1.24f, .075f, .13f); canvas.drawOval(box, paint)
                    fill(0xFFFFF3C4.toInt()); oval(sway, -1.2f, .035f, .07f); canvas.drawOval(box, paint)
                }
            }
            else -> Unit
        }
    }

    private fun alpha(color: Int, value: Int) = ColorUtils.setAlphaComponent(color, value.coerceIn(0, 255))
}
