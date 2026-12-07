package com.mrtt.client

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Extracts a Yandex OAuth access token from either the token itself or the
 * verification URL returned by the browser. OAuth material is never logged. */
internal fun extractYandexAccessToken(input: String): String? {
    val value = input.trim()
    if (value.isEmpty() || value.length > MAX_OAUTH_INPUT_LENGTH) return null

    val candidate = if (value.startsWith("https://", ignoreCase = true) ||
        value.startsWith("http://", ignoreCase = true)
    ) {
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            !uri.host.equals("oauth.yandex.ru", ignoreCase = true) ||
            uri.path != "/verification_code"
        ) return null
        val query = value.substringBefore('#').substringAfter('?', "")
        val fragment = value.substringAfter('#', "")
        listOf(query, fragment)
            .asSequence()
            .flatMap(::queryPairs)
            .firstOrNull { (key, _) -> key.equals("access_token", ignoreCase = true) }
            ?.second
    } else if (value.startsWith('#') || value.startsWith('?') ||
        Regex("(?i)(?:^|[&#?;])access_token=").containsMatchIn(value)
    ) {
        queryPairs(value.removePrefix("#").removePrefix("?"))
            .firstOrNull { (key, _) -> key.equals("access_token", ignoreCase = true) }
            ?.second
    } else {
        value
    } ?: return null

    return candidate?.trim()?.takeIf(::isUsableYandexToken)
}

private fun queryPairs(raw: String): Sequence<Pair<String, String>> = sequence {
    for (part in raw.split('&', ';')) {
        val separator = part.indexOf('=')
        if (separator <= 0) continue
        val key = decodeFormComponent(part.substring(0, separator)) ?: continue
        val value = decodeFormComponent(part.substring(separator + 1)) ?: continue
        yield(key to value)
    }
}

private fun decodeFormComponent(value: String): String? = runCatching {
    URLDecoder.decode(value, StandardCharsets.UTF_8.name())
}.getOrNull()

private fun isUsableYandexToken(token: String): Boolean =
    token.length in MIN_OAUTH_TOKEN_LENGTH..MAX_OAUTH_INPUT_LENGTH &&
        token.none { it.isWhitespace() || it.isISOControl() }

private const val MIN_OAUTH_TOKEN_LENGTH = 16
private const val MAX_OAUTH_INPUT_LENGTH = 8_192
