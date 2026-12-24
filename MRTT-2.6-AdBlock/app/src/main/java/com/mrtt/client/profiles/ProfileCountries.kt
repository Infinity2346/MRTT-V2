package com.mrtt.client

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.Locale

/** Страна по адресу сервера; пусто — узнать не удалось. */
internal suspend fun lookupCountry(address: String): String = withContext(Dispatchers.IO) {
    val host = PeerAddress.host(address.trim()).removeSurrounding("[", "]")
    if (host.isBlank()) return@withContext ""
    val ip = try { InetAddress.getByName(host) } catch (_: Exception) { return@withContext "" }
    if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || ip.isMulticastAddress)
        return@withContext ""
    val text = ip.hostAddress?.substringBefore('%') ?: return@withContext ""
    currentCoroutineContext().ensureActive()
    readCountry("https://ipapi.co/$text/country/") { it.openConnection() as HttpURLConnection }
        .ifEmpty { readCountry("https://api.country.is/$text") { it.openConnection() as HttpURLConnection } }
}

/** Страна, из которой выходит интернет подключённого VPN: при каскаде это страна выхода. */
private suspend fun lookupExitCountry(): String = withContext(Dispatchers.IO) {
    readCountry("https://ipapi.co/country/") { TunnelHttpConnection(it) }
        .ifEmpty { readCountry("https://api.country.is/") { TunnelHttpConnection(it) } }
}

private fun readCountry(address: String, open: (URL) -> HttpURLConnection): String {
    var connection: HttpURLConnection? = null
    return try {
        connection = open(URL(address)).apply {
            connectTimeout = 3_000
            readTimeout = 3_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "MRTTAndroid/${BuildConfig.VERSION_NAME}")
        }
        if (connection.responseCode != 200) return ""
        val body = connection.inputStream.use { input ->
            val buffer = ByteArray(512)
            var size = 0
            while (size < buffer.size) {
                val count = input.read(buffer, size, buffer.size - size)
                if (count < 0) break
                size += count
            }
            String(buffer, 0, size, Charsets.UTF_8).trim()
        }
        countryCode(if (body.startsWith("{")) JSONObject(body).optString("country") else body)
    } catch (_: Exception) {
        ""
    } finally {
        connection?.disconnect()
    }
}

/** «nl» → «NL»; всё, что не страна, — пусто. */
internal fun countryCode(value: String): String =
    value.trim().uppercase(Locale.ROOT).takeIf { it.length == 2 && it in Locale.getISOCountries() }.orEmpty()

/** Страны из ссылки: вход и, при каскаде, выход. */
internal fun linkCountries(serverAccess: String): List<String> {
    val access = runCatching { JSONObject(serverAccess) }.getOrNull() ?: return emptyList()
    return listOf(countryCode(access.optString("cc")), countryCode(access.optString("xcc"))).filter { it.isNotEmpty() }.distinct()
}

internal fun linkExitCountry(serverAccess: String): String =
    countryCode(runCatching { JSONObject(serverAccess) }.getOrNull()?.optString("xcc").orEmpty())

/** Страны входа и выхода каждого профиля. Не узнали — профиль просто без флага. */
internal object ProfileCountries {
    private const val PREFS = "mrtt_countries"
    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    private const val RETRY_MS = 6L * 60 * 60 * 1000
    private val state = MutableStateFlow<Map<String, String>?>(null)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun entryKey(profile: ConnectionProfile) = "in:" + PeerAddress.host(profile.peer).lowercase(Locale.ROOT)
    private fun exitKey(id: String) = "out:$id"

    /** Ключ → «NL|когда узнали». */
    fun flow(context: Context): StateFlow<Map<String, String>?> {
        if (state.value == null) publish(context)
        return state
    }

    private fun publish(context: Context) {
        state.value = prefs(context).all.mapNotNull { (key, value) -> (value as? String)?.let { key to it } }.toMap()
    }

    private fun country(saved: Map<String, String>, key: String) = saved[key]?.substringBefore('|').orEmpty()

    /** Страны по порядку пути: вход, выход. Одна страна — если каскада нет. */
    fun route(saved: Map<String, String>, profile: ConnectionProfile): List<String> {
        val access = runCatching { JSONObject(profile.serverAccess) }.getOrNull()
        val entry = country(saved, entryKey(profile)).ifEmpty { countryCode(access?.optString("cc").orEmpty()) }
        val exit = country(saved, exitKey(profile.id)).ifEmpty { countryCode(access?.optString("xcc").orEmpty()) }
        return listOf(entry, exit).filter { it.isNotEmpty() }.distinct()
    }

    /** Страна выхода этого же доступа, если он есть и на телефоне владельца: она уходит в ссылку для друга. */
    fun exitOf(context: Context, profiles: List<ConnectionProfile>, password: String, host: String): String {
        val saved = flow(context).value.orEmpty()
        val wanted = PeerAddress.host(host).lowercase(Locale.ROOT)
        return profiles.filter { it.password == password && PeerAddress.host(it.peer).lowercase(Locale.ROOT) == wanted }
            .firstNotNullOfOrNull { country(saved, exitKey(it.id)).takeIf(String::isNotEmpty) }.orEmpty()
    }

    private fun save(context: Context, key: String, country: String) {
        prefs(context).edit().putString(key, "$country|${System.currentTimeMillis()}").apply()
        publish(context)
    }

    /** Узнаёт страны входа. Повторяется раз в неделю: сервер мог переехать. */
    suspend fun refresh(context: Context, profiles: List<ConnectionProfile>) {
        val known = profiles.mapTo(HashSet()) { exitKey(it.id) } + profiles.map(::entryKey)
        val saved = flow(context).value.orEmpty()
        (saved.keys - known).takeIf { it.isNotEmpty() && profiles.isNotEmpty() }?.let { gone ->
            prefs(context).edit().apply { gone.forEach(::remove) }.apply()
            publish(context)
        }
        for (profile in profiles.distinctBy(::entryKey)) {
            val key = entryKey(profile)
            val old = saved[key]
            val age = System.currentTimeMillis() - (old?.substringAfter('|')?.toLongOrNull() ?: 0L)
            val linked = linkCountries(profile.serverAccess).firstOrNull().orEmpty()
            if (old == null && linked.isNotEmpty()) {
                save(context, key, linked)
                continue
            }
            val fresh = if (country(saved, key).isEmpty()) RETRY_MS else WEEK_MS
            if (old != null && age in 0 until fresh) continue
            try {
                val found = lookupCountry(profile.peer)
                // Не ответили — остаётся прежний флаг.
                save(context, key, found.ifEmpty { country(saved, key) })
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    /** После подключения: каскад мог сменить страну выхода. */
    suspend fun refreshExit(context: Context, profileId: String) {
        if (profileId.isBlank()) return
        val found = lookupExitCountry()
        if (found.isNotEmpty()) save(context, exitKey(profileId), found)
    }
}
