package com.mrtt.client

import android.content.Context
import android.view.ContextThemeWrapper
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.UUID

internal const val ISOLATED_AUTH_PROFILE_PREFIX = "mrtt-import-"

internal data class AuthWebViewSession(
    val webView: WebView,
    val cookieManager: CookieManager,
    val profileName: String? = null,
)

internal fun supportsIsolatedAuthWebView(): Boolean =
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

private fun applyAuthWebViewStyle(webView: WebView, dark: Boolean, background: Int): WebView =
    webView.apply {
        setBackgroundColor(background)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, dark)
        }
    }

internal fun createAuthWebView(context: Context, dark: Boolean, background: Int): WebView {
    val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
    return applyAuthWebViewStyle(WebView(ContextThemeWrapper(context, theme)), dark, background)
}

/**
 * Создаёт WebView с отдельным временным профилем (cookies + localStorage),
 * чтобы вход в дополнительный серверный аккаунт VK/MAX не затрагивал основную
 * сессию пользователя в MRTT. На старых WebView без MULTI_PROFILE возвращает
 * обычный WebView с [AuthWebViewSession.profileName] == null.
 */
internal fun createIsolatedAuthWebView(
    context: Context,
    dark: Boolean,
    background: Int,
    tag: String,
): AuthWebViewSession {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
        return AuthWebViewSession(createAuthWebView(context, dark, background), CookieManager.getInstance(), null)
    }
    runCatching {
        val store = ProfileStore.getInstance()
        for (stale in store.allProfileNames) {
            if (stale.startsWith(ISOLATED_AUTH_PROFILE_PREFIX)) {
                runCatching { store.deleteProfile(stale) }
            }
        }
    }
    val safeTag = tag.filter { it in 'a'..'z' || it in '0'..'9' }.ifEmpty { "auth" }
    val profileName = "$ISOLATED_AUTH_PROFILE_PREFIX$safeTag-${UUID.randomUUID().toString().replace("-", "").take(12)}"
    val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
    val webView = WebView(ContextThemeWrapper(context, theme))
    WebViewCompat.setProfile(webView, profileName)
    applyAuthWebViewStyle(webView, dark, background)
    val cookieManager = WebViewCompat.getProfile(webView).cookieManager
    return AuthWebViewSession(webView, cookieManager, profileName)
}

/** Удаляет временный профиль после вызова [WebView.destroy]. */
internal fun destroyIsolatedAuthProfile(profileName: String?) {
    if (profileName == null || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
    runCatching {
        val store = ProfileStore.getInstance()
        store.getProfile(profileName)?.let { profile ->
            profile.cookieManager.removeAllCookies(null)
            profile.cookieManager.flush()
            profile.webStorage.deleteAllData()
        }
        store.deleteProfile(profileName)
    }
}
