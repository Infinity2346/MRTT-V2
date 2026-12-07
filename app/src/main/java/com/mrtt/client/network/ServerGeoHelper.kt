package com.mrtt.client.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object ServerGeoHelper {
    data class GeoInfo(val countryCode: String, val countryName: String, val flagEmoji: String)

    private val cache = ConcurrentHashMap<String, GeoInfo>()

    fun flagForCountryCode(code: String): String {
        val clean = code.trim().uppercase()
        if (clean.length != 2 || !clean[0].isLetter() || !clean[1].isLetter()) return "🌐"
        val first = Character.toChars(0x1F1E6 + (clean[0] - 'A'))
        val second = Character.toChars(0x1F1E6 + (clean[1] - 'A'))
        return String(first) + String(second)
    }

    suspend fun lookup(endpoint: String): GeoInfo? = withContext(Dispatchers.IO) {
        val host = endpoint.substringBefore(':').trim()
        if (host.isEmpty()) return@withContext null
        cache[host]?.let { return@withContext it }

        runCatching {
            val ip = InetAddress.getByName(host).hostAddress ?: host
            val conn = (URL("http://ip-api.com/json/$ip?fields=country,countryCode").openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val code = json.optString("countryCode", "")
                val name = json.optString("country", "")
                if (code.isBlank()) return@runCatching null
                val info = GeoInfo(code, name, flagForCountryCode(code))
                cache[host] = info
                info
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }
}
