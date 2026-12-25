package com.mrtt.client

import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.LocationManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** Город для подписи на глобусе: имя, страна и точка. */
internal class City(val name: String, val latin: String, val country: String, val lat: Double, val lon: Double) {
    val point: GlobePoint get() = GlobePoint.at(lat, lon)
}

/** Точка на пути: город, а если города не знаем — центр страны без подписи. Region — область/край. */
internal class Place(val name: String, val point: GlobePoint, val country: String, val region: String = "")

/**
 * Города без интернета: крупные точки и места, где обычно стоят серверы.
 * Города хватает: точный адрес не нужен, нужна подпись и кольцо на карте.
 */
internal object Cities {
    private fun c(name: String, latin: String, country: String, lat: Double, lon: Double) =
        City(name, latin, country, lat, lon)

    val all: List<City> = listOf(
        // Россия и соседи
        c("Москва", "Moscow", "RU", 55.75, 37.62),
        c("Санкт-Петербург", "Saint Petersburg", "RU", 59.94, 30.31),
        c("Новосибирск", "Novosibirsk", "RU", 55.03, 82.92),
        c("Екатеринбург", "Yekaterinburg", "RU", 56.84, 60.65),
        c("Казань", "Kazan", "RU", 55.79, 49.12),
        c("Нижний Новгород", "Nizhny Novgorod", "RU", 56.33, 44.00),
        c("Самара", "Samara", "RU", 53.20, 50.15),
        c("Омск", "Omsk", "RU", 54.99, 73.37),
        c("Ростов-на-Дону", "Rostov-on-Don", "RU", 47.23, 39.72),
        c("Уфа", "Ufa", "RU", 54.74, 55.97),
        c("Красноярск", "Krasnoyarsk", "RU", 56.01, 92.87),
        c("Воронеж", "Voronezh", "RU", 51.66, 39.20),
        c("Пермь", "Perm", "RU", 58.01, 56.24),
        c("Волгоград", "Volgograd", "RU", 48.71, 44.51),
        c("Краснодар", "Krasnodar", "RU", 45.04, 38.98),
        c("Саратов", "Saratov", "RU", 51.53, 46.03),
        c("Тюмень", "Tyumen", "RU", 57.15, 65.53),
        c("Иркутск", "Irkutsk", "RU", 52.29, 104.28),
        c("Хабаровск", "Khabarovsk", "RU", 48.48, 135.07),
        c("Владивосток", "Vladivostok", "RU", 43.12, 131.89),
        c("Мурманск", "Murmansk", "RU", 68.97, 33.08),
        c("Калининград", "Kaliningrad", "RU", 54.71, 20.51),
        c("Сочи", "Sochi", "RU", 43.60, 39.73),
        c("Ярославль", "Yaroslavl", "RU", 57.63, 39.87),
        c("Томск", "Tomsk", "RU", 56.50, 84.97),
        c("Барнаул", "Barnaul", "RU", 53.35, 83.78),
        c("Оренбург", "Orenburg", "RU", 51.77, 55.10),
        c("Киров", "Kirov", "RU", 58.60, 49.66),
        c("Тула", "Tula", "RU", 54.19, 37.62),
        c("Ижевск", "Izhevsk", "RU", 56.85, 53.20),
        c("Ульяновск", "Ulyanovsk", "RU", 54.32, 48.40),
        c("Якутск", "Yakutsk", "RU", 62.03, 129.73),
        c("Петропавловск-Камчатский", "Petropavlovsk-Kamchatsky", "RU", 53.04, 158.65),
        c("Сургут", "Surgut", "RU", 61.25, 73.42),
        c("Архангельск", "Arkhangelsk", "RU", 64.54, 40.54),
        c("Минск", "Minsk", "BY", 53.90, 27.57),
        c("Киев", "Kyiv", "UA", 50.45, 30.52),
        c("Кишинёв", "Chisinau", "MD", 47.01, 28.86),
        c("Тбилиси", "Tbilisi", "GE", 41.72, 44.79),
        c("Ереван", "Yerevan", "AM", 40.18, 44.51),
        c("Баку", "Baku", "AZ", 40.41, 49.87),
        c("Алматы", "Almaty", "KZ", 43.24, 76.89),
        c("Астана", "Astana", "KZ", 51.17, 71.45),
        c("Ташкент", "Tashkent", "UZ", 41.30, 69.24),
        c("Бишкек", "Bishkek", "KG", 42.87, 74.59),
        // Европа
        c("Амстердам", "Amsterdam", "NL", 52.37, 4.90),
        c("Керкраде", "Kerkrade", "NL", 50.87, 6.06),
        c("Роттердам", "Rotterdam", "NL", 51.92, 4.48),
        c("Гаага", "The Hague", "NL", 52.08, 4.31),
        c("Эйндховен", "Eindhoven", "NL", 51.44, 5.48),
        c("Берлин", "Berlin", "DE", 52.52, 13.40),
        c("Франкфурт", "Frankfurt", "DE", 50.11, 8.68),
        c("Мюнхен", "Munich", "DE", 48.14, 11.58),
        c("Гамбург", "Hamburg", "DE", 53.55, 9.99),
        c("Дюссельдорф", "Dusseldorf", "DE", 51.23, 6.78),
        c("Брюссель", "Brussels", "BE", 50.85, 4.35),
        c("Париж", "Paris", "FR", 48.86, 2.35),
        c("Марсель", "Marseille", "FR", 43.30, 5.37),
        c("Лондон", "London", "GB", 51.51, -0.13),
        c("Манчестер", "Manchester", "GB", 53.48, -2.24),
        c("Дублин", "Dublin", "IE", 53.35, -6.26),
        c("Мадрид", "Madrid", "ES", 40.42, -3.70),
        c("Барселона", "Barcelona", "ES", 41.39, 2.17),
        c("Лиссабон", "Lisbon", "PT", 38.72, -9.14),
        c("Милан", "Milan", "IT", 45.46, 9.19),
        c("Рим", "Rome", "IT", 41.90, 12.50),
        c("Цюрих", "Zurich", "CH", 47.37, 8.54),
        c("Женева", "Geneva", "CH", 46.20, 6.14),
        c("Вена", "Vienna", "AT", 48.21, 16.37),
        c("Прага", "Prague", "CZ", 50.08, 14.44),
        c("Варшава", "Warsaw", "PL", 52.23, 21.01),
        c("Братислава", "Bratislava", "SK", 48.15, 17.11),
        c("Будапешт", "Budapest", "HU", 47.50, 19.04),
        c("Бухарест", "Bucharest", "RO", 44.43, 26.10),
        c("София", "Sofia", "BG", 42.70, 23.32),
        c("Белград", "Belgrade", "RS", 44.79, 20.45),
        c("Афины", "Athens", "GR", 37.98, 23.73),
        c("Хельсинки", "Helsinki", "FI", 60.17, 24.94),
        c("Стокгольм", "Stockholm", "SE", 59.33, 18.07),
        c("Осло", "Oslo", "NO", 59.91, 10.75),
        c("Копенгаген", "Copenhagen", "DK", 55.68, 12.57),
        c("Таллин", "Tallinn", "EE", 59.44, 24.75),
        c("Рига", "Riga", "LV", 56.95, 24.11),
        c("Вильнюс", "Vilnius", "LT", 54.69, 25.28),
        c("Стамбул", "Istanbul", "TR", 41.01, 28.98),
        c("Анкара", "Ankara", "TR", 39.93, 32.86),
        // Азия и остальной мир
        c("Дубай", "Dubai", "AE", 25.20, 55.27),
        c("Тель-Авив", "Tel Aviv", "IL", 32.08, 34.78),
        c("Мумбаи", "Mumbai", "IN", 19.08, 72.88),
        c("Сингапур", "Singapore", "SG", 1.35, 103.82),
        c("Гонконг", "Hong Kong", "HK", 22.32, 114.17),
        c("Токио", "Tokyo", "JP", 35.68, 139.69),
        c("Сеул", "Seoul", "KR", 37.57, 126.98),
        c("Пекин", "Beijing", "CN", 39.90, 116.41),
        c("Бангкок", "Bangkok", "TH", 13.76, 100.50),
        c("Ханой", "Hanoi", "VN", 21.03, 105.85),
        c("Джакарта", "Jakarta", "ID", -6.21, 106.85),
        c("Нью-Йорк", "New York", "US", 40.71, -74.01),
        c("Чикаго", "Chicago", "US", 41.88, -87.63),
        c("Лос-Анджелес", "Los Angeles", "US", 34.05, -118.24),
        c("Даллас", "Dallas", "US", 32.78, -96.80),
        c("Майами", "Miami", "US", 25.76, -80.19),
        c("Сиэтл", "Seattle", "US", 47.61, -122.33),
        c("Ашберн", "Ashburn", "US", 39.04, -77.49),
        c("Торонто", "Toronto", "CA", 43.65, -79.38),
        c("Монреаль", "Montreal", "CA", 45.50, -73.57),
        c("Мехико", "Mexico City", "MX", 19.43, -99.13),
        c("Сан-Паулу", "Sao Paulo", "BR", -23.55, -46.63),
        c("Буэнос-Айрес", "Buenos Aires", "AR", -34.60, -58.38),
        c("Сидней", "Sydney", "AU", -33.87, 151.21),
        c("Йоханнесбург", "Johannesburg", "ZA", -26.20, 28.05),
    )

    private val byCountry: Map<String, List<City>> = all.groupBy { it.country }

    /** Город в стране: первый в списке — он и есть подпись, если точнее не знаем. */
    fun inCountry(iso: String): City? = byCountry[iso.uppercase(Locale.ROOT)]?.firstOrNull()

    /** Ближайший город к точке на карте. */
    fun nearest(lat: Double, lon: Double): City? {
        val from = GlobePoint.at(lat, lon)
        return all.minByOrNull { distance(from, it.point) }
    }

    /** Насколько точка близка к городу: 0 — то же место, 0.02 — примерно 130 км. */
    fun close(lat: Double, lon: Double, city: City, limit: Double): Boolean =
        distance(GlobePoint.at(lat, lon), city.point) <= limit

    private fun distance(a: GlobePoint, b: GlobePoint): Double {
        val dx = a.x - b.x; val dy = a.y - b.y; val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Город по часовому поясу: точнее страны, разрешения не нужны. */
    fun byZone(zone: String): City? = zoneCities(zone)?.let { name -> all.firstOrNull { it.name == name } }

    private fun zoneCities(zone: String): String? = ZONES[zone]

    private val ZONES: Map<String, String> = mapOf(
        "Europe/Moscow" to "Москва",
        "Europe/Kaliningrad" to "Калининград",
        "Europe/Samara" to "Самара",
        "Europe/Volgograd" to "Волгоград",
        "Europe/Kirov" to "Киров",
        "Europe/Ulyanovsk" to "Ульяновск",
        "Europe/Astrakhan" to "Волгоград",
        "Europe/Saratov" to "Саратов",
        "Asia/Yekaterinburg" to "Екатеринбург",
        "Asia/Omsk" to "Омск",
        "Asia/Novosibirsk" to "Новосибирск",
        "Asia/Barnaul" to "Барнаул",
        "Asia/Tomsk" to "Томск",
        "Asia/Krasnoyarsk" to "Красноярск",
        "Asia/Irkutsk" to "Иркутск",
        "Asia/Chita" to "Иркутск",
        "Asia/Yakutsk" to "Якутск",
        "Asia/Vladivostok" to "Владивосток",
        "Asia/Khabarovsk" to "Хабаровск",
        "Asia/Magadan" to "Хабаровск",
        "Asia/Kamchatka" to "Петропавловск-Камчатский",
        "Europe/Minsk" to "Минск",
        "Europe/Kyiv" to "Киев",
        "Europe/Kiev" to "Киев",
        "Europe/Chisinau" to "Кишинёв",
        "Asia/Tbilisi" to "Тбилиси",
        "Asia/Yerevan" to "Ереван",
        "Asia/Baku" to "Баку",
        "Asia/Almaty" to "Алматы",
        "Asia/Aqtobe" to "Астана",
        "Asia/Tashkent" to "Ташкент",
        "Asia/Bishkek" to "Бишкек",
        "Europe/Amsterdam" to "Амстердам",
        "Europe/Brussels" to "Брюссель",
        "Europe/Berlin" to "Берлин",
        "Europe/Vienna" to "Вена",
        "Europe/Zurich" to "Цюрих",
        "Europe/Paris" to "Париж",
        "Europe/London" to "Лондон",
        "Europe/Dublin" to "Дублин",
        "Europe/Madrid" to "Мадрид",
        "Europe/Lisbon" to "Лиссабон",
        "Europe/Rome" to "Рим",
        "Europe/Prague" to "Прага",
        "Europe/Warsaw" to "Варшава",
        "Europe/Bratislava" to "Братислава",
        "Europe/Budapest" to "Будапешт",
        "Europe/Bucharest" to "Бухарест",
        "Europe/Sofia" to "София",
        "Europe/Belgrade" to "Белград",
        "Europe/Athens" to "Афины",
        "Europe/Helsinki" to "Хельсинки",
        "Europe/Stockholm" to "Стокгольм",
        "Europe/Oslo" to "Осло",
        "Europe/Copenhagen" to "Копенгаген",
        "Europe/Tallinn" to "Таллин",
        "Europe/Riga" to "Рига",
        "Europe/Vilnius" to "Вильнюс",
        "Europe/Istanbul" to "Стамбул",
        "Asia/Istanbul" to "Стамбул",
        "Asia/Dubai" to "Дубай",
        "Asia/Jerusalem" to "Тель-Авив",
        "Asia/Kolkata" to "Мумбаи",
        "Asia/Singapore" to "Сингапур",
        "Asia/Hong_Kong" to "Гонконг",
        "Asia/Tokyo" to "Токио",
        "Asia/Seoul" to "Сеул",
        "Asia/Shanghai" to "Пекин",
        "Asia/Bangkok" to "Бангкок",
        "Asia/Ho_Chi_Minh" to "Ханой",
        "Asia/Jakarta" to "Джакарта",
        "America/New_York" to "Нью-Йорк",
        "America/Chicago" to "Чикаго",
        "America/Denver" to "Даллас",
        "America/Los_Angeles" to "Лос-Анджелес",
        "America/Toronto" to "Торонто",
        "America/Montreal" to "Монреаль",
        "America/Mexico_City" to "Мехико",
        "America/Sao_Paulo" to "Сан-Паулу",
        "America/Argentina/Buenos_Aires" to "Буэнос-Айрес",
        "Australia/Sydney" to "Сидней",
        "Africa/Johannesburg" to "Йоханнесбург",
    )

    /**
     * Город, который упомянут в названии сервера: «Нидерланды | Амстердам» или «nl-ams».
     * Короткие имена не ищем — иначе «ams» поймается где угодно.
     */
    fun named(text: String, iso: String): City? {
        val lower = text.lowercase(Locale.ROOT)
        if (lower.isBlank()) return null
        val inCountry = all.filter { iso.isEmpty() || it.country == iso.uppercase(Locale.ROOT) }
        return (inCountry + all).firstOrNull { city ->
            (city.name.length >= 4 && lower.contains(city.name.lowercase(Locale.ROOT))) ||
                (city.latin.length >= 4 && lower.contains(city.latin.lowercase(Locale.ROOT)))
        }
    }
}

/** Мой город: точное место, если система его уже знает, иначе пояс, иначе страна. */
internal object HomePlace {
    @Volatile private var cached: Place? = null
    @Volatile private var done = false

    fun of(context: Context): Place? {
        if (done) return cached
        val place = resolve(context)
        cached = place
        done = true
        return place
    }

    private fun resolve(context: Context): Place? {
        lastKnown(context)?.let { (lat, lon) ->
            Cities.nearest(lat, lon)?.let { return Place(it.name, it.point, it.country) }
        }
        val zone = runCatching { TimeZone.getDefault().id }.getOrNull().orEmpty()
        Cities.byZone(zone)?.let { return Place(it.name, it.point, it.country) }
        val iso = phoneCountry(context)
        Cities.inCountry(iso)?.let { return Place(it.name, it.point, it.country) }
        return WorldMap.center(context, iso)?.let { Place("", it, iso) }
    }

    /** Последнее известное место: только если разрешение уже выдано, сами не спрашиваем. */
    private fun lastKnown(context: Context): Pair<Double, Double>? {
        val allowed = context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!allowed) return null
        val manager = runCatching { context.getSystemService(LocationManager::class.java) }.getOrNull() ?: return null
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        for (provider in providers) {
            val location = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            if (location != null) return location.latitude to location.longitude
        }
        return null
    }
}

/** Города серверов по порядку пути: город из названия, иначе город страны, иначе центр страны. */
internal fun routePlaces(context: Context, countries: List<String>, hint: String): List<Place> =
    countries.mapIndexed { index, iso ->
        val named = if (index == countries.lastIndex) Cities.named(hint, iso) else null
        named?.let { Place(it.name, it.point, iso) }
            ?: Cities.inCountry(iso)?.let { Place(it.name, it.point, iso) }
            ?: WorldMap.center(context, iso)?.let { Place("", it, iso) }
    }.filterNotNull()

/**
 * Моё настоящее место: спрашиваем разрешение один раз, берём точку у системы и
 * переводим её в город. Без разрешения остаётся подпись по стране и часовому поясу.
 */
internal object MyPlace {
    private const val PREFS = "mrtt_place"
    private const val ASKED = "asked"
    private const val STALE_MS = 10 * 60 * 1000L
    private const val AGAIN_MS = 24 * 60 * 60 * 1000L
    private const val WAIT_MS = 8_000L

    private val state = MutableStateFlow<Place?>(null)

    fun flow(): StateFlow<Place?> = state

    fun granted(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Разрешение спрашиваем один раз за всё время: потом не пристаём. */
    fun shouldAsk(context: Context): Boolean {
        if (granted(context)) return false
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val asked = prefs.getLong(ASKED, 0L)
        if (asked != 0L && System.currentTimeMillis() - asked < AGAIN_MS) return false
        prefs.edit().putLong(ASKED, System.currentTimeMillis()).apply()
        return true
    }

    /** Читает место, если разрешение выдано. Тяжёлая работа — вызывать не с главного потока. */
    fun load(context: Context) {
        if (!granted(context)) return
        val (lat, lon) = current(context) ?: return
        state.value = place(context, lat, lon)
    }

    private fun current(context: Context): Pair<Double, Double>? {
        val manager = runCatching { context.getSystemService(LocationManager::class.java) }.getOrNull() ?: return null
        // Старая точка хуже свежей: если ей больше десяти минут, спрашиваем систему заново.
        for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            val known = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            if (known != null && System.currentTimeMillis() - known.time < STALE_MS) return known.latitude to known.longitude
        }
        // Свежая точка: одно обновление, ждём не дольше восьми секунд.
        var fix: android.location.Location? = null
        val latch = CountDownLatch(1)
        val listener = object : android.location.LocationListener {
            override fun onLocationChanged(location: android.location.Location) {
                fix = location
                latch.countDown()
            }

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {}

            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        }
        val requested = runCatching {
            manager.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, android.os.Looper.getMainLooper())
            true
        }.getOrDefault(false)
        if (!requested) return null
        runCatching { latch.await(WAIT_MS, TimeUnit.MILLISECONDS) }
        runCatching { manager.removeUpdates(listener) }
        return fix?.let { it.latitude to it.longitude }
    }

    /** Системный геокодер: на части телефонов его нет или он молчит — тогда null. */
    @Suppress("DEPRECATION")
    private fun addressOf(context: Context, lat: Double, lon: Double): android.location.Address? = runCatching {
        if (Geocoder.isPresent()) Geocoder(context, Locale.getDefault()).getFromLocation(lat, lon, 1)?.firstOrNull() else null
    }.getOrNull()

    /** Точка → город и область: сначала свой справочник, потом системный геокодер. */
    private fun place(context: Context, lat: Double, lon: Double): Place {
        val nearest = Cities.nearest(lat, lon)
        val address = addressOf(context, lat, lon)
        val country = address?.countryCode?.uppercase(Locale.ROOT).orEmpty().ifEmpty { nearest?.country.orEmpty() }
        val region = (address?.adminArea ?: address?.subAdminArea).orEmpty()
        val city = when {
            nearest != null && Cities.close(lat, lon, nearest, .02) -> nearest.name
            !address?.locality.isNullOrBlank() -> address?.locality.orEmpty()
            nearest != null -> nearest.name
            else -> region
        }
        return Place(city, GlobePoint.at(lat, lon), country, region.takeIf { it != city }.orEmpty())
    }
}
