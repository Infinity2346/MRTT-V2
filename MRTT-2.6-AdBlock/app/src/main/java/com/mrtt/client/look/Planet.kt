package com.mrtt.client

import android.content.Context
import android.telephony.TelephonyManager
import androidx.compose.ui.geometry.Offset
import java.util.Locale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Точка на сфере единичного радиуса. */
internal class GlobePoint(val x: Double, val y: Double, val z: Double) {
    fun dot(o: GlobePoint) = x * o.x + y * o.y + z * o.z

    companion object {
        fun at(lat: Double, lon: Double): GlobePoint {
            val a = lat * PI / 180; val b = lon * PI / 180
            return GlobePoint(cos(a) * cos(b), cos(a) * sin(b), sin(a))
        }
    }
}

/** Точка дуги между странами: t от 0 до 1. */
internal fun arcPoint(from: GlobePoint, to: GlobePoint, t: Double): GlobePoint {
    val angle = acos(from.dot(to).coerceIn(-1.0, 1.0))
    if (angle < 1e-6) return from
    // Ровно противоположные точки: дуга не определена, чуть сдвигаем.
    val s = sin(angle).takeIf { it > 1e-6 } ?: return if (t < .5) from else to
    val a = sin((1 - t) * angle) / s
    val b = sin(t * angle) / s
    return GlobePoint(a * from.x + b * to.x, a * from.y + b * to.y, a * from.z + b * to.z)
}

/** Вид на глобус из точки над (lat, lon). */
internal class GlobeView(lat: Double, lon: Double) {
    private val phi = lat * PI / 180
    private val lambda = lon * PI / 180

    /** x вправо, y вниз; front — точка на видимой стороне. */
    fun project(p: GlobePoint): Pair<Offset, Boolean> {
        val rx = -p.x * sin(lambda) + p.y * cos(lambda)
        val forward = p.x * cos(lambda) + p.y * sin(lambda)
        val ry = p.z * cos(phi) - forward * sin(phi)
        val depth = p.z * sin(phi) + forward * cos(phi)
        return Offset(rx.toFloat(), (-ry).toFloat()) to (depth >= 0)
    }

    /** Куда смотрит камера: единичный вектор, по нему отсекаются невидимые материки. */
    fun direction(): GlobePoint = GlobePoint(cos(phi) * cos(lambda), cos(phi) * sin(lambda), sin(phi))

    /** То же, но дальняя сторона прижата к краю шара: так закрашенная суша не рвётся. */
    fun clamped(p: GlobePoint): Offset {
        val (offset, front) = project(p)
        if (front) return offset
        val length = sqrt(offset.x * offset.x + offset.y * offset.y).coerceAtLeast(1e-4f)
        return Offset(offset.x / length, offset.y / length)
    }

    companion object {
        /** Середина пути стоит выше центра шара, чтобы её не закрыли карточки. */
        fun over(points: List<GlobePoint>): GlobeView {
            val (lat, lon) = viewLatLon(points)
            return GlobeView(lat, lon)
        }
    }
}

/** Куда смотрит камера, чтобы весь путь был виден: широта и долгота середины пути. */
internal fun viewLatLon(points: List<GlobePoint>): Pair<Double, Double> {
    if (points.isEmpty()) return 20.0 to 0.0
    val x = points.sumOf { it.x }; val y = points.sumOf { it.y }; val z = points.sumOf { it.z }
    val length = sqrt(x * x + y * y + z * z).coerceAtLeast(1e-6)
    val lat = asin((z / length).coerceIn(-1.0, 1.0)) * 180 / PI
    val lon = kotlin.math.atan2(y, x) * 180 / PI
    return (lat - 32).coerceIn(-85.0, 85.0) to lon
}

/** Карта из приложения, интернет не нужен. */
internal object WorldMap {
    @Volatile private var land: List<Array<GlobePoint>>? = null
    @Volatile private var centers: Map<String, GlobePoint>? = null
    private val linesCache = HashMap<String, List<Array<GlobePoint>>>()

    fun land(context: Context): List<Array<GlobePoint>> = land ?: context.assets.open("world/land.txt").bufferedReader().useLines { lines ->
        lines.filter { it.isNotBlank() }.map { line ->
            line.trim().split(' ').map {
                val (lon, lat) = it.split(',')
                GlobePoint.at(lat.toInt() / 10.0, lon.toInt() / 10.0)
            }.toTypedArray()
        }.toList()
    }.also { land = it }

    /** Готовые линии из assets: границы стран и областей. Читается один раз. */
    fun lines(context: Context, name: String): List<Array<GlobePoint>> {
        linesCache[name]?.let { return it }
        val read = context.assets.open(name).bufferedReader().useLines { rows ->
            rows.filter { it.isNotBlank() }.map { row ->
                row.trim().split(' ').map {
                    val (lon, lat) = it.split(',')
                    GlobePoint.at(lat.toInt() / 10.0, lon.toInt() / 10.0)
                }.toTypedArray()
            }.toList()
        }
        linesCache[name] = read
        return read
    }

    fun center(context: Context, country: String): GlobePoint? {
        val all = centers ?: context.assets.open("world/countries.txt").bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val part = line.trim().split(' ')
                if (part.size < 3) null else part[0] to GlobePoint.at(part[2].toDouble(), part[1].toDouble())
            }.toMap()
        }.also { centers = it }
        return all[country.uppercase(Locale.ROOT)]
    }
}

/** Своя страна: по мобильной сети, если её нет — по языку телефона. GPS и разрешения не нужны. */
internal fun phoneCountry(context: Context): String {
    val phone = context.getSystemService(TelephonyManager::class.java)
    return listOf(runCatching { phone?.networkCountryIso }.getOrNull(), runCatching { phone?.simCountryIso }.getOrNull(), Locale.getDefault().country)
        .firstOrNull { it != null && it.length == 2 }.orEmpty().uppercase(Locale.ROOT)
}
