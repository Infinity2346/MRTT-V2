package com.mrtt.client.profiles

import android.content.Context
import com.mrtt.client.MrttConstants
import com.mrtt.client.SettingsStore
import com.mrtt.client.ui.utils.MRTT_LINK_SCHEME
import com.mrtt.client.ui.utils.decryptMrttPayload
import com.mrtt.client.ui.utils.encryptMrttPayload
import com.mrtt.client.ui.utils.format
import com.mrtt.client.ui.utils.parseMrttLink
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class ConnectionProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val link: String,
    val group: String = "",
    val subscriptionUrl: String = "",
)

internal data class Subscription(val name: String, val links: List<Pair<String, String>>)

internal const val SUBSCRIPTION_SCHEME = "mrttsub://"

private const val MAX_SUBSCRIPTION_BYTES = 2 * 1024 * 1024
private val TOKEN_SPLIT_REGEX = Regex("[\\s,;\"'<>`\\]\\[(){}]+")

internal fun encodeSubscription(subscription: Subscription): String {
    val links = JSONArray()
    subscription.links.forEach { (name, link) ->
        links.put(JSONObject().put("name", name).put("link", canonicalMrttLink(link) ?: link))
    }
    val payload = JSONObject().put("v", 1).put("name", subscription.name).put("links", links)
    return SUBSCRIPTION_SCHEME + encryptMrttPayload(payload.toString())
}

internal fun decodeSubscription(raw: String): Subscription? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith(SUBSCRIPTION_SCHEME, ignoreCase = true)) return null
    val encoded = trimmed.substring(SUBSCRIPTION_SCHEME.length).substringBefore('#').trim()
    val json = decryptMrttPayload(encoded) ?: return null
    val payload = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (payload.optInt("v") != 1) return null
    val array = payload.optJSONArray("links") ?: return null
    val links = (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        val rawLink = item.optString("link").trim()
        // В сабку пускаем только валидные mrtt-ссылки: это граница доверия для чужих сабок.
        val cleanLink = canonicalMrttLink(rawLink) ?: return@mapNotNull null
        val fallbackName = extractMrttRemark(rawLink) ?: "Ссылка ${index + 1}"
        item.optString("name").ifBlank { fallbackName } to cleanLink
    }
    if (links.isEmpty()) return null
    return Subscription(payload.optString("name").ifBlank { "Подписка" }, links)
}

internal fun canonicalMrttLink(raw: String): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith(MRTT_LINK_SCHEME, ignoreCase = true)) return null
    val withoutFragment = trimmed.substringBefore('#').trim()
    if (parseMrttLink(withoutFragment) == null) return null
    return MRTT_LINK_SCHEME + withoutFragment.substring(MRTT_LINK_SCHEME.length)
}

internal fun extractMrttRemark(raw: String): String? {
    val hashIndex = raw.indexOf('#')
    if (hashIndex < 0 || hashIndex == raw.lastIndex) return null
    val fragment = raw.substring(hashIndex + 1).trim()
    if (fragment.isEmpty()) return null
    return runCatching { URLDecoder.decode(fragment, "UTF-8") }
        .getOrDefault(fragment)
        .trim()
        .take(64)
        .takeIf { it.isNotEmpty() }
}

private fun tryDecodeBase64Text(raw: String): String? {
    val compact = raw.filterNot(Char::isWhitespace)
    if (compact.length < 16 || compact.contains("://")) return null
    val normalized = compact.replace('-', '+').replace('_', '/')
    val padded = when (normalized.length % 4) {
        0 -> normalized
        2 -> "$normalized=="
        3 -> "$normalized="
        else -> return null
    }
    val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull() ?: return null
    if (bytes.isEmpty() || bytes.size > MAX_SUBSCRIPTION_BYTES) return null
    val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull() ?: return null
    return text.takeIf { it.contains(MRTT_LINK_SCHEME, ignoreCase = true) || it.contains(SUBSCRIPTION_SCHEME, ignoreCase = true) }
}

internal fun decodeSubscriptionHeaderTitle(headerValue: String?): String? {
    val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val decoded = if (raw.startsWith("base64:", ignoreCase = true)) {
        val compact = raw.substring("base64:".length).trim().replace('-', '+').replace('_', '/')
        val padded = when (compact.length % 4) {
            0 -> compact
            2 -> "$compact=="
            3 -> "$compact="
            else -> compact
        }
        runCatching { Base64.getDecoder().decode(padded).toString(Charsets.UTF_8) }.getOrNull()
    } else {
        raw
    }
    return decoded?.trim()?.filterNot(Char::isISOControl)?.take(64)?.takeIf { it.isNotEmpty() }
}

/**
 * Extracts only valid MRTT profiles from a single link, mrttsub:// bundle, or mixed
 * plain-text / Base64 / JSON subscription containing other protocols (VLESS, Trojan, etc.).
 */
internal fun extractMrttProfiles(
    payload: String,
    defaultGroup: String = "",
    explicitName: String = "",
    subscriptionUrl: String = "",
): List<ConnectionProfile> {
    val trimmed = payload.trim()
    if (trimmed.isEmpty()) return emptyList()

    decodeSubscription(trimmed)?.let { sub ->
        val groupName = defaultGroup.ifBlank { sub.name }
        return sub.links.map { (linkName, link) ->
            ConnectionProfile(
                name = linkName,
                link = link,
                group = groupName,
                subscriptionUrl = subscriptionUrl,
            )
        }
    }

    if (!trimmed.contains('\n') && !trimmed.contains('\r') && !trimmed.contains(' ')) {
        canonicalMrttLink(trimmed)?.let { cleanLink ->
            val resolvedName = explicitName
                .ifBlank { extractMrttRemark(trimmed).orEmpty() }
                .ifBlank { defaultProfileName(cleanLink) }
            return listOf(
                ConnectionProfile(
                    name = resolvedName,
                    link = cleanLink,
                    group = defaultGroup,
                    subscriptionUrl = subscriptionUrl,
                ),
            )
        }
    }

    val decodedCandidate = tryDecodeBase64Text(trimmed)
    val sources = if (decodedCandidate != null) listOf(decodedCandidate, trimmed) else listOf(trimmed)
    val seenLinks = linkedSetOf<String>()
    val collected = mutableListOf<ConnectionProfile>()

    for (source in sources) {
        decodeSubscription(source)?.let { sub ->
            val groupName = defaultGroup.ifBlank { sub.name }
            for ((linkName, link) in sub.links) {
                if (seenLinks.add(link)) {
                    collected += ConnectionProfile(
                        name = linkName,
                        link = link,
                        group = groupName,
                        subscriptionUrl = subscriptionUrl,
                    )
                }
            }
            if (collected.isNotEmpty()) return collected
        }

        for (rawLine in source.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith('#') || line.startsWith("//")) continue

            if (line.startsWith(SUBSCRIPTION_SCHEME, ignoreCase = true)) {
                val sub = decodeSubscription(line)
                if (sub != null) {
                    val groupName = defaultGroup.ifBlank { sub.name }
                    for ((linkName, link) in sub.links) {
                        if (seenLinks.add(link)) {
                            collected += ConnectionProfile(
                                name = linkName,
                                link = link,
                                group = groupName,
                                subscriptionUrl = subscriptionUrl,
                            )
                        }
                    }
                    continue
                }
            }

            if (line.startsWith(MRTT_LINK_SCHEME, ignoreCase = true)) {
                val cleanLink = canonicalMrttLink(line)
                if (cleanLink != null && seenLinks.add(cleanLink)) {
                    val name = extractMrttRemark(line) ?: defaultProfileName(cleanLink)
                    collected += ConnectionProfile(
                        name = name,
                        link = cleanLink,
                        group = defaultGroup,
                        subscriptionUrl = subscriptionUrl,
                    )
                    continue
                }
            }

            for (token in line.split(TOKEN_SPLIT_REGEX)) {
                val candidate = token.trim()
                if (candidate.isEmpty()) continue
                if (candidate.startsWith(SUBSCRIPTION_SCHEME, ignoreCase = true)) {
                    val sub = decodeSubscription(candidate) ?: continue
                    val groupName = defaultGroup.ifBlank { sub.name }
                    for ((linkName, link) in sub.links) {
                        if (seenLinks.add(link)) {
                            collected += ConnectionProfile(
                                name = linkName,
                                link = link,
                                group = groupName,
                                subscriptionUrl = subscriptionUrl,
                            )
                        }
                    }
                } else if (candidate.startsWith(MRTT_LINK_SCHEME, ignoreCase = true)) {
                    val cleanLink = canonicalMrttLink(candidate) ?: continue
                    if (seenLinks.add(cleanLink)) {
                        val name = extractMrttRemark(candidate) ?: defaultProfileName(cleanLink)
                        collected += ConnectionProfile(
                            name = name,
                            link = cleanLink,
                            group = defaultGroup,
                            subscriptionUrl = subscriptionUrl,
                        )
                    }
                }
            }
        }
        if (collected.isNotEmpty()) break
    }
    return collected
}

internal fun defaultProfileName(link: String): String = parseMrttLink(link)?.host ?: "Профиль"

internal fun decodeConnectionProfilesJson(json: String): List<ConnectionProfile> {
    val array = runCatching { JSONArray(json.ifBlank { "[]" }) }.getOrElse { JSONArray() }
    return (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        val link = canonicalMrttLink(item.optString("link")) ?: item.optString("link").takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        ConnectionProfile(
            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = item.optString("name").ifBlank { defaultProfileName(link) },
            link = link,
            group = item.optString("group"),
            subscriptionUrl = item.optString("subscriptionUrl"),
        )
    }
}

private data class DownloadedSubscription(
    val body: String,
    val url: String,
    val title: String?,
)

internal class ProfileRepository(context: Context) {
    private val store = SettingsStore(context)

    val profiles: Flow<List<ConnectionProfile>> = store.connectionProfilesJson.map(::decodeConnectionProfilesJson)
    val activeId: Flow<String> = store.activeConnectionProfileId

    suspend fun current(): List<ConnectionProfile> = profiles.first()

    suspend fun import(raw: String, name: String = ""): Int? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
            val remote = runCatching { downloadSubscription(text) }.getOrNull() ?: return null
            val groupName = name.ifBlank { remote.title ?: subscriptionTitle(remote.url) }
            val incoming = extractMrttProfiles(
                payload = remote.body,
                defaultGroup = groupName,
                subscriptionUrl = remote.url,
            )
            if (incoming.isEmpty()) return null
            return mergeIncoming(incoming)
        }

        val httpUrls = text.lineSequence()
            .map(String::trim)
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .distinct()
            .toList()
        val localIncoming = extractMrttProfiles(
            payload = text,
            explicitName = name,
        )
        val remoteIncoming = mutableListOf<ConnectionProfile>()
        if (localIncoming.isEmpty() && httpUrls.isNotEmpty()) {
            for (url in httpUrls) {
                val remote = runCatching { downloadSubscription(url) }.getOrNull() ?: continue
                val groupName = remote.title ?: subscriptionTitle(remote.url)
                remoteIncoming += extractMrttProfiles(
                    payload = remote.body,
                    defaultGroup = groupName,
                    subscriptionUrl = remote.url,
                )
            }
        }
        val incoming = (localIncoming + remoteIncoming).distinctBy { it.link }
        if (incoming.isEmpty()) return null
        return mergeIncoming(incoming)
    }

    private suspend fun mergeIncoming(incoming: List<ConnectionProfile>): Int = withContext(NonCancellable) {
        val existing = current()
        val updatedExisting = existing.map { currentProfile ->
            val matching = incoming.firstOrNull { it.link == currentProfile.link && it.subscriptionUrl.isNotBlank() }
            if (matching != null && currentProfile.subscriptionUrl.isBlank()) {
                currentProfile.copy(
                    group = currentProfile.group.ifBlank { matching.group },
                    subscriptionUrl = matching.subscriptionUrl,
                )
            } else {
                currentProfile
            }
        }
        val fresh = incoming.filter { profile -> updatedExisting.none { it.link == profile.link } }
        save(updatedExisting + fresh)
        if (activeId.first().isEmpty()) {
            (fresh.firstOrNull() ?: incoming.firstOrNull()?.let { target ->
                (updatedExisting + fresh).firstOrNull { it.link == target.link }
            })?.let { activate(it) }
        }
        fresh.size
    }

    /** Refresh all HTTP(S) subscriptions, keeping only MRTT profiles and preserving existing IDs/names. */
    suspend fun refreshSubscriptions(): Pair<Int, Int> {
        val urls = current()
            .map { it.subscriptionUrl.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (urls.isEmpty()) return 0 to 0
        var refreshed = 0
        var failed = 0
        for (url in urls) {
            val downloaded = runCatching { downloadSubscription(url) }.getOrNull()
            if (downloaded == null) {
                failed++
                continue
            }
            val before = current()
            val old = before.filter { it.subscriptionUrl == url }
            val fallbackGroup = old.firstOrNull()?.group?.takeIf { it.isNotBlank() }
                ?: downloaded.title
                ?: subscriptionTitle(url)
            val parsed = extractMrttProfiles(
                payload = downloaded.body,
                defaultGroup = fallbackGroup,
                subscriptionUrl = url,
            )
            if (parsed.isEmpty()) {
                failed++
                continue
            }
            withContext(NonCancellable) {
                val otherLinks = before.filterNot { it.subscriptionUrl == url }.mapTo(hashSetOf()) { it.link }
                val replacement = parsed
                    .filterNot { it.link in otherLinks }
                    .map { incoming ->
                        val match = old.firstOrNull { it.link == incoming.link }
                        if (match != null) {
                            match.copy(
                                name = match.name.ifBlank { incoming.name },
                                group = match.group.ifBlank { incoming.group },
                                subscriptionUrl = url,
                            )
                        } else {
                            incoming
                        }
                    }
                val currentActiveId = activeId.first()
                val oldActive = old.firstOrNull { it.id == currentActiveId }
                val updated = before.filterNot { it.subscriptionUrl == url } + replacement
                save(updated)
                if (oldActive != null) {
                    val activeReplacement = replacement.firstOrNull { it.link == oldActive.link }
                    if (activeReplacement != null) {
                        activate(activeReplacement)
                    }
                }
            }
            refreshed++
        }
        return refreshed to failed
    }

    suspend fun rename(id: String, name: String) = withContext(NonCancellable) {
        save(current().map { if (it.id == id) it.copy(name = name.trim().ifBlank { it.name }) else it })
    }

    suspend fun delete(id: String) = withContext(NonCancellable) {
        val remaining = current().filterNot { it.id == id }
        save(remaining)
        val currentActive = activeId.first()
        if (currentActive == id || remaining.none { it.id == currentActive }) {
            store.clearActiveConnectionProfile()
        }
    }

    suspend fun activate(profile: ConnectionProfile) = withContext(NonCancellable) {
        store.activateConnectionProfile(profile.id, profile.link)
        // Транспорт берётся из ссылки; в ссылке его нет — VK.
        store.saveTransportMode(
            parseMrttLink(profile.link)?.transport?.ifEmpty { null } ?: MrttConstants.Transport.MODE_VK,
        )
    }

    suspend fun updateLink(id: String, link: String) = withContext(NonCancellable) {
        val updated = current().map { if (it.id == id) it.copy(link = link) else it }
        save(updated)
        if (activeId.first() == id) updated.firstOrNull { it.id == id }?.let { activate(it) }
    }

    suspend fun rememberTransport(transport: String) = withContext(NonCancellable) {
        val id = activeId.first()
        val profile = current().firstOrNull { it.id == id } ?: return@withContext
        val link = parseMrttLink(profile.link) ?: return@withContext
        if (link.transport == transport) return@withContext
        val rebuilt = runCatching { link.copy(transport = transport).format() }.getOrNull() ?: return@withContext
        save(current().map { if (it.id == id) it.copy(link = rebuilt) else it })
        store.activateConnectionProfile(id, rebuilt)
    }

    suspend fun migrateLegacy() {
        if (store.connectionProfilesMigrated()) return
        val existing = current()
        val legacy = store.legacyConnectionLinks()
            .filter { (_, link) -> parseMrttLink(link) != null && existing.none { it.link == link } }
            .map { (name, link) -> ConnectionProfile(name = name, link = link) }
        val combined = existing + legacy
        save(combined)
        if (activeId.first().isEmpty()) {
            val currentLink = store.mrttLink.first()
            combined.firstOrNull { it.link == currentLink }?.let { activate(it) }
                ?: legacy.firstOrNull()?.let { activate(it) }
        }
        store.markConnectionProfilesMigrated()
    }

    private fun subscriptionTitle(url: String): String =
        runCatching { URL(url).host.ifBlank { "Подписка" } }.getOrDefault("Подписка")

    private suspend fun downloadSubscription(rawUrl: String): DownloadedSubscription = withContext(Dispatchers.IO) {
        var currentUrl = URL(rawUrl.trim())
        repeat(5) {
            require(currentUrl.protocol.equals("http", true) || currentUrl.protocol.equals("https", true)) {
                "unsupported subscription scheme"
            }
            val connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "text/plain, application/json, */*")
                setRequestProperty("User-Agent", "MRTT-Android")
            }
            try {
                connection.connect()
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")?.trim().orEmpty()
                    require(location.isNotEmpty()) { "redirect without Location" }
                    currentUrl = URL(currentUrl, location)
                    return@repeat
                }
                require(code in 200..299) { "subscription http status $code" }
                val headerTitle = decodeSubscriptionHeaderTitle(
                    connection.getHeaderField("profile-title")
                        ?: connection.getHeaderField("Profile-Title"),
                )
                val body = connection.inputStream.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_SUBSCRIPTION_BYTES) { "subscription too large" }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().toString(Charsets.UTF_8).trim()
                }
                return@withContext DownloadedSubscription(
                    body = body,
                    url = rawUrl.trim(),
                    title = headerTitle,
                )
            } finally {
                connection.disconnect()
            }
        }
        error("too many subscription redirects")
    }

    private suspend fun save(list: List<ConnectionProfile>) {
        val array = JSONArray()
        val validIds = mutableSetOf<String>()
        list.forEach {
            validIds += it.id
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("link", it.link)
                    .put("group", it.group)
                    .put("subscriptionUrl", it.subscriptionUrl),
            )
        }
        store.saveConnectionProfilesJson(array.toString(), validIds)
    }
}
