package com.mrtt.client.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

private const val WB_ORIGIN = "https://chat.wb.ru"
internal const val WB_WEB_HOME = "$WB_ORIGIN/web/"
/** Эта страница сама спрашивает у WB настройки аккаунта: по ответу виден его номер. */
internal const val WB_PRIVACY_PAGE = "$WB_ORIGIN/profile/privacySettings"

/** Адреса, для которых сайт может держать разные cookies. */
private val WB_COOKIE_URLS = listOf("$WB_ORIGIN/", "$WB_ORIGIN/oauth-bff/api/v1/token", "$WB_ORIGIN/api/platform/v2/users")

internal fun readWbCookies(manager: CookieManager): String {
    manager.flush()
    return WB_COOKIE_URLS.mapNotNull { manager.getCookie(it) }.joinToString("; ")
}

/** Вход в WB Chat, как его видит сама страница chat.wb.ru. */
internal data class WbSession(val token: String, val validationKey: String, val userId: String)

private val wbUserIdRegex = Regex("[A-Za-z0-9_.:-]{1,128}")
private val wbSecretRegex = Regex("[!-~]+")
private const val WB_KEY_COOKIE = "wbid-sdk-validation-key"

internal fun isWbUserId(id: String): Boolean = wbUserIdRegex.matches(id) && id != "." && id != ".."

internal fun parseWbSession(message: String): WbSession? {
    if (message.length > 16_384) return null
    val json = runCatching { JSONObject(message) }.getOrNull() ?: return null
    val token = json.optString("token")
    val key = json.optString("key")
    val user = json.optString("user")
    if (token.length > 8192 || !wbSecretRegex.matches(token) || !isWbUserId(user)) return null
    return WbSession(token, key.takeIf { it.length <= 1024 && ';' !in it && wbSecretRegex.matches(it) }.orEmpty(), user)
}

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
    fun attach(view: WebView, receive: (WbSession) -> Unit) {
        if (!supported()) return
        val script = view.context.assets.open("wb_auth.js").bufferedReader().use { it.readText() }
        WebViewCompat.addWebMessageListener(view, NAME, origins) { _, message, origin, mainFrame, _ ->
            if (!mainFrame || origin.toString() != WB_ORIGIN) return@addWebMessageListener
            runCatching { message.data }.getOrNull()?.let(::parseWbSession)?.let(receive)
        }
        WebViewCompat.addDocumentStartJavaScript(view, script, origins)
    }
}
