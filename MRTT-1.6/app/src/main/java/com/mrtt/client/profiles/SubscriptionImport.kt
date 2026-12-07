package com.mrtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

data class ParsedRemoteSubscription(
    val profiles: List<ConnectionProfile>,
    val subscriptionName: String? = null,
    val description: String = "",
    val trafficUsedMb: Double = 0.0,
    val trafficLimitMb: Double = 0.0,
    val updatedAt: String = "",
    val version: Int = 0
)

object SubscriptionImport {

    private val FOREIGN_PROTOCOLS = setOf(
        "vless", "vmess", "trojan", "ss", "shadowsocks", "ssr",
        "hysteria", "hysteria2", "hy2", "tuic", "wireguard", "wg",
        "socks", "socks5", "http", "https", "direct", "block", "dns",
        "selector", "urltest", "ssh", "naive", "anytls", "mieru"
    )

    fun isHttpSubscriptionUrl(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any(Char::isWhitespace)) return false
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        return runCatching { !URL(trimmed).host.isNullOrBlank() }.getOrDefault(false)
    }

    /**
     * Извлекает HTTP/HTTPS ссылки подписок, если весь ввод состоит только из них
     * (и пустых строк / комментариев `#`). Если в тексте уже лежат `mrtt://` или
     * Base64-конфиги — возвращает пустой список, чтобы распарсить локально.
     */
    fun extractHttpSubscriptionUrls(text: String): List<String> {
        val lines = text.lineSequence()
            .map { it.trim().removePrefix("\uFEFF") }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) return emptyList()
        if (!lines.all(::isHttpSubscriptionUrl)) return emptyList()
        return lines.distinct()
    }

    fun defaultSubscriptionNameForUrl(url: String): String {
        val host = runCatching { URL(url.trim()).host.orEmpty().trim() }.getOrDefault("")
        return if (host.isNotBlank()) "Подписка $host" else "Подписка MRTT"
    }

    suspend fun fetch(url: String): Result<ParsedRemoteSubscription> = withContext(Dispatchers.IO) {
        try {
            var currentUrl = url.trim()
            if (!isHttpSubscriptionUrl(currentUrl)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Адрес подписки должен начинаться с http:// или https://")
                )
            }
            var redirects = 0
            var conn: HttpURLConnection
            while (true) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 20_000
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                    setRequestProperty("User-Agent", "MRTT/1.6 (Android; Subscription)")
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    conn.disconnect()
                    if (location.isEmpty() || redirects >= 5) {
                        return@withContext Result.failure(IllegalStateException("HTTP $code"))
                    }
                    val resolved = URL(URL(currentUrl), location).toString()
                    if (!isHttpSubscriptionUrl(resolved)) {
                        return@withContext Result.failure(
                            IllegalArgumentException("Перенаправление на неподдерживаемую схему")
                        )
                    }
                    currentUrl = resolved
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    return@withContext Result.failure(IllegalStateException("HTTP $code"))
                }
                break
            }

            val profileTitleHeader = (
                conn.getHeaderField("Profile-Title")
                    ?: conn.getHeaderField("profile-title")
                )?.let(::decodeHeaderTitle)
            val userInfoHeader = conn.getHeaderField("Subscription-Userinfo")
                ?: conn.getHeaderField("subscription-userinfo")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()

            val fallbackName = profileTitleHeader?.takeIf { it.isNotBlank() }
                ?: defaultSubscriptionNameForUrl(currentUrl)
            val parsed = parsePayload(
                rawText = body,
                userInfoHeader = userInfoHeader,
                fallbackName = fallbackName,
            ) ?: return@withContext Result.failure(
                IllegalArgumentException("В подписке не найдено ни одного конфига MRTT")
            )
            if (parsed.profiles.isEmpty()) {
                return@withContext Result.failure(
                    IllegalArgumentException("В подписке нет профилей MRTT")
                )
            }
            Result.success(parsed)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun parsePayload(
        rawText: String,
        userInfoHeader: String? = null,
        fallbackName: String? = null,
    ): ParsedRemoteSubscription? {
        val trimmed = rawText.removePrefix("\uFEFF").trim()
        if (trimmed.isEmpty()) return null

        val headerTraffic = parseSubscriptionUserinfo(userInfoHeader)

        // Список ссылок любой подписки (vless, vmess, trojan, ss, hysteria2, mrtt…):
        // сохраняем только MRTT, чужие протоколы безопасно пропускаем.
        if (trimmed.any(Char::isWhitespace) || !trimmed.startsWith(LegacyMrttLink.SCHEME, ignoreCase = true)) {
            mrttLinks(trimmed, headerTraffic, fallbackName)?.let { return it }
        }
        if (trimmed.startsWith(LegacyMrttLink.SUBSCRIPTION_SCHEME, ignoreCase = true)) {
            val sub = LegacyMrttLink.importSubscription(trimmed) ?: return null
            return sub.copy(
                subscriptionName = sub.subscriptionName?.takeIf { it.isNotBlank() } ?: fallbackName,
                trafficUsedMb = if (sub.trafficUsedMb > 0.0) sub.trafficUsedMb else headerTraffic.first,
                trafficLimitMb = if (sub.trafficLimitMb > 0.0) sub.trafficLimitMb else headerTraffic.second,
            )
        }
        if (trimmed.startsWith(LegacyMrttLink.SCHEME, ignoreCase = true)) {
            val profile = LegacyMrttLink.importProfile(trimmed) ?: return null
            return ParsedRemoteSubscription(
                profiles = listOf(profile),
                subscriptionName = fallbackName?.takeIf { it.isNotBlank() } ?: profile.name,
                trafficUsedMb = headerTraffic.first,
                trafficLimitMb = headerTraffic.second,
            )
        }

        var jsonStr = trimmed
        if (!trimmed.startsWith("[") && !trimmed.startsWith("{")) {
            decodeBase64Flexible(trimmed)?.let { decodedText ->
                jsonStr = decodedText.removePrefix("\uFEFF").trim()
            }
            if (!jsonStr.startsWith("[") && !jsonStr.startsWith("{")) {
                mrttLinks(jsonStr, headerTraffic, fallbackName)?.let { return it }
            }
        }

        var description = ""
        var trafficUsed = headerTraffic.first
        var trafficLimit = headerTraffic.second
        var updatedAt = ""
        var version = 0
        var suggestedName: String? = fallbackName?.takeIf { it.isNotBlank() }

        if (jsonStr.startsWith("{")) {
            try {
                val root = JSONObject(jsonStr)
                val jsonName = root.optString("subscriptionName", root.optString("groupName", root.optString("name", ""))).trim()
                if (jsonName.isNotEmpty()) suggestedName = jsonName
                description = root.optString("description", root.optString("info", ""))
                val jsonUsed = root.optDouble("trafficUsedMb", root.optDouble("trafficMb", -1.0))
                if (jsonUsed >= 0.0) trafficUsed = jsonUsed
                val jsonLimit = root.optDouble("trafficLimitMb", root.optDouble("trafficLimit", -1.0))
                if (jsonLimit >= 0.0) trafficLimit = jsonLimit
                updatedAt = root.optString("updatedAt", root.optString("updated", ""))
                version = root.optInt("version", 0)

                val array = root.optJSONArray("profiles")
                    ?: root.optJSONArray("servers")
                    ?: root.optJSONArray("links")
                if (array != null) {
                    val profiles = parseProfileArray(array)
                    if (profiles.isNotEmpty()) {
                        return ParsedRemoteSubscription(
                            profiles = profiles,
                            subscriptionName = suggestedName,
                            description = description,
                            trafficUsedMb = trafficUsed,
                            trafficLimitMb = trafficLimit,
                            updatedAt = updatedAt,
                            version = version
                        )
                    }
                } else {
                    // Одиночный JSON-объект профиля MRTT
                    parseProfileObject(root)?.let { single ->
                        return ParsedRemoteSubscription(
                            profiles = listOf(single),
                            subscriptionName = suggestedName ?: single.name,
                            description = description,
                            trafficUsedMb = trafficUsed,
                            trafficLimitMb = trafficLimit,
                            updatedAt = updatedAt,
                            version = version
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (jsonStr.startsWith("[")) {
            try {
                val array = JSONArray(jsonStr)
                if (array.length() > 0) {
                    val first = array.optJSONObject(0)
                    val gName = first?.optString("groupName", "")?.trim().orEmpty()
                    if (gName.isNotBlank()) suggestedName = gName
                }
                val profiles = parseProfileArray(array)
                if (profiles.isNotEmpty()) {
                    return ParsedRemoteSubscription(
                        profiles = profiles,
                        subscriptionName = suggestedName,
                        description = description,
                        trafficUsedMb = trafficUsed,
                        trafficLimitMb = trafficLimit,
                        updatedAt = updatedAt,
                        version = version
                    )
                }
            } catch (_: Exception) {
            }
        }

        return null
    }

    /** MRTT-профили из текста со ссылками по строкам; null, если ни одной ссылки MRTT нет. */
    internal fun mrttLinks(
        text: String,
        headerTraffic: Pair<Double, Double> = 0.0 to 0.0,
        fallbackName: String? = null,
    ): ParsedRemoteSubscription? {
        val profiles = mutableListOf<ConnectionProfile>()
        var name: String? = null
        var inlineUsed = headerTraffic.first
        var inlineLimit = headerTraffic.second

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("//")) {
                val meta = line.trimStart('#', '/').trim()
                if (meta.startsWith("profile-title:", ignoreCase = true)) {
                    decodeHeaderTitle(meta.substringAfter(':'))?.let { title ->
                        if (title.isNotBlank() && name == null) name = title
                    }
                } else if (meta.startsWith("subscription-userinfo:", ignoreCase = true)) {
                    val parsedInfo = parseSubscriptionUserinfo(meta.substringAfter(':'))
                    if (parsedInfo.first > 0.0 || parsedInfo.second > 0.0) {
                        inlineUsed = parsedInfo.first
                        inlineLimit = parsedInfo.second
                    }
                }
                continue
            }

            // Если строка начинается с mrtt:// или mrttsub:// — передаём целиком (чтобы #Имя с пробелами не резалось).
            if (line.startsWith(LegacyMrttLink.SUBSCRIPTION_SCHEME, ignoreCase = true)) {
                LegacyMrttLink.importSubscription(line)?.let {
                    profiles += it.profiles
                    if (name == null && !it.subscriptionName.isNullOrBlank()) name = it.subscriptionName
                    continue
                }
            }
            if (line.startsWith(LegacyMrttLink.SCHEME, ignoreCase = true)) {
                LegacyMrttLink.importProfile(line)?.let {
                    profiles += it
                    continue
                }
            }

            // Иначе разбиваем строку по пробелам и ищем токены mrtt:// или mrttsub://
            for (token in line.split(' ', '\t')) {
                val clean = token.trim()
                when {
                    clean.startsWith(LegacyMrttLink.SUBSCRIPTION_SCHEME, ignoreCase = true) ->
                        LegacyMrttLink.importSubscription(clean)?.let {
                            profiles += it.profiles
                            if (name == null && !it.subscriptionName.isNullOrBlank()) name = it.subscriptionName
                        }
                    clean.startsWith(LegacyMrttLink.SCHEME, ignoreCase = true) ->
                        LegacyMrttLink.importProfile(clean)?.let(profiles::add)
                }
            }
        }
        if (profiles.isEmpty()) return null
        val resolvedName = name
            ?: fallbackName?.takeIf { it.isNotBlank() }
            ?: profiles.singleOrNull()?.name
        return ParsedRemoteSubscription(
            profiles = profiles,
            subscriptionName = resolvedName,
            trafficUsedMb = inlineUsed,
            trafficLimitMb = inlineLimit,
        )
    }

    internal fun decodeBase64Flexible(input: String): String? {
        val compact = buildString(input.length) {
            for (c in input) {
                if (!c.isWhitespace()) append(c)
            }
        }
        if (compact.length < 8) return null
        val normalizedUrlSafe = compact.replace('+', '-').replace('/', '_').trimEnd('=')
        val padded = when (normalizedUrlSafe.length % 4) {
            2 -> "$normalizedUrlSafe=="
            3 -> "$normalizedUrlSafe="
            0 -> normalizedUrlSafe
            else -> return null
        }
        val bytes = runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val str = String(bytes, Charsets.UTF_8)
        // Отсекаем случайный бинарный мусор с обилием управляющих символов.
        val badChars = str.count { it == '\uFFFD' || (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') }
        if (badChars > str.length / 10) return null
        return str
    }

    private fun decodeHeaderTitle(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("base64:", ignoreCase = true)) {
            val b64 = trimmed.substringAfter(':').trim()
            return decodeBase64Flexible(b64)?.trim()?.take(100)?.takeIf { it.isNotBlank() }
        }
        return runCatching { URLDecoder.decode(trimmed, "UTF-8") }
            .getOrDefault(trimmed)
            .trim()
            .take(100)
            .takeIf { it.isNotBlank() }
    }

    internal fun parseSubscriptionUserinfo(header: String?): Pair<Double, Double> {
        if (header.isNullOrBlank()) return 0.0 to 0.0
        var upload = 0L
        var download = 0L
        var total = 0L
        for (part in header.split(';')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim().lowercase()
            val value = part.substring(idx + 1).trim().toLongOrNull() ?: continue
            when (key) {
                "upload" -> upload = value.coerceAtLeast(0L)
                "download" -> download = value.coerceAtLeast(0L)
                "total" -> total = value.coerceAtLeast(0L)
            }
        }
        val mb = 1024.0 * 1024.0
        return ((upload + download) / mb) to (total / mb)
    }

    private fun parseProfileArray(array: JSONArray): List<ConnectionProfile> {
        val list = mutableListOf<ConnectionProfile>()
        for (i in 0 until array.length()) {
            val link = array.opt(i) as? String
            if (link != null) {
                when {
                    link.trim().startsWith(LegacyMrttLink.SUBSCRIPTION_SCHEME, ignoreCase = true) ->
                        LegacyMrttLink.importSubscription(link)?.let { list += it.profiles }
                    link.trim().startsWith(LegacyMrttLink.SCHEME, ignoreCase = true) ->
                        LegacyMrttLink.importProfile(link)?.let(list::add)
                }
                continue
            }
            val jsonObj = array.optJSONObject(i) ?: continue
            parseProfileObject(jsonObj)?.let { list.add(it) }
        }
        return list
    }

    private fun parseProfileObject(jsonObj: JSONObject): ConnectionProfile? {
        // Если элемент массива содержит ссылку link/uri/url — берём только mrtt:// или mrttsub://.
        val embeddedLink = jsonObj.optString("link", jsonObj.optString("uri", jsonObj.optString("url", ""))).trim()
        if (embeddedLink.isNotEmpty()) {
            val profile = LegacyMrttLink.importProfile(embeddedLink) ?: return null
            val customName = jsonObj.optString("name", "").trim().take(100)
            return if (customName.isNotEmpty()) profile.copy(name = customName) else profile
        }

        // Отсекаем объекты чужих протоколов (Clash/Sing-box/V2Ray outbounds).
        val proto = jsonObj.optString("type", jsonObj.optString("protocol", "")).trim().lowercase()
        if (proto.isNotEmpty() && proto != "mrtt") return null
        if (proto in FOREIGN_PROTOCOLS) return null

        val name = jsonObj.optString("name", "Imported").trim().ifBlank { "Imported" }.take(100)
        val peer = jsonObj.optString("peer", "").trim()
        if (peer.isBlank()) return null
        val hashes = jsonObj.optString("hashes", jsonObj.optString("vkHashes", ""))
        val workers = jsonObj.optInt("workers", jsonObj.optInt("workersPerHash", 9)).coerceIn(1, 100)
        val port = jsonObj.optInt("port", jsonObj.optInt("listenPort", 9000)).coerceIn(1, 65535)
        val pass = jsonObj.optString("password", jsonObj.optString("pass", ""))
        val traffic = jsonObj.optDouble("trafficMb", jsonObj.optDouble("trafficUsedMb", 0.0))
        return ConnectionProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            peer = peer,
            vkHashes = hashes,
            workersPerHash = workers,
            listenPort = port,
            password = pass,
            trafficMb = traffic.coerceAtLeast(0.0),
            groupId = "",
            useGlobalHashes = hashes.isBlank(),
            diagKey = jsonObj.optString("diagKey", jsonObj.optString("dk", "")).trim()
        )
    }
}
