package com.mrtt.client

import java.io.File
import java.net.URI

/**
 * Набор доменов в виде отсортированных 64-битных хешей. В списках рекламы сотни тысяч
 * строк: в HashSet они занимали десятки мегабайт, хеши — около трёх.
 */
internal class DomainHashes private constructor(private val hashes: LongArray) {
    val size: Int get() = hashes.size

    /** Есть ли в наборе часть строки, начиная с [from]. */
    fun has(domain: String, from: Int = 0): Boolean = hashes.isNotEmpty() && hashes.binarySearch(hash(domain, from)) >= 0

    /** С какого места [domain] совпал сам или его родительский домен; -1 — не совпал. */
    fun suffixStart(domain: String): Int {
        if (hashes.isEmpty()) return -1
        var from = 0
        while (true) {
            if (has(domain, from)) return from
            val dot = domain.indexOf('.', from)
            if (dot < 0) return -1
            from = dot + 1
        }
    }

    class Builder {
        private var items = LongArray(256)
        private var count = 0

        fun add(domain: String) {
            if (count == items.size) items = items.copyOf(count * 2)
            items[count++] = hash(domain, 0)
        }

        fun build(): DomainHashes {
            items.sort(0, count)
            var unique = 0
            for (i in 0 until count) if (unique == 0 || items[i] != items[unique - 1]) items[unique++] = items[i]
            return DomainHashes(items.copyOf(unique))
        }
    }

    companion object {
        fun of(domains: Iterable<String>) = Builder().apply { domains.forEach(::add) }.build()

        private fun hash(text: String, from: Int): Long {
            var value = -0x340d631b7bdddcdbL // FNV-1a, 64 бита
            for (i in from until text.length) value = (value xor text[i].code.toLong()) * 0x100000001b3L
            value = (value xor (value ushr 32)) * -0x61c8864680b583ebL
            return value xor (value ushr 29)
        }
    }
}

/**
 * Набор правил DNS-фильтра: точные домены, суффиксы («+.example.com» — домен и все поддомены)
 * и исключения («@@example.com»). Формат совпадает с файлом, который читает Go-клиент.
 */
internal class DnsRules private constructor(
    private val exact: DomainHashes,
    private val suffix: DomainHashes,
    private val allow: DomainHashes,
) {
    constructor(exact: Set<String>, suffix: Set<String>, allow: Set<String>) :
        this(DomainHashes.of(exact), DomainHashes.of(suffix), DomainHashes.of(allow))

    val size: Int get() = exact.size + suffix.size

    /** true — домен нужно заблокировать. */
    fun matches(rawDomain: String): Boolean = explain(rawDomain) != null

    fun isAllowed(domain: String): Boolean = allow.suffixStart(domain) >= 0

    /** Какое правило сработало — для проверки домена в интерфейсе. */
    fun explain(rawDomain: String): String? {
        val domain = rawDomain.trim().trimEnd('.').lowercase()
        if (domain.isEmpty() || isAllowed(domain)) return null
        if (exact.has(domain)) return domain
        val from = suffix.suffixStart(domain)
        return if (from < 0) null else "+." + domain.substring(from)
    }

    companion object {
        val EMPTY = DnsRules(emptySet(), emptySet(), emptySet())

        fun load(file: File): DnsRules {
            if (!file.isFile) return EMPTY
            val exact = DomainHashes.Builder()
            val suffix = DomainHashes.Builder()
            val allow = DomainHashes.Builder()
            file.useLines { lines ->
                lines.forEach { raw ->
                    val line = raw.trim()
                    when {
                        line.isEmpty() -> Unit
                        line.startsWith("@@") -> allow.add(line.substring(2).lowercase())
                        line.startsWith("+.") -> suffix.add(line.substring(2).lowercase())
                        else -> exact.add(line.lowercase())
                    }
                }
            }
            return DnsRules(exact.build(), suffix.build(), allow.build())
        }
    }
}

/** Разбор строк разных форматов списков в правила фильтра. */
internal object ListParser {
    private val DOMAIN = Regex("([a-z0-9_-]{1,63}\\.)+[a-z0-9_-]{1,63}")
    private val HOST_IPS = setOf("0.0.0.0", "127.0.0.1", "::", "::1", "0", "255.255.255.255", "127.0.1.1")
    private val LOCAL_NAMES = setOf(
        "localhost", "localhost.localdomain", "local", "broadcasthost", "ip6-localhost", "ip6-loopback",
        "ip6-localnet", "ip6-mcastprefix", "ip6-allnodes", "ip6-allrouters", "ip6-allhosts", "0.0.0.0",
    )
    private val SAFE_OPTIONS = setOf("important", "all", "third-party", "3p", "doc", "document", "popup")

    /**
     * Приводит строку списка к правилу «example.com» (точный домен) или «+.example.com»
     * (домен и поддомены). null — строка не содержит применимого DNS-правила.
     * [wildcardPlain] — голые домены считать суффиксами (списки вида «onlydomains»).
     */
    fun parse(raw: String, wildcardPlain: Boolean = false): String? {
        var line = raw.trim().removePrefix("\uFEFF")
        if (line.isEmpty() || line.length > 300) return null
        val first = line[0]
        if (first == '#' || first == '!' || first == '[' || first == '/' || line.startsWith("@@")) return null
        if (first == '-') line = line.removePrefix("-").trim().trim('\'', '"')
        if (line.startsWith("payload:")) return null

        // Clash / mihomo: DOMAIN-SUFFIX,example.com  /  DOMAIN,example.com
        if (line.startsWith("DOMAIN-SUFFIX,", ignoreCase = true)) {
            return normalize(line.substringAfter(',').substringBefore(','), suffix = true)
        }
        if (line.startsWith("DOMAIN,", ignoreCase = true)) {
            return normalize(line.substringAfter(',').substringBefore(','), suffix = false)
        }
        if (line.contains(',') && line.substringBefore(',').all { it.isUpperCase() || it == '-' }) return null

        // AdBlock: ||example.com^ (с безопасными опциями)
        if (line.startsWith("||")) {
            val body = line.substring(2)
            val caret = body.indexOf('^')
            if (caret <= 0) return null
            val options = body.substring(caret + 1)
            if (options.isNotEmpty()) {
                if (!options.startsWith("$")) return null
                val parts = options.substring(1).split(',')
                if (parts.any { it !in SAFE_OPTIONS }) return null
            }
            return normalize(body.substring(0, caret), suffix = true)
        }

        // Комментарий после правила. «site.ru##.banner» — не комментарий, а правило для
        // оформления страницы: весь сайт из-за него закрывать нельзя.
        val hash = line.indexOf('#')
        if (hash > 0) {
            if (!line[hash - 1].isWhitespace()) return null
            line = line.substring(0, hash).trim()
        }

        // hosts: «0.0.0.0 example.com»
        val tokens = line.split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size >= 2 && (tokens[0] in HOST_IPS)) {
            return normalize(tokens[1], suffix = false)
        }
        if (tokens.size != 1) return null
        val token = tokens[0].trim('\'', '"', ',')
        if (token.contains('/') || token.contains('*') && !token.startsWith("*.")) return null

        // domain-set: «+.example.com», «.example.com», «*.example.com»
        return when {
            token.startsWith("+.") -> normalize(token.substring(2), suffix = true)
            token.startsWith("*.") -> normalize(token.substring(2), suffix = true)
            token.startsWith(".") -> normalize(token.substring(1), suffix = true)
            else -> normalize(token, suffix = wildcardPlain)
        }
    }

    fun isDomain(value: String): Boolean {
        val v = value.trim().lowercase().trimEnd('.')
        if (v.isEmpty() || v.length > 253 || !DOMAIN.matches(v)) return false
        val tld = v.substringAfterLast('.')
        return tld.any { it in 'a'..'z' } && v !in LOCAL_NAMES
    }

    /** Домен из произвольного ввода пользователя (домен, URL, «*.домен»). */
    fun domainFromInput(raw: String): String? {
        var value = raw.trim().lowercase()
        if (value.startsWith("http://") || value.startsWith("https://")) {
            value = runCatching { URI.create(value).host.orEmpty() }.getOrDefault("")
        }
        value = value.removePrefix("||").substringBefore('^').removePrefix("*.").removePrefix("+.").removePrefix(".")
            .substringBefore('/').trimEnd('.')
        return value.takeIf(::isDomain)
    }

    private fun normalize(domain: String, suffix: Boolean): String? {
        val value = domain.trim().lowercase().trimEnd('.')
        if (!isDomain(value)) return null
        return if (suffix) "+.$value" else value
    }
}
