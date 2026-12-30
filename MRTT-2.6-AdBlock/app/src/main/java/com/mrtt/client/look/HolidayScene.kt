package com.mrtt.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Праздничный фон. Всё считается от времени, без хранения частиц: одинаково выглядит
 * после поворота экрана и ничего не весит в приложении.
 */
internal class HolidayScene(context: Context, private val holiday: Holiday, private val w: Float, private val h: Float,
    private val dp: Float, private val day: Boolean) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()
    private val path = Path()
    /** На большом экране предметов больше, но не бесконечно. */
    private val amount = (w * h / (dp * dp) / 340_000f).coerceIn(.45f, 2.2f)
    private val art: List<Bitmap> = when (holiday) {
        Holiday.VALENTINE -> listOf(R.drawable.ic_holiday_valentine)
        Holiday.FEB23 -> listOf(R.drawable.ic_holiday_feb23)
        Holiday.VICTORY -> listOf(R.drawable.ic_holiday_victory)
        Holiday.MARCH8 -> listOf(R.drawable.ic_holiday_petal, R.drawable.ic_holiday_march8)
        Holiday.MAY1 -> listOf(R.drawable.ic_holiday_may1)
        Holiday.SEPTEMBER1 -> listOf(R.drawable.ic_holiday_september1)
        Holiday.HALLOWEEN -> listOf(R.drawable.ic_holiday_bat)
        Holiday.COSMONAUTICS -> listOf(R.drawable.ic_holiday_cosmonautics)
        Holiday.EASTER -> listOf(R.drawable.ic_holiday_willow, R.drawable.ic_holiday_easter)
        Holiday.BIRTHDAY -> listOf(R.drawable.ic_holiday_birthday)
        else -> emptyList()
    }.map { bitmap(context, it, (56 * dp).toInt().coerceIn(24, 240)) }

    private fun bitmap(context: Context, id: Int, size: Int): Bitmap {
        val result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        ContextCompat.getDrawable(context, id)?.let {
            it.setBounds(0, 0, size, size)
            it.draw(Canvas(result))
        }
        return result
    }

    /** Повторимое «случайное» число 0..1. */
    private fun random(index: Int, salt: Int): Float {
        val value = sin(index * 127.1 + salt * 311.7) * 43758.5453
        return (value - floor(value)).toFloat()
    }

    private fun color(value: Int, alpha: Float) = ColorUtils.setAlphaComponent(value, (alpha.coerceIn(0f, 1f) * 255).toInt())

    private fun fill(value: Int, alpha: Float) {
        paint.shader = null; paint.style = Paint.Style.FILL; paint.color = color(value, alpha)
    }

    private fun image(canvas: Canvas, bitmap: Bitmap, x: Float, y: Float, size: Float, turn: Float, alpha: Float, squash: Float = 1f) {
        paint.shader = null; paint.style = Paint.Style.FILL
        paint.color = Color.BLACK
        paint.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
        canvas.save()
        canvas.translate(x, y); canvas.rotate(turn); canvas.scale(squash, 1f)
        box.set(-size / 2, -size / 2, size / 2, size / 2)
        canvas.drawBitmap(bitmap, null, box, paint)
        canvas.restore()
    }

    /** t — секунды, glow — насколько яркие огни: днём спокойнее, вечером ярче. */
    fun draw(canvas: Canvas, t: Double, glow: Float, midnight: Boolean) {
        val evening = glow >= .7f
        when (holiday) {
            Holiday.NEW_YEAR -> {
                if (evening || midnight) fireworks(canvas, t, if (midnight) 3 else 1, if (midnight) 1f else .55f,
                    intArrayOf(0xFFFFD54F.toInt(), 0xFFFF5252.toInt(), 0xFF69F0AE.toInt(), 0xFF40C4FF.toInt(), 0xFFFF80FF.toInt()))
                snow(canvas, t, 46, 1f); garland(canvas, t, glow)
            }
            Holiday.CHRISTMAS -> { star(canvas, t, glow); snow(canvas, t, 26, .6f) }
            Holiday.OLD_NEW_YEAR -> { lights(canvas, t, glow); snow(canvas, t, 22, .8f) }
            Holiday.VALENTINE -> rise(canvas, t, 16, 14f, 30f, .5f)
            Holiday.FEB23 -> {
                if (evening) fireworks(canvas, t, 2, .75f, intArrayOf(0xFF82B1FF.toInt(), Color.WHITE, 0xFFFF5252.toInt()))
                fall(canvas, t, 9, 14f, 24f, .4f, art[0])
            }
            Holiday.VICTORY -> {
                if (evening) fireworks(canvas, t, 3, .85f, intArrayOf(0xFFFF5252.toInt(), 0xFFFFD54F.toInt(), 0xFF69F0AE.toInt(), Color.WHITE))
                fall(canvas, t, 8, 12f, 22f, .4f, art[0])
            }
            Holiday.MASLENITSA -> { sun(canvas, t, .85f); sparks(canvas, t) }
            Holiday.MARCH8 -> { row(canvas, art[1], 46f, .55f); fall(canvas, t, 20, 12f, 22f, .6f, art[0]) }
            Holiday.COSMONAUTICS -> { space(canvas, t); rocket(canvas, t) }
            Holiday.EASTER -> {
                shine(canvas, 0xFFFFE9A8.toInt(), .34f)
                image(canvas, art[0], w * .1f, h * .2f, 96 * dp, 150f + 2f * sin(t * .5).toFloat(), .55f)
                image(canvas, art[0], w * .92f, h * .28f, 84 * dp, 205f + 2f * sin(t * .5 + 1).toFloat(), .5f)
                row(canvas, art[1], 30f, .5f)
            }
            Holiday.MAY1 -> { shine(canvas, 0xFFC5F0B0.toInt(), .22f); fall(canvas, t, 18, 14f, 26f, .55f, art[0]) }
            Holiday.SUMMER -> { sun(canvas, t, .7f); bubbles(canvas, t) }
            Holiday.RUSSIA -> tricolor(canvas, t)
            Holiday.SEPTEMBER1 -> fall(canvas, t, 20, 18f, 32f, .6f, art[0])
            Holiday.HALLOWEEN -> { fog(canvas, t); bats(canvas, t) }
            Holiday.BIRTHDAY -> { confetti(canvas, t); rise(canvas, t, 9, 34f, 54f, .7f) }
        }
    }

    private fun count(base: Int) = (base * amount).toInt().coerceAtLeast(3)

    /** Доля пути сверху вниз 0..1 и номер круга: на новом круге предмет появляется в другом месте. */
    private inline fun flow(i: Int, t: Double, seconds: Float, block: (part: Float, round: Int) -> Unit) {
        val way = t / seconds + random(i, 1)
        val round = floor(way).toInt()
        block((way - round).toFloat(), round)
    }

    private fun snow(canvas: Canvas, t: Double, amount: Int, speed: Float) {
        for (i in 0 until count(amount)) {
            val near = random(i, 3)
            flow(i, t, (24f - 13f * near) / speed) { part, round ->
                val x = random(i + round * 31, 2) * w + sin(t * (.4 + near * .5) + i).toFloat() * 14 * dp
                // На светлой теме белый снег не виден, поэтому он голубоватый.
                fill(if (day) 0xFF8FB4DA.toInt() else Color.WHITE, (if (day) .6f else .4f) + .35f * near)
                canvas.drawCircle(x, part * (h + 20 * dp) - 10 * dp, (1.1f + 2.3f * near) * dp, paint)
            }
        }
    }

    private fun fall(canvas: Canvas, t: Double, amount: Int, from: Float, to: Float, alpha: Float, bitmap: Bitmap) {
        for (i in 0 until count(amount)) {
            val near = random(i, 3)
            flow(i, t, 26f - 11f * near) { part, round ->
                val size = (from + (to - from) * near) * dp
                val x = random(i + round * 31, 2) * w + sin(t * .7 + i * 2.0).toFloat() * 26 * dp
                val turn = (t * (18 + 26 * random(i, 5)) * (if (i % 2 == 0) 1 else -1) + i * 47).toFloat()
                image(canvas, bitmap, x, part * (h + 2 * size) - size, size, turn, alpha * edge(part),
                    .55f + .45f * abs(cos(t * .9 + i)).toFloat())
            }
        }
    }

    private fun rise(canvas: Canvas, t: Double, amount: Int, from: Float, to: Float, alpha: Float) {
        for (i in 0 until count(amount)) {
            val near = random(i, 3)
            flow(i, t, 24f - 9f * near) { part, round ->
                val size = (from + (to - from) * near) * dp
                val x = random(i + round * 31, 2) * w + sin(t * .6 + i * 1.7).toFloat() * 18 * dp
                image(canvas, art[0], x, h + size - part * (h + 2 * size), size, 8f * sin(t * .9 + i).toFloat(), alpha * edge(part))
            }
        }
    }

    private fun edge(part: Float) = (part / .08f).coerceAtMost(1f) * ((1f - part) / .12f).coerceIn(0f, 1f)

    private fun garland(canvas: Canvas, t: Double, glow: Float) {
        val colors = intArrayOf(0xFFFF5252.toInt(), 0xFFFFD740.toInt(), 0xFF69F0AE.toInt(), 0xFF40C4FF.toInt(), 0xFFE040FB.toInt())
        val spans = (w / (150 * dp)).toInt().coerceIn(2, 12)
        val span = w / spans
        paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.2f * dp
        paint.color = color(if (day) 0xFF2E5B3A.toInt() else 0xFF7FB58A.toInt(), .55f)
        path.rewind(); path.moveTo(0f, 0f)
        for (i in 0 until spans) path.quadTo((i + .5f) * span, 34 * dp, (i + 1) * span, 0f)
        canvas.drawPath(path, paint)
        for (i in 0 until spans) for (k in 1..5) {
            val f = k / 6f
            val x = (i + f) * span
            val y = 2 * f * (1 - f) * 34 * dp + 4 * dp
            val index = i * 5 + k
            val on = .35f + .65f * (.5f + .5f * sin(t * 2.2 + index * 1.3).toFloat())
            val color = colors[index % colors.size]
            fill(color, .3f * on * glow); canvas.drawCircle(x, y, 8 * dp, paint)
            fill(color, .4f + .6f * on * glow); canvas.drawCircle(x, y, 3 * dp, paint)
        }
    }

    private fun star(canvas: Canvas, t: Double, glow: Float) {
        val x = w * .8f; val y = h * .15f
        val beat = 1f + .06f * sin(t * 1.3).toFloat()
        val radius = 90 * dp * beat
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(x, y, radius, color(0xFFFFE082.toInt(), .5f * glow), color(0xFFFFE082.toInt(), 0f), Shader.TileMode.CLAMP)
        canvas.drawCircle(x, y, radius, paint)
        fill(if (day) 0xFFE0A020.toInt() else 0xFFFFF3C4.toInt(), .9f)
        path.rewind()
        for (i in 0 until 16) {
            val r = dp * beat * when { i % 4 == 0 -> 40f; i % 2 == 0 -> 20f; else -> 6f }
            val a = (-PI / 2 + i * PI / 8).toFloat()
            if (i == 0) path.moveTo(x + r * cos(a), y + r * sin(a)) else path.lineTo(x + r * cos(a), y + r * sin(a))
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    private fun lights(canvas: Canvas, t: Double, glow: Float) {
        for (i in 0 until count(14)) {
            val on = .5f + .5f * sin(t * (.8 + random(i, 4)) + i * 2.1).toFloat()
            fill(if (i % 3 == 0) 0xFFFFE082.toInt() else 0xFFB3D4FF.toInt(), .28f * on * glow)
            canvas.drawCircle(random(i, 2) * w, random(i, 6) * h, (5 + 9 * random(i, 7)) * dp, paint)
        }
    }

    private fun fireworks(canvas: Canvas, t: Double, amount: Int, power: Float, colors: IntArray) {
        val life = 2.8
        for (slot in 0 until amount) {
            val way = t / life + slot.toDouble() / amount
            val round = floor(way).toInt()
            val part = (way - round).toFloat()
            val seed = round * 7 + slot * 101
            val x = w * (.15f + .7f * random(seed, 1))
            val y = h * (.1f + .3f * random(seed, 2))
            val color = colors[(random(seed, 3) * colors.size).toInt().coerceIn(0, colors.size - 1)]
            if (part < .22f) { // летит вверх
                val up = part / .22f
                fill(color, .8f * power); canvas.drawCircle(x, h - (h - y) * up, 2 * dp, paint)
                continue
            }
            val open = (part - .22f) / .78f
            val radius = minOf(w, h) * (.16f + .14f * random(seed, 4)) * (1f - (1f - open) * (1f - open) * (1f - open))
            val rays = 28
            paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.8f * dp; paint.strokeCap = Paint.Cap.ROUND
            paint.color = color(color, (1f - open) * power)
            for (i in 0 until rays) {
                val a = (2 * PI * i / rays).toFloat()
                val r = radius * (.7f + .3f * random(i, seed))
                val drop = open * open * 40 * dp
                canvas.drawLine(x + r * .8f * cos(a), y + r * .8f * sin(a) + drop * .8f, x + r * cos(a), y + r * sin(a) + drop, paint)
            }
        }
    }

    private fun sun(canvas: Canvas, t: Double, power: Float) {
        val x = w * .86f; val y = h * .1f; val r = 40 * dp
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(x, y, r * 4, color(0xFFFFC94D.toInt(), .42f * power), color(0xFFFFC94D.toInt(), 0f), Shader.TileMode.CLAMP)
        canvas.drawCircle(x, y, r * 4, paint)
        paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeWidth = 5 * dp; paint.strokeCap = Paint.Cap.ROUND
        paint.color = color(0xFFFFB300.toInt(), .6f * power)
        for (i in 0 until 12) {
            val a = (2 * PI * i / 12 + t * .1).toFloat()
            val far = r * (1.7f + .12f * sin(t * 1.5 + i).toFloat())
            canvas.drawLine(x + r * 1.28f * cos(a), y + r * 1.28f * sin(a), x + far * cos(a), y + far * sin(a), paint)
        }
        fill(0xFFFFCA45.toInt(), .8f * power); canvas.drawCircle(x, y, r, paint)
    }

    private fun sparks(canvas: Canvas, t: Double) {
        for (i in 0 until count(28)) flow(i, t, 9f + 7f * random(i, 3)) { part, round ->
            val x = random(i + round * 31, 2) * w + sin(t * 1.4 + i).toFloat() * 10 * dp
            fill(if (i % 2 == 0) 0xFFFF9100.toInt() else 0xFFFFC400.toInt(), .75f * edge(part))
            canvas.drawCircle(x, h - part * h * .9f, (1.4f + 1.8f * random(i, 5)) * dp * (1f - .5f * part), paint)
        }
    }

    private fun bubbles(canvas: Canvas, t: Double) {
        for (i in 0 until count(15)) flow(i, t, 17f + 9f * random(i, 3)) { part, round ->
            val r = (8 + 18 * random(i, 5)) * dp
            val x = random(i + round * 31, 2) * w + sin(t * .7 + i).toFloat() * 16 * dp
            val y = h + r - part * (h + 2 * r)
            fill(0xFF9BE4FF.toInt(), .14f * edge(part)); canvas.drawCircle(x, y, r, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.3f * dp
            paint.color = color(if (day) 0xFF3FA9D8.toInt() else 0xFFCFF3FF.toInt(), .6f * edge(part))
            canvas.drawCircle(x, y, r, paint)
            box.set(x - r * .65f, y - r * .65f, x + r * .65f, y + r * .65f)
            canvas.drawArc(box, 200f, 50f, false, paint)
        }
    }

    private fun shine(canvas: Canvas, value: Int, alpha: Float) {
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(w * .5f, 0f, h * .75f, color(value, alpha), color(value, 0f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
    }

    /** Ряд рисунков у нижнего края. */
    private fun row(canvas: Canvas, bitmap: Bitmap, size: Float, alpha: Float) {
        val amount = (w / (size * 1.5f * dp)).toInt().coerceIn(3, 24)
        for (i in 0 until amount) {
            val s = size * dp * (.8f + .4f * random(i, 3))
            image(canvas, bitmap, w * (i + .5f) / amount, h - s * .42f, s, -8f + 16f * random(i, 4), alpha)
        }
    }

    private fun space(canvas: Canvas, t: Double) {
        for (i in 0 until count(60)) {
            val on = .55f + .45f * sin(t * (.6 + random(i, 4)) + i).toFloat()
            fill(if (day) 0xFF5C6BC0.toInt() else Color.WHITE, .75f * on)
            canvas.drawCircle(random(i, 2) * w, random(i, 6) * h, (.8f + 1.3f * random(i, 5)) * dp, paint)
        }
    }

    private fun rocket(canvas: Canvas, t: Double) {
        val way = t / 13.0
        val part = (way - floor(way)).toFloat()
        val start = random(floor(way).toInt(), 2)
        val size = 46 * dp
        val x = -size + part * (w + 2 * size)
        val y = h * (.75f - .25f * start) - part * h * .5f
        for (i in 1..9) {
            fill(0xFFFFB74D.toInt(), .4f * (1 - i / 10f))
            canvas.drawCircle(x - i * 8 * dp, y + i * 8 * dp * h * .5f / w, (5 - i * .45f) * dp, paint)
        }
        // Рисунок смотрит вверх, наклоняем по ходу полёта.
        image(canvas, art[0], x, y, size, (90 - Math.toDegrees(kotlin.math.atan2(h * .5f, w).toDouble())).toFloat(), .9f)
    }

    private fun tricolor(canvas: Canvas, t: Double) {
        val colors = intArrayOf(if (day) 0xFFDCE3EE.toInt() else Color.WHITE, 0xFF2F63D8.toInt(), 0xFFE53935.toInt())
        val band = 34 * dp
        for ((i, color) in colors.withIndex()) {
            path.rewind()
            val base = h - band * (3.6f - i)
            path.moveTo(0f, h)
            var x = 0f
            while (x <= w + 12 * dp) {
                path.lineTo(x, base + 12 * dp * sin(x / (74 * dp) + t * .8 + i * .35).toFloat())
                x += 10 * dp
            }
            path.lineTo(w, h); path.close()
            fill(color, if (i == 0) .55f else .5f)
            canvas.drawPath(path, paint)
        }
    }

    private fun fog(canvas: Canvas, t: Double) {
        paint.style = Paint.Style.FILL
        for (i in 0 until 5) {
            val r = w.coerceAtMost(h) * (.45f + .2f * random(i, 3))
            val x = ((random(i, 2) + t * .012 * (1 + random(i, 4))) % 1.4).toFloat() * w - .2f * w
            val y = h * (.6f + .4f * random(i, 5))
            val value = if (day) 0xFF9A8FB0.toInt() else 0xFFB8B0D0.toInt()
            paint.shader = RadialGradient(x, y, r, color(value, .22f), color(value, 0f), Shader.TileMode.CLAMP)
            canvas.drawCircle(x, y, r, paint)
        }
        paint.shader = null
    }

    private fun bats(canvas: Canvas, t: Double) {
        for (i in 0 until count(8)) flow(i, t, 15f + 9f * random(i, 3)) { part, round ->
            val size = (22 + 20 * random(i, 5)) * dp
            val side = if (i % 2 == 0) part else 1f - part
            val y = h * (.08f + .5f * random(i + round * 31, 2)) + sin(t * 1.6 + i).toFloat() * 22 * dp
            image(canvas, art[0], side * (w + 2 * size) - size, y, size, 8f * sin(t * 2 + i).toFloat(), .75f,
                .55f + .45f * abs(sin(t * 6 + i)).toFloat())
        }
    }

    private fun confetti(canvas: Canvas, t: Double) {
        val colors = intArrayOf(0xFFFF5252.toInt(), 0xFFFFB300.toInt(), 0xFF26C6A0.toInt(), 0xFF42A5F5.toInt(), 0xFFAB47BC.toInt())
        for (i in 0 until count(36)) flow(i, t, 12f + 8f * random(i, 3)) { part, round ->
            fill(colors[i % colors.size], .7f * edge(part))
            canvas.save()
            canvas.translate(random(i + round * 31, 2) * w + sin(t + i).toFloat() * 14 * dp, part * h)
            canvas.rotate((t * 90 + i * 40).toFloat()); canvas.scale(1f, .3f + .7f * abs(cos(t * 3 + i)).toFloat())
            box.set(-3 * dp, -2 * dp, 3 * dp, 2 * dp)
            canvas.drawRect(box, paint)
            canvas.restore()
        }
    }
}

/** Цвета неба: ключевые часы, между ними плавный переход. */
internal fun skyColors(minute: Int, day: Boolean): IntArray {
    // час, верх, середина, низ
    val dark = arrayOf(
        intArrayOf(0, 0xFF070B1E.toInt(), 0xFF0C1230.toInt(), 0xFF141433.toInt()),
        intArrayOf(5 * 60, 0xFF0B1030.toInt(), 0xFF1A1A40.toInt(), 0xFF2B1F3F.toInt()),
        intArrayOf(7 * 60, 0xFF1C2145.toInt(), 0xFF4A2B4D.toInt(), 0xFF5E3A36.toInt()),
        intArrayOf(10 * 60, 0xFF12304F.toInt(), 0xFF16364F.toInt(), 0xFF1B3A4A.toInt()),
        intArrayOf(17 * 60, 0xFF12304F.toInt(), 0xFF1B3450.toInt(), 0xFF2B3448.toInt()),
        intArrayOf(20 * 60, 0xFF1E1A40.toInt(), 0xFF4B2443.toInt(), 0xFF5F3329.toInt()),
        intArrayOf(22 * 60, 0xFF0B0F28.toInt(), 0xFF15153A.toInt(), 0xFF1F1838.toInt()),
        intArrayOf(24 * 60, 0xFF070B1E.toInt(), 0xFF0C1230.toInt(), 0xFF141433.toInt()),
    )
    val light = arrayOf(
        intArrayOf(0, 0xFFC9D0EE.toInt(), 0xFFD6D8F2.toInt(), 0xFFE2DFF3.toInt()),
        intArrayOf(5 * 60, 0xFFCFD5F1.toInt(), 0xFFE1D9F0.toInt(), 0xFFF0DEE6.toInt()),
        intArrayOf(7 * 60, 0xFFDCE4FA.toInt(), 0xFFFBE0E0.toInt(), 0xFFFFEACF.toInt()),
        intArrayOf(10 * 60, 0xFFCDE8FB.toInt(), 0xFFDEF0FB.toInt(), 0xFFF0F7F8.toInt()),
        intArrayOf(17 * 60, 0xFFCDE6FA.toInt(), 0xFFE2EDF7.toInt(), 0xFFF7EFE4.toInt()),
        intArrayOf(20 * 60, 0xFFDDD5F3.toInt(), 0xFFF9D9DA.toInt(), 0xFFFFE0C2.toInt()),
        intArrayOf(22 * 60, 0xFFCDD1EF.toInt(), 0xFFD9D7F1.toInt(), 0xFFE6DFF1.toInt()),
        intArrayOf(24 * 60, 0xFFC9D0EE.toInt(), 0xFFD6D8F2.toInt(), 0xFFE2DFF3.toInt()),
    )
    val keys = if (day) light else dark
    val at = minute.coerceIn(0, 24 * 60 - 1)
    val next = keys.indexOfFirst { it[0] > at }
    val a = keys[next - 1]; val b = keys[next]
    val part = (at - a[0]).toFloat() / (b[0] - a[0])
    return IntArray(3) { ColorUtils.blendARGB(a[it + 1], b[it + 1], part) }
}

/** Насколько видны звёзды: 22–6 полностью, рядом плавно. */
internal fun starLight(minute: Int): Float = when {
    minute >= 22 * 60 || minute < 5 * 60 -> 1f
    minute < 6 * 60 + 30 -> (6 * 60 + 30 - minute) / 90f
    minute >= 20 * 60 + 30 -> (minute - 20 * 60 - 30) / 90f
    else -> 0f
}

internal class SkyArt(private val w: Float, private val h: Float, private val dp: Float, private val day: Boolean) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun draw(canvas: Canvas, minute: Int) {
        val colors = skyColors(minute, day)
        paint.shader = LinearGradient(0f, 0f, 0f, h, colors, floatArrayOf(0f, .55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        val stars = starLight(minute)
        if (stars <= 0f) return
        for (i in 0 until (70 * (w * h / (dp * dp) / 340_000f).coerceIn(.5f, 3f)).toInt()) {
            fun random(salt: Int): Float { val v = sin(i * 91.7 + salt * 57.3) * 24634.6345; return (v - floor(v)).toFloat() }
            paint.color = ColorUtils.setAlphaComponent(if (day) 0xFF6A74B8.toInt() else Color.WHITE,
                (stars * (if (day) 110 else 200) * (.35f + .65f * random(3))).toInt())
            canvas.drawCircle(random(1) * w, random(2) * h, (.6f + 1.1f * random(4)) * dp, paint)
        }
    }
}
