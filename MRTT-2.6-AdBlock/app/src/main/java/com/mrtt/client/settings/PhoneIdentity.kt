package com.mrtt.client

import android.content.Context
import android.media.MediaDrm
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Что телефон сообщает серверу о себе: точное название, бренд, модель и отпечаток.
 * По отпечатку сервер узнаёт телефон после переустановки приложения, поэтому
 * привязка не занимает второе место.
 */
internal object PhoneIdentity {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pending: Deferred<String>? = null

    /** Значение для `-device-info`; пусто, если телефон ответил слишком поздно. */
    suspend fun encoded(context: Context): String {
        val app = context.applicationContext
        val task = pending ?: synchronized(this) {
            pending ?: scope.async { runCatching { read(app) }.getOrDefault("") }.also { pending = it }
        }
        return withTimeoutOrNull(3_000) { task.await() }.orEmpty()
    }

    private fun read(context: Context): String {
        val brand = phoneBrand(Build.BRAND.orEmpty(), Build.MANUFACTURER.orEmpty())
        val model = Build.MODEL.orEmpty().trim()
        val name = phoneName(brand, model, marketName(), officialName(context, model, Build.DEVICE.orEmpty()))
        val json = JSONObject().put("b", brand).put("m", model).put("n", name)
        hardwareId().takeIf(String::isNotEmpty)?.let { json.put("h", it) }
        return Base64.encodeToString(json.toString().toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** Название, которое производитель записал в прошивку. Не у всех оно есть и не всем доступно. */
    private fun marketName(): String {
        val get = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull() ?: return ""
        return MARKET_NAME_PROPERTIES.firstNotNullOfOrNull { key ->
            runCatching { get.invoke(null, key) as? String }.getOrNull()?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("unknown", true) }
        }.orEmpty()
    }

    /** Название из списка Google Play (assets/device_names.tsv, см. scripts/build-device-names.py). */
    private fun officialName(context: Context, model: String, device: String): String = runCatching {
        context.assets.open("device_names.tsv").bufferedReader().useLines { findPhoneName(it, model, device) }
    }.getOrDefault("")

    private fun hardwareId(): String = runCatching {
        val drm = MediaDrm(UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"))
        val id = try {
            drm.getPropertyByteArray(MediaDrm.PROPERTY_DEVICE_UNIQUE_ID)
        } finally {
            drm.close()
        }
        if (id.size < 8 || id.distinct().size < 4) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("MRTT-DEVICE-v1\u0000${Build.MODEL}\u0000".toByteArray())
        digest.digest(id).take(16).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }.getOrDefault("")

    private val MARKET_NAME_PROPERTIES = listOf(
        "ro.vendor.oplus.market.name", "ro.vendor.oplus.market.enname", "ro.oppo.market.name",
        "ro.product.marketname", "ro.product.vendor.marketname", "ro.product.odm.marketname",
        "ro.config.marketing_name", "ro.vivo.market.name", "ro.vivo.internet.name",
        "ro.vendor.asus.product.mkt_name", "ro.vendor.vivo.market.name", "ro.semc.product.name",
        "ro.product.nickname", "ro.config.devicename",
    )
}

/** Строка таблицы: модель, устройство, бренд, название. Совпавшее устройство важнее одной модели. */
internal fun findPhoneName(lines: Sequence<String>, model: String, device: String): String {
    if (model.isBlank()) return ""
    val byModel = linkedSetOf<String>()
    for (line in lines) {
        if (!line.startsWith(model, ignoreCase = true) || line.getOrNull(model.length) != '\t') continue
        val row = line.split('\t')
        if (row.size != 4) continue
        if (row[1].equals(device, ignoreCase = true)) return row[3]
        byModel += row[3]
    }
    // Одна модель у разных аппаратов: чужое название хуже, чем просто модель.
    return byModel.singleOrNull().orEmpty()
}

/** Точное название с брендом: «OnePlus 13R», «Samsung Galaxy S24 Ultra», «Google Pixel 9». */
internal fun phoneName(brand: String, model: String, market: String, official: String): String {
    val name = market.ifBlank { official }.ifBlank { model }.trim()
    return when {
        name.isEmpty() -> brand
        brand.isEmpty() || name.startsWith(brand, ignoreCase = true) -> name
        else -> "$brand $name"
    }
}

/** Бренд телефона; у операторских версий в BRAND стоит оператор, тогда берём производителя. */
internal fun phoneBrand(brand: String, manufacturer: String): String {
    phoneBrandStyle(brand)?.let { return it.title }
    phoneBrandStyle(manufacturer)?.let { return it.title }
    val junk = setOf("", "unknown", "generic", "android", "alps", "google_sdk")
    return listOf(brand, manufacturer).map(String::trim).firstOrNull { it.lowercase(Locale.ROOT) !in junk }.orEmpty()
        .replaceFirstChar { it.uppercase(Locale.ROOT) }
}

/** Вид значка: цвет плитки и рисунок логотипа, а без рисунка — название бренда. */
internal data class PhoneBrandStyle(val title: String, val tile: Long, val icon: Int = 0, val dark: Boolean = false)

private const val WHITE_TILE = 0xFFF5F5F7

private val PHONE_BRANDS: Map<String, PhoneBrandStyle> = mapOf(
    "samsung" to PhoneBrandStyle("Samsung", 0xFF1428A0, R.drawable.ic_brand_samsung),
    "xiaomi" to PhoneBrandStyle("Xiaomi", 0xFFFF6900, R.drawable.ic_brand_xiaomi),
    "redmi" to PhoneBrandStyle("Redmi", 0xFFE1251B),
    "poco" to PhoneBrandStyle("POCO", 0xFFFFD400, dark = true),
    "blackshark" to PhoneBrandStyle("Black Shark", 0xFF00A651),
    "huawei" to PhoneBrandStyle("Huawei", 0xFFE6002D, R.drawable.ic_brand_huawei),
    "honor" to PhoneBrandStyle("HONOR", WHITE_TILE, R.drawable.ic_brand_honor, dark = true),
    "oneplus" to PhoneBrandStyle("OnePlus", 0xFFF5010C, R.drawable.ic_brand_oneplus),
    "oppo" to PhoneBrandStyle("OPPO", 0xFF2D683D, R.drawable.ic_brand_oppo),
    "realme" to PhoneBrandStyle("realme", 0xFFFFC915, dark = true),
    "vivo" to PhoneBrandStyle("vivo", 0xFF415FFF, R.drawable.ic_brand_vivo),
    "iqoo" to PhoneBrandStyle("iQOO", 0xFFF7D300, dark = true),
    "google" to PhoneBrandStyle("Google", 0xFF4285F4, R.drawable.ic_brand_google),
    "motorola" to PhoneBrandStyle("Motorola", 0xFF5C92FA, R.drawable.ic_brand_motorola),
    "nokia" to PhoneBrandStyle("Nokia", 0xFF005AFF, R.drawable.ic_brand_nokia),
    "hmd" to PhoneBrandStyle("HMD", WHITE_TILE, dark = true),
    "sony" to PhoneBrandStyle("Sony", WHITE_TILE, R.drawable.ic_brand_sony, dark = true),
    "sonyericsson" to PhoneBrandStyle("Sony Ericsson", 0xFF7AB800),
    "asus" to PhoneBrandStyle("ASUS", 0xFF00539B, R.drawable.ic_brand_asus),
    "lg" to PhoneBrandStyle("LG", 0xFFA50034, R.drawable.ic_brand_lg),
    "lenovo" to PhoneBrandStyle("Lenovo", 0xFFE2231A, R.drawable.ic_brand_lenovo),
    "htc" to PhoneBrandStyle("HTC", 0xFF69B40F, R.drawable.ic_brand_htc),
    "meizu" to PhoneBrandStyle("Meizu", 0xFFFF4132, R.drawable.ic_brand_meizu),
    "tecno" to PhoneBrandStyle("TECNO", 0xFF1E6FFF),
    "infinix" to PhoneBrandStyle("Infinix", WHITE_TILE, dark = true),
    "itel" to PhoneBrandStyle("itel", 0xFFE60012),
    "zte" to PhoneBrandStyle("ZTE", 0xFF008ED3),
    "nubia" to PhoneBrandStyle("nubia", 0xFFE60012),
    "redmagic" to PhoneBrandStyle("REDMAGIC", 0xFFC8102E),
    "nothing" to PhoneBrandStyle("Nothing", WHITE_TILE, dark = true),
    "cmf" to PhoneBrandStyle("CMF", 0xFFFF5A1F),
    "tcl" to PhoneBrandStyle("TCL", 0xFFE60012),
    "alcatel" to PhoneBrandStyle("alcatel", 0xFF0090D6),
    "hisense" to PhoneBrandStyle("Hisense", 0xFF00A5A0),
    "sharp" to PhoneBrandStyle("SHARP", 0xFFE6000D),
    "panasonic" to PhoneBrandStyle("Panasonic", 0xFF0049AB, R.drawable.ic_brand_panasonic),
    "philips" to PhoneBrandStyle("Philips", 0xFF0B5ED7),
    "fairphone" to PhoneBrandStyle("Fairphone", 0xFF4495D1, R.drawable.ic_brand_fairphone),
    "blackberry" to PhoneBrandStyle("BlackBerry", WHITE_TILE, R.drawable.ic_brand_blackberry, dark = true),
    "cat" to PhoneBrandStyle("CAT", 0xFFFFCD11, R.drawable.ic_brand_caterpillar, dark = true),
    "kyocera" to PhoneBrandStyle("Kyocera", 0xFFDF0522, R.drawable.ic_brand_kyocera),
    "fujitsu" to PhoneBrandStyle("Fujitsu", 0xFFE60012, R.drawable.ic_brand_fujitsu),
    "razer" to PhoneBrandStyle("Razer", 0xFF44D62C, R.drawable.ic_brand_razer, dark = true),
    "leica" to PhoneBrandStyle("Leica", 0xFFE20612, R.drawable.ic_brand_leica),
    "acer" to PhoneBrandStyle("Acer", 0xFF6A9A12, R.drawable.ic_brand_acer),
    "hp" to PhoneBrandStyle("HP", 0xFF0096D6, R.drawable.ic_brand_hp),
    "dell" to PhoneBrandStyle("Dell", 0xFF007DB8, R.drawable.ic_brand_dell),
    "toshiba" to PhoneBrandStyle("Toshiba", 0xFFE60012, R.drawable.ic_brand_toshiba),
    "kodak" to PhoneBrandStyle("Kodak", 0xFFED0000, R.drawable.ic_brand_kodak),
    "zebra" to PhoneBrandStyle("Zebra", WHITE_TILE, R.drawable.ic_brand_zebra, dark = true),
    "nec" to PhoneBrandStyle("NEC", 0xFF1414A0, R.drawable.ic_brand_nec),
    "intel" to PhoneBrandStyle("Intel", 0xFF0071C5, R.drawable.ic_brand_intel),
    "msi" to PhoneBrandStyle("MSI", 0xFFE60012, R.drawable.ic_brand_msi),
    "vodafone" to PhoneBrandStyle("Vodafone", 0xFFE60000, R.drawable.ic_brand_vodafone),
    "orange" to PhoneBrandStyle("Orange", 0xFFFF7900, R.drawable.ic_brand_orange),
)

private val BRAND_ALIASES = mapOf(
    "lge" to "lg", "lgelectronics" to "lg", "hmdglobal" to "hmd", "caterpillar" to "cat", "bullittgrouplimited" to "cat",
    "hewlettpackard" to "hp", "tct" to "alcatel", "tecnomobile" to "tecno", "tecnomobilelimited" to "tecno",
    "infinixmobility" to "infinix", "infinixmobilitylimited" to "infinix", "itelmobile" to "itel",
    "itelmobilelimited" to "itel", "zebratechnologies" to "zebra", "pixel" to "google", "moto" to "motorola",
    "vivoiqoo" to "iqoo", "nothingtechnology" to "nothing", "asustek" to "asus", "asusteknologies" to "asus",
)

/** null — бренд не из списка: значком будет его название. */
internal fun phoneBrandStyle(brand: String): PhoneBrandStyle? {
    val key = brand.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
    return PHONE_BRANDS[BRAND_ALIASES[key] ?: key]
}

/** Надпись на плитке: короткое название целиком, длинное — первым словом или двумя буквами. */
internal fun phoneBrandMark(title: String): String {
    val clean = title.trim()
    if (clean.length <= 9) return clean
    val first = clean.substringBefore(' ')
    return if (first.length in 3..9) first else clean.take(2).uppercase(Locale.ROOT)
}
