package com.mrtt.client.ui

import org.json.JSONObject
import java.util.Locale

internal val PROVIDER_ACCOUNT_ID_REGEX = Regex("[A-Za-z0-9_-]{1,64}")
internal const val MAX_ACCOUNT_LABEL_LENGTH = 64
internal const val ACCOUNT_LABELS_SEPARATOR = "---MRTT-LABELS---"

private val CYRILLIC_TO_LATIN = mapOf(
    'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "e",
    'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m",
    'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
    'ф' to "f", 'х' to "h", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch",
    'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya",
    'і' to "i", 'ї' to "yi", 'є' to "ye", 'ґ' to "g", 'ў' to "u",
)

internal fun sanitizeAccountLabel(raw: String): String =
    raw.filterNot { it.code < 0x20 || it.code == 0x7f }
        .trim()
        .take(MAX_ACCOUNT_LABEL_LENGTH)

internal fun displayAccountName(id: String, labels: Map<String, String>): String =
    labels[id]?.let(::sanitizeAccountLabel)?.takeIf(String::isNotEmpty) ?: id

internal fun hasDuplicateAccountLabel(
    provider: String,
    rawLabel: String,
    accounts: Map<String, String>,
    labels: Map<String, String>,
    excludeId: String? = null,
): Boolean {
    val needle = sanitizeAccountLabel(rawLabel)
    if (needle.isEmpty()) return false
    return accounts.any { (id, accProvider) ->
        accProvider == provider &&
            id != excludeId &&
            displayAccountName(id, labels).equals(needle, ignoreCase = true)
    }
}

internal fun suggestNextAccountLabel(
    provider: String,
    accounts: Map<String, String>,
    labels: Map<String, String>,
): String {
    var index = accounts.values.count { it == provider } + 1
    while (index < 10_000) {
        val candidate = "$index аккаунт"
        if (!hasDuplicateAccountLabel(provider, candidate, accounts, labels)) return candidate
        index++
    }
    return "${index} аккаунт"
}

/**
 * Преобразует произвольное название аккаунта (включая кириллицу и пробелы,
 * например «1 аккаунт», «второй аккаунт») в безопасный уникальный ID сервера
 * формата [A-Za-z0-9_-]{1,64}. Если пользователь уже ввёл свободный ASCII ID,
 * он сохраняется без изменений.
 */
internal fun deriveServerAccountId(
    provider: String,
    rawLabel: String,
    existingIds: Set<String>,
): String {
    val label = sanitizeAccountLabel(rawLabel)
    if (PROVIDER_ACCOUNT_ID_REGEX.matches(label) && label !in existingIds) {
        return label
    }
    val prefix = if (provider == "vk" || provider == "ok") provider else "max"
    val slugBuilder = StringBuilder(label.length + 8)
    var lastDash = false
    for (ch in label.lowercase(Locale.ROOT)) {
        val mapped = CYRILLIC_TO_LATIN[ch]
        if (mapped != null) {
            if (mapped.isNotEmpty()) {
                slugBuilder.append(mapped)
                lastDash = false
            }
        } else if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_') {
            slugBuilder.append(ch)
            lastDash = false
        } else if (!lastDash && slugBuilder.isNotEmpty()) {
            slugBuilder.append('-')
            lastDash = true
        }
    }
    val slug = slugBuilder.toString().trim('-', '_').ifEmpty { "account" }
    val withPrefix = if (slug == prefix || slug.startsWith("$prefix-") || slug.startsWith("${prefix}_")) {
        slug
    } else {
        "$prefix-$slug"
    }
    val base = withPrefix.take(56).trimEnd('-', '_').ifEmpty { "$prefix-account" }
    if (base !in existingIds) return base
    var suffix = 2
    while (suffix < 10_000) {
        val candidate = "$base-$suffix"
        if (candidate !in existingIds) return candidate
        suffix++
    }
    return "$prefix-${System.currentTimeMillis() % 1_000_000_000L}"
}

internal fun parseAccountLabelsJson(raw: String): Map<String, String> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyMap()
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyMap()
    val out = linkedMapOf<String, String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (!PROVIDER_ACCOUNT_ID_REGEX.matches(key)) continue
        val rawValue = obj.opt(key) as? String ?: continue
        val clean = sanitizeAccountLabel(rawValue)
        if (clean.isNotEmpty() && clean != key) {
            out[key] = clean
        }
    }
    return out
}

internal fun parseAccountListOutput(raw: String): Pair<String, Map<String, String>> {
    val parts = raw.split(ACCOUNT_LABELS_SEPARATOR, limit = 2)
    val providersPart = parts[0].trim()
    val labels = if (parts.size == 2) parseAccountLabelsJson(parts[1]) else emptyMap()
    return providersPart to labels
}

internal fun buildAccountLabelsJson(labels: Map<String, String>, validIds: Set<String>? = null): String {
    val obj = JSONObject()
    for (key in labels.keys.sorted()) {
        if (!PROVIDER_ACCOUNT_ID_REGEX.matches(key)) continue
        if (validIds != null && key !in validIds) continue
        val clean = sanitizeAccountLabel(labels[key].orEmpty())
        if (clean.isNotEmpty() && clean != key) {
            obj.put(key, clean)
        }
    }
    return obj.toString()
}
