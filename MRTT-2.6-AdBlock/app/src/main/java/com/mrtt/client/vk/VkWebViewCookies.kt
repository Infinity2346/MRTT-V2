package com.mrtt.client

import android.webkit.CookieManager
import android.webkit.WebStorage

/** Очистка cookies и хранилища доменов VK/MAX в стандартном профиле WebView. */
object VkWebViewCookies {

    private val CAPTCHA_HOSTS = listOf(
        "https://id.vk.ru",
        "https://id.vk.com",
        "https://vk.ru",
        "https://vk.com",
    )

    private val VK_AUTH_HOSTS = listOf(
        "https://id.vk.ru",
        "https://id.vk.com",
        "https://login.vk.ru",
        "https://login.vk.com",
        "https://oauth.vk.ru",
        "https://oauth.vk.com",
        "https://m.vk.ru",
        "https://m.vk.com",
        "https://vk.ru",
        "https://vk.com",
    )

    private val MAX_HOSTS = listOf(
        "https://web.max.ru",
    )

    private fun expireHosts(cm: CookieManager, hosts: List<String>) {
        cm.setAcceptCookie(true)
        for (host in hosts) {
            val cookies = cm.getCookie(host) ?: continue
            for (part in cookies.split(";")) {
                val name = part.trim().substringBefore("=").trim()
                if (name.isNotEmpty()) {
                    cm.setCookie(host, "$name=; Max-Age=0; Path=/")
                }
            }
        }
        cm.flush()
    }

    fun clearCaptchaCookies() {
        expireHosts(CookieManager.getInstance(), CAPTCHA_HOSTS)
    }

    /** Fallback-очистка VK-доменов (не затрагивая MAX) для WebView без MULTI_PROFILE. */
    fun clearVkDomainCookies() {
        expireHosts(CookieManager.getInstance(), VK_AUTH_HOSTS)
        runCatching {
            val storage = WebStorage.getInstance()
            for (host in VK_AUTH_HOSTS) storage.deleteOrigin(host)
        }
    }

    /** Fallback-очистка web.max.ru (не затрагивая VK) для WebView без MULTI_PROFILE. */
    fun clearMaxWebSession() {
        expireHosts(CookieManager.getInstance(), MAX_HOSTS)
        runCatching {
            val storage = WebStorage.getInstance()
            for (host in MAX_HOSTS) storage.deleteOrigin(host)
        }
    }
}
