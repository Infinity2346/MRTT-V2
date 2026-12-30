package com.mrtt.client

import android.graphics.Path
import android.graphics.PathMeasure
import androidx.core.graphics.PathParser
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Вид праздничной кнопки. Место, размер и нажатие те же, меняются контур, цвета и украшение. */
internal class HolidaySkin(
    val holiday: Holiday,
    /** Контур кнопки в точках: радиус обычной кнопки равен 1. */
    val outline: FloatArray,
    val light: Int,
    val dark: Int,
    val rim: Int,
    val glyph: Int = 0xFFFFFFFF.toInt(),
)

internal const val ORB_POINTS = 180

/** Точки x, y по часовой стрелке. Контур приводится к среднему радиусу scale. */
private fun outline(path: Path, scale: Float): FloatArray {
    val measure = PathMeasure(path, true)
    val out = FloatArray(ORB_POINTS * 2)
    val point = FloatArray(2)
    for (i in 0 until ORB_POINTS) {
        measure.getPosTan(measure.length * i / ORB_POINTS, point, null)
        out[i * 2] = point[0]
        out[i * 2 + 1] = point[1]
    }
    var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
    for (i in 0 until ORB_POINTS) {
        minX = minOf(minX, out[i * 2]); maxX = max(maxX, out[i * 2])
        minY = minOf(minY, out[i * 2 + 1]); maxY = max(maxY, out[i * 2 + 1])
    }
    val size = 2f * scale / max(maxX - minX, maxY - minY)
    for (i in 0 until ORB_POINTS) {
        out[i * 2] = (out[i * 2] - (minX + maxX) / 2f) * size
        out[i * 2 + 1] = (out[i * 2 + 1] - (minY + maxY) / 2f) * size
    }
    return out
}

private fun outline(data: String, scale: Float) = outline(PathParser.createPathFromPathData(data), scale)

/** Контур по радиусу от угла (0 — вправо). */
private fun polar(radius: (Float) -> Float): FloatArray = FloatArray(ORB_POINTS * 2) {
    val angle = (it / 2) * 2f * PI.toFloat() / ORB_POINTS
    radius(angle) * if (it % 2 == 0) cos(angle) else sin(angle)
}

private fun star(points: Int, inner: Float): FloatArray {
    val path = Path()
    for (i in 0 until points * 2) {
        val angle = (-PI / 2 + i * PI / points).toFloat()
        val r = if (i % 2 == 0) 1f else inner
        if (i == 0) path.moveTo(r * cos(angle), r * sin(angle)) else path.lineTo(r * cos(angle), r * sin(angle))
    }
    path.close()
    return outline(path, 1.32f)
}

private const val HEART = "M12,20.5 C5.5,15.6 2.5,12.4 2.5,8.8 C2.5,5.9 4.7,3.8 7.4,3.8 C9.3,3.8 11,4.8 12,6.5 C13,4.8 14.7,3.8 16.6,3.8 C19.3,3.8 21.5,5.9 21.5,8.8 C21.5,12.4 18.5,15.6 12,20.5 Z"
private const val MAPLE = "M12,2 L13.8,5.6 L16.4,4.4 L15.6,9 L18.6,6.8 L19.4,8.6 L22.2,8.4 L20.6,11.2 L22,12.6 L16.6,16.4 L17.2,18.4 L12.6,17.4 L12.5,22 L11.5,22 L11.4,17.4 L6.8,18.4 L7.4,16.4 L2,12.6 L3.4,11.2 L1.8,8.4 L4.6,8.6 L5.4,6.8 L8.4,9 L7.6,4.4 L10.2,5.6 Z"
private const val EGG = "M12,2.2 C16,2.2 19.4,9 19.4,13.8 C19.4,18.4 16.1,21.8 12,21.8 C7.9,21.8 4.6,18.4 4.6,13.8 C4.6,9 8,2.2 12,2.2 Z"
private const val LEAF = "M12,1.5 C19,6 21,13 12,22.5 C3,13 5,6 12,1.5 Z"
private const val CAKE = "M4,9 C4,7.6 5,7 6.4,7 L17.6,7 C19,7 20,7.6 20,9 L20,18.4 C20,20 19,20.8 17.6,20.8 L6.4,20.8 C5,20.8 4,20 4,18.4 Z"

private fun c(value: Long) = value.toInt()

internal fun holidaySkin(holiday: Holiday): HolidaySkin {
    val circle by lazy { polar { 1f } }
    return when (holiday) {
        Holiday.NEW_YEAR -> HolidaySkin(holiday, circle, c(0xFFFF6B5E), c(0xFFB3161B), c(0xFFFFD36B))
        Holiday.CHRISTMAS -> HolidaySkin(holiday, star(8, .72f), c(0xFFFFF0A8), c(0xFFE09A1A), c(0xFFFFF6D0), c(0xFF5A3A00))
        Holiday.OLD_NEW_YEAR -> HolidaySkin(holiday, circle, c(0xFFF7FAFF), c(0xFF8EA2BC), c(0xFFFFFFFF), c(0xFF23344A))
        Holiday.VALENTINE -> HolidaySkin(holiday, outline(HEART, 1.22f), c(0xFFFF7FA3), c(0xFFD01450), c(0xFFFFC4D4))
        Holiday.FEB23 -> HolidaySkin(holiday, star(5, .56f), c(0xFF6C93F2), c(0xFF1F45A8), c(0xFFFFFFFF))
        Holiday.MASLENITSA -> HolidaySkin(holiday, polar { 1.02f + .1f * cos(16 * it) }, c(0xFFFFE27A), c(0xFFF08A00), c(0xFFFFF0B8), c(0xFF6B3500))
        Holiday.MARCH8 -> HolidaySkin(holiday, polar { .84f + .24f * abs(cos(4 * it)) }, c(0xFFFF9CC4), c(0xFFD43A80), c(0xFFFFD9E8))
        Holiday.COSMONAUTICS -> HolidaySkin(holiday, circle, c(0xFF8FA8FF), c(0xFF3B2C9E), c(0xFFC9D3FF))
        Holiday.EASTER -> HolidaySkin(holiday, outline(EGG, 1.16f), c(0xFFFFB08A), c(0xFFE2603C), c(0xFFFFE3C9))
        Holiday.MAY1 -> HolidaySkin(holiday, outline(LEAF, 1.2f), c(0xFF9BE08A), c(0xFF2E8B3A), c(0xFFD6F5CC))
        Holiday.VICTORY -> HolidaySkin(holiday, star(5, .56f), c(0xFFF2564B), c(0xFF9E0F14), c(0xFFFFCA28))
        Holiday.SUMMER -> HolidaySkin(holiday, circle, c(0x66FFFFFF), c(0x6655C8F5), c(0xFFB8F0FF), 0)
        Holiday.RUSSIA -> HolidaySkin(holiday, circle, 0, 0, 0, 0)
        Holiday.SEPTEMBER1 -> HolidaySkin(holiday, outline(MAPLE, 1.28f), c(0xFFFFB04A), c(0xFFD0430E), c(0xFFFFDCA0))
        Holiday.HALLOWEEN -> HolidaySkin(holiday, polar { (.96f + .05f * abs(cos(3f * it))) / hypot(cos(it) * .92f, sin(it) * 1.08f) },
            c(0xFFFFB347), c(0xFFD95B00), c(0xFFFFD38A), c(0xFF3E1F00))
        Holiday.BIRTHDAY -> HolidaySkin(holiday, outline(CAKE, 1.05f), c(0xFFF7B7DC), c(0xFFB5478F), c(0xFFFFFFFF))
    }
}
