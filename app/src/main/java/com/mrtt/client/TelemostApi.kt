package com.mrtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal data class TelemostConference(
    val id: String,
    val uri: String,
    val expirationTime: String = "",
    val accountLabel: String = "",
)

internal object TelemostApi {
    private const val API_USERS_ME = "https://cloud-api.yandex.ru/telemost_front/v2/telemost/users/me"
    private const val API_CONFERENCES =
        "https://cloud-api.yandex.ru/telemost_front/v2/telemost/conferences?next_gen_media_platform_allowed=true"
    private const val ORIGIN = "https://telemost.yandex.ru"
    private const val REFERER = "https://telemost.yandex.ru/"
    private const val CLIENT_VERSION = "196.1.0"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

    private val AUTH_COOKIE_NAMES = setOf(
        "Session_id",
        "sessionid2",
        "sessar",
        "L",
        "yandex_login",
        "yp",
        "ys",
        "i",
        "yandexuid",
    )

    private val TELEMOST_ID_REGEX = Regex("^[0-9]{6,32}$")

    fun parseRoomId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val cleaned = trimmed
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')

        val candidate = when {
            cleaned.startsWith("telemost.yandex.ru/j/", ignoreCase = true) ->
                cleaned.substring("telemost.yandex.ru/j/".length)
            cleaned.startsWith("telemost.360.yandex.ru/j/", ignoreCase = true) ->
                cleaned.substring("telemost.360.yandex.ru/j/".length)
            cleaned.startsWith("telemost.yandex.by/j/", ignoreCase = true) ->
                cleaned.substring("telemost.yandex.by/j/".length)
            cleaned.startsWith("telemost.yandex.kz/j/", ignoreCase = true) ->
                cleaned.substring("telemost.yandex.kz/j/".length)
            cleaned.contains("/j/") -> {
                val host = cleaned.substringBefore("/j/").lowercase()
                val okHost = host.endsWith(".yandex.ru") ||
                    host.endsWith(".yandex.by") ||
                    host.endsWith(".yandex.kz") ||
                    host.endsWith(".yandex.com")
                if (!okHost) return null
                cleaned.substringAfter("/j/")
            }
            else -> cleaned
        }

        val id = candidate.substringBefore('/').trim()
        return id.takeIf { TELEMOST_ID_REGEX.matches(it) }
    }

    fun formatRoomUrl(id: String): String = "https://telemost.yandex.ru/j/$id"

    fun mergeYandexCookies(vararg sources: String?): String {
        val map = linkedMapOf<String, String>()
        for (source in sources) {
            if (source.isNullOrBlank()) continue
            for (part in source.split(';')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val key = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (key in AUTH_COOKIE_NAMES && value.isNotEmpty()) {
                    map[key] = value
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun hasSessionCookie(cookies: String): Boolean {
        if (cookies.isBlank()) return false
        val parts = cookies.split(';').map { it.trim() }
        return parts.any { it.startsWith("Session_id=") && it.length > "Session_id=".length + 4 }
    }

    /**
     * Creates a live Yandex Telemost conference (~24h lifetime) directly via Yandex API
     * using personal session cookies, without joining or ending the call in UI.
     */
    suspend fun createConference(cookies: String): TelemostConference = withContext(Dispatchers.IO) {
        val cleanCookie = cookies.trim()
        if (!hasSessionCookie(cleanCookie)) {
            throw IOException("Нет активной сессии Яндекса — выполните вход заново")
        }
        val instanceId = UUID.randomUUID().toString()

        // Step 1: Resolve numeric X-Uid via users/me.
        val meBody = httpRequest(
            method = "GET",
            urlString = API_USERS_ME,
            headers = mapOf(
                "Cookie" to cleanCookie,
                "Origin" to ORIGIN,
                "Referer" to REFERER,
                "Accept" to "application/json",
                "User-Agent" to USER_AGENT,
                "Client-Instance-Id" to instanceId,
                "X-Telemost-Client-Version" to CLIENT_VERSION,
            ),
            body = null,
        )
        val meJson = JSONObject(meBody)
        val uid = meJson.opt("uid")?.toString()?.trim().orEmpty()
        if (uid.isEmpty() || uid == "null") {
            throw IOException("Яндекс не вернул uid — войдите в аккаунт повторно")
        }
        val accountLabel = meJson.optString("display_name").ifBlank {
            meJson.optString("login")
        }.trim()

        // Step 2: Create the conference without joining the room in UI.
        val createBody = httpRequest(
            method = "POST",
            urlString = API_CONFERENCES,
            headers = mapOf(
                "Cookie" to cleanCookie,
                "X-Uid" to uid,
                "Origin" to ORIGIN,
                "Referer" to REFERER,
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to USER_AGENT,
                "Client-Instance-Id" to instanceId,
                "Idempotency-Key" to UUID.randomUUID().toString(),
                "X-Telemost-Client-Version" to CLIENT_VERSION,
            ),
            body = "{}",
        )
        val createJson = JSONObject(createBody)
        val uri = createJson.optString("uri").trim()
        val id = parseRoomId(uri)
            ?: throw IOException("Яндекс Телемост вернул некорректную ссылку: $uri")
        val expiration = createJson.optString("expiration_time").trim()
        TelemostConference(
            id = id,
            uri = formatRoomUrl(id),
            expirationTime = expiration,
            accountLabel = accountLabel,
        )
    }

    private fun httpRequest(
        method: String,
        urlString: String,
        headers: Map<String, String>,
        body: String?,
    ): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code: ${text.take(200)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}
