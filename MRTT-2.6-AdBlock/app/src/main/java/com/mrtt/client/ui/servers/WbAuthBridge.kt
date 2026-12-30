package com.mrtt.client.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.Collections

private const val WB_ORIGIN = "https://chat.wb.ru"
internal const val WB_WEB_HOME = "$WB_ORIGIN/web/"

/** Адреса, для которых сайт может держать разные cookies. */
private val WB_COOKIE_URLS = listOf("$WB_ORIGIN/", "$WB_ORIGIN/oauth-bff/api/v1/token", "$WB_ORIGIN/api/platform/v2/users")

internal fun readWbCookies(manager: CookieManager): String {
    manager.flush()
    return WB_COOKIE_URLS.mapNotNull { manager.getCookie(it) }.joinToString("; ")
}

/** Вход в WB Chat, как его видит сама страница chat.wb.ru. [sure] — WB подтвердил, что токен действует. */
internal data class WbSession(val token: String, val validationKey: String, val userId: String, val sure: Boolean = true)

private val wbUserIdRegex = Regex("[A-Za-z0-9_.:-]{1,128}")
private val wbSecretRegex = Regex("[!-~]+")
private const val WB_KEY_COOKIE = "wbid-sdk-validation-key"

internal fun isWbUserId(id: String): Boolean = wbUserIdRegex.matches(id) && id != "." && id != ".."

/** Кому звонить: сразу номером или именем, номер которого ещё надо найти. */
internal data class WbCallee(val id: String = "", val name: String = "")

private val wbLinkRegex = Regex("(?:https?://)?(?:www\\.)?chat\\.wb\\.ru/(?:web/)?@?([^/?#]*)/?(?:[?#].*)?", RegexOption.IGNORE_CASE)
private val wbNameRegex = Regex("[a-z][a-z0-9_.-]{1,63}")
private val wbUuidRegex = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)
/** Разделы сайта: по такой ссылке человека нет. */
private val wbSitePages = setOf("web", "join", "joinchat", "s", "c", "i", "landing", "download", "profile", "api", "contact",
    "features", "channels", "security", "help", "aboutweb", "about", "press", "developers")

/** Разбирает ID, @имя или ссылку https://chat.wb.ru/имя. Пусто — никто не указан, null — это не аккаунт WB. */
internal fun parseWbCallee(input: String): WbCallee? {
    val text = input.trim()
    if (text.isEmpty()) return WbCallee()
    val link = wbLinkRegex.matchEntire(text)
    if (link == null && '/' in text) return null
    val value = link?.groupValues?.get(1) ?: text.removePrefix("@")
    if (!text.startsWith("@") && isWbUserId(value) && (value.all(Char::isDigit) || wbUuidRegex.matches(value) || ':' in value)) {
        return WbCallee(id = value)
    }
    val name = value.lowercase()
    if (!wbNameRegex.matches(name) || link != null && name in wbSitePages) return null
    return WbCallee(name = name)
}

internal fun wbProfileUrl(name: String): String = "$WB_ORIGIN/$name"

/** Страница «Скачайте приложение»: на телефоне WB уводит на неё с части адресов. */
internal fun isWbDownloadPage(url: String?): Boolean =
    url != null && (url.startsWith("$WB_ORIGIN/landing/") || url.startsWith("$WB_ORIGIN/download"))

/** Что сообщил скрипт страницы. */
internal sealed interface WbPageEvent {
    data class Login(val session: WbSession) : WbPageEvent
    data class Found(val name: String, val userId: String) : WbPageEvent
    /** Итог проверки: причина и подробности без токенов и номеров. */
    data class Report(val reason: String, val lines: List<String>) : WbPageEvent
}

internal fun parseWbEvent(message: String): WbPageEvent? {
    if (message.length > 65_536) return null
    val json = runCatching { JSONObject(message) }.getOrNull() ?: return null
    return when (json.optString("type")) {
        "session" -> parseWbSession(message)?.let(WbPageEvent::Login)
        "callee" -> json.optString("user").takeIf(::isWbUserId)?.let { WbPageEvent.Found(json.optString("name"), it) }
        "report" -> {
            val lines = json.optJSONArray("lines")
            WbPageEvent.Report(json.optString("reason"), (0 until (lines?.length() ?: 0)).map { lines!!.optString(it).take(2000) })
        }
        else -> null
    }
}

internal fun wbCheckResult(reason: String): String = when (reason) {
    "no-token" -> "Вход не найден: страница WB не показала данные входа. Войдите и дождитесь списка чатов, потом проверьте ещё раз."
    "no-user" -> "Вход найден, но WB не показал номер аккаунта."
    "refused" -> "Вход в WB есть и срок токена не истёк, но WB не принимает его в своём старом адресе звонков " +
        "(Token validation failed) — значит адресов для туннеля он больше не выдаёт: звонки у него теперь идут своим каналом. " +
        "Вход не удаляем, он нужен для нового способа. Туннель через WB сейчас не поднять — выберите VK, MAX или OK."
    else -> "WB не подтвердил вход. Если вы ещё не вошли, войдите и проверьте ещё раз."
}

internal fun parseWbSession(message: String): WbSession? {
    if (message.length > 16_384) return null
    val json = runCatching { JSONObject(message) }.getOrNull() ?: return null
    val token = json.optString("token")
    val key = json.optString("key")
    val user = json.optString("user")
    if (token.length > 8192 || !wbSecretRegex.matches(token) || !isWbUserId(user)) return null
    return WbSession(token, key.takeIf { it.length <= 1024 && ';' !in it && wbSecretRegex.matches(it) }.orEmpty(), user, json.optBoolean("sure", true))
}

/** Ответы WB о найденных токенах — чтобы причина была видна и на снимке экрана. */
internal fun wbAnswers(report: List<String>): String =
    report.filter { it.startsWith("Токен") || it.startsWith("Запрос токена") }.take(4).joinToString("\n") { it.take(220) }

/** Запись аккаунта для сервера; её формат проверяет validWB в server/wb_binding.go. */
internal fun wbAccountPayload(session: WbSession, cookies: String, calleeId: String, deviceId: String): JSONObject {
    val clean = cookies.split(';').map(String::trim).filter { it.indexOf('=') > 0 }.distinctBy { it.substringBefore('=') }
    val key = session.validationKey.ifEmpty {
        clean.firstOrNull { it.startsWith("$WB_KEY_COOKIE=") }?.substringAfter('=').orEmpty()
    }
    return JSONObject().put("transport", "wb").put("token", session.token).put("user_id", session.userId)
        .put("device_id", deviceId).apply {
            if (key.isNotEmpty()) put("validation_key", key)
            clean.joinToString("; ").takeIf { it.isNotEmpty() && it.length <= 16_384 }?.let { put("cookies", it) }
            if (calleeId.isNotEmpty()) put("callee_id", calleeId)
        }
}

/** Связь со скриптом assets/wb_auth.js на странице WB Chat. */
internal object WbAuthBridge {
    private const val NAME = "MrttWbAuth"
    private val origins = setOf(WB_ORIGIN)

    fun supported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    /** Подключать до загрузки страницы: скрипт должен встать раньше кода сайта. */
    @SuppressLint("RequiresFeature")
    fun attach(view: WebView, receive: (WbPageEvent) -> Unit) {
        if (!supported()) return
        val script = view.context.assets.open("wb_auth.js").bufferedReader().use { it.readText() }
        WebViewCompat.addWebMessageListener(view, NAME, origins) { _, message, origin, mainFrame, _ ->
            if (!mainFrame || origin.toString() != WB_ORIGIN) return@addWebMessageListener
            runCatching { message.data }.getOrNull()?.let(::parseWbEvent)?.let(receive)
        }
        WebViewCompat.addDocumentStartJavaScript(view, script, origins)
    }

    private fun call(view: WebView, function: String, vararg values: String) {
        // Только на странице WB Chat: на других сайтах этой функции нет, и данные им не нужны.
        if (view.url?.startsWith("$WB_ORIGIN/") != true) return
        view.evaluateJavascript("window.__mrttWb&&__mrttWb.$function(${values.joinToString(",") { JSONObject.quote(it) }})", null)
    }

    /** Искать номер человека с этим именем во всём, что получает страница. */
    fun find(view: WebView, name: String) = call(view, "find", name)

    /** Проверить вход на месте, без перехода на другую страницу. Ответ придёт как [WbPageEvent.Report]. */
    fun check(view: WebView, cookies: CookieManager) {
        offerCookies(view, cookies)
        call(view, "check")
    }

    /** Часть cookies странице не видна, а вход может лежать и в них. */
    fun offerCookies(view: WebView, cookies: CookieManager) =
        readWbCookies(cookies).takeIf { it.isNotEmpty() }?.let { call(view, "cookies", it) } ?: Unit

    private val seen = Collections.synchronizedSet(HashSet<String>())

    /** Запись запросов нужна только на время разбора: иначе она росла бы впустую. */
    @Volatile
    var recording = true

    /** Начать новый вход: прошлые запросы больше не считаются. */
    fun reset() = seen.clear()

    /** Запросы фоновых потоков сайта скрипту не видны, их видит только WebView. Вызывается не на главном потоке. */
    fun observe(view: WebView, request: WebResourceRequest) {
        if (!recording) return
        WbRecorder.noteRequest(request)
        val url = request.url?.toString().orEmpty()
        if (!url.startsWith("$WB_ORIGIN/")) return
        fun header(name: String) = request.requestHeaders?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
        val token = header("Authorization").takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim().orEmpty()
        if (token.isEmpty() || seen.size > 200 || !seen.add("$token ${request.url.path}")) return
        val key = header("x-wbid-sdk-validation-key")
        WbRecorder.add("токен", "найден в " + request.url?.path.orEmpty() + ", ключ " + (if (key.isEmpty()) "нет" else "есть"))
        view.post { call(view, "seen", url, token, key) }
    }
}
