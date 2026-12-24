package com.mrtt.client

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Подробный журнал клиента: все строки Go по порядку и со временем. На экране
 * журнала строки одного вида схлопываются, а здесь видна вся история: какой
 * сервис дал TURN, какой воркер подключился или отвалился и почему. Уходит в
 * файл кнопкой «Поделиться». Пароли и токены сюда не попадают.
 */
internal object GoJournal {
    private const val MAX_LINES = 8_000
    private const val STATS_INTERVAL_MS = 30_000L

    /** Служебный обмен Go и приложения: шум или секреты. */
    private val SKIP = listOf(
        "DNS_OWNER|", "FLOW_OWNER|", "MRTT_AI_DNS|", "HTTP_PING_RESULT|", "CAPTCHA_SOLVE|", "CAPTCHA_RESULT|",
        "TURN_CREDS|", "[STDIN]", "MRTT_PHISH|",
    )
    private val goDate = Regex("""^\d{4}/\d{2}/\d{2}\s(\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?)\d*\s""")
    private val lines = ArrayDeque<String>()
    private var lastStatsAtMs = 0L
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun add(raw: String) {
        val date = goDate.find(raw)
        val text = (if (date != null) raw.substring(date.range.last + 1) else raw).trimEnd()
        if (text.isBlank() || SKIP.any { text.trimStart().startsWith(it) }) return
        synchronized(lines) {
            val now = System.currentTimeMillis()
            if (text.contains("[СТАТИСТИКА]")) {
                if (now - lastStatsAtMs < STATS_INTERVAL_MS) return
                lastStatsAtMs = now
            }
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast("${date?.groupValues?.get(1) ?: clock.format(Date(now))} $text")
        }
    }

    fun clear() = synchronized(lines) {
        lines.clear()
        lastStatsAtMs = 0L
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }
}
