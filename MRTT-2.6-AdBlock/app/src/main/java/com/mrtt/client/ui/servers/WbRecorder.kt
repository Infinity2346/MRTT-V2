package com.mrtt.client.ui

import android.webkit.WebResourceRequest
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

/**
 * Запись того, что происходит на странице входа WB Chat: запросы сайта (в том
 * числе из его фоновых потоков, куда скрипт страницы не достаёт), сообщения
 * консоли и итоги наших проверок. Нужна, когда WB отвечает отказом: по записи
 * видно, какие адреса и заголовки он ждёт.
 *
 * Записи обрезаны по числу строк, токены, номера и значения кук заменяются на
 * <…>, поэтому файл можно пересылать.
 */
internal object WbRecorder {
    private const val MAX_LINES = 4000
    private const val MAX_TEXT = 300

    private val lines = Collections.synchronizedList(ArrayList<String>())
    private val started = stamp()

    /** Признаки, по которым видно, с чем сайт пришёл на этот адрес. */
    private val marks = listOf(
        "authorization" to "Bearer",
        "x-wbid-sdk-validation-key" to "ключ",
        "cookie" to "куки",
        "content-type" to "тело",
        "x-device-id" to "устройство",
        "device-id" to "устройство",
    )

    fun clear() {
        lines.clear()
        add("запись", "начата заново")
    }

    fun add(what: String, text: String) {
        if (lines.size >= MAX_LINES) return
        lines.add(stamp() + " " + what + ": " + mask(text))
    }

    // Картинки, шрифты и сам код страницы к делу не относятся и забили бы запись.
    private val noise = listOf(".js", ".mjs", ".css", ".png", ".jpg", ".jpeg", ".webp", ".svg", ".ico", ".woff",
        ".woff2", ".ttf", ".otf", ".mp4", ".webm", ".map")

    /** Запрос страницы: адрес, способ и какие заголовки пришли. Значений нет. */
    fun noteRequest(request: WebResourceRequest) {
        val url = request.url ?: return
        val where = address(url)
        if (where.isEmpty() || noise.any { url.path.orEmpty().substringBefore('?').endsWith(it) }) return
        val headers = request.requestHeaders?.keys?.map { it.lowercase(Locale.US) }.orEmpty()
        val found = marks.mapNotNull { (name, label) -> if (name in headers) label else null }.distinct()
        val method = request.method.orEmpty()
        add("запрос", method + " " + mask(where) + if (found.isEmpty()) "" else " [" + found.joinToString(" ") + "]")
    }

    /** Ответ с ошибкой: видно, что WB отказал не только нам. */
    fun noteFailure(request: WebResourceRequest, status: Int, reason: String) {
        val url = request.url ?: return
        val where = address(url)
        if (where.isEmpty()) return
        add("ответ", request.method.orEmpty() + " " + mask(where) + " → " + status + (if (reason.isEmpty()) "" else " " + reason))
    }

    private fun address(url: android.net.Uri): String {
        val scheme = url.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "https" && scheme != "http") return ""
        val host = url.host.orEmpty()
        if (host.isEmpty()) return ""
        // Свой сайт — без имени, чужие — с именем: по ним видно, куда ходит звонок.
        return (if (host == "chat.wb.ru") "" else host) + url.path.orEmpty() +
            (if (url.query.isNullOrEmpty()) "" else "?" + url.query)
    }

    fun noteConsole(level: String, message: String, source: String) {
        if (message.isBlank()) return
        add("консоль " + level, message + (if (source.isNotEmpty()) " (" + source + ")" else ""))
    }

    fun noteReport(reason: String, report: List<String>) {
        add("проверка входа", reason)
        report.forEach { add("отчёт", it) }
    }

    /** Текст файла: шапка, потом строки по порядку. Без токенов и номеров. */
    fun text(): String = buildString {
        appendLine("Запись страницы входа WB Chat. Начата " + started + ", строк " + lines.size + ".")
        appendLine("Токены, номера и значения кук заменены на <…>. Соединения WebSocket и тела ответов Android не показывает.")
        synchronized(lines) { lines.forEach { appendLine(it) } }
        if (lines.isEmpty()) appendLine("пока ничего не записано")
    }

    // Своя копия на каждый вызов: запросы приходят из разных потоков.
    private fun stamp(): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    private val longWord = Regex("[\\w-]{24,}")
    private val hexRun = Regex("[0-9a-fA-F]{16,}")
    private val digits = Regex("\\d{5,}")

    /** Оставляет названия, убирает значения: токены, длинные хвосты, номера. */
    fun mask(value: String): String =
        value.replace(longWord, "<…>").replace(hexRun, "<…>").replace(digits, "<…>").take(MAX_TEXT)
}
