package com.mrtt.client

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Аккаунт Яндекса для Телемоста: OAuth-токен с правом
 * telemost-api:conferences.create. По нему Go-клиент сам создаёт встречу
 * (go_client/creds_telemost_account.go). Токен хранится зашифрованным в
 * Android Keystore и передаётся клиенту через окружение, а не аргументами.
 */
internal class TelemostAccount(context: Context) {
    private val app = context.applicationContext
    private val values = app.getSharedPreferences("telemost_account", Context.MODE_PRIVATE)
    private val secrets = SecureStringStore(app)

    fun token(): String? = values.getString("token", null)?.let(secrets::decrypt)?.takeIf { it.isNotBlank() }

    /** Accepts the token itself or the complete URL from Yandex's confirmation page. */
    fun saveToken(input: String) {
        val token = extractYandexAccessToken(input)
            ?: throw IllegalArgumentException("Вставьте токен или ссылку подтверждения OAuth Яндекса")
        check(values.edit().putString("token", secrets.encrypt(token)).commit()) {
            "Не удалось сохранить токен"
        }
    }

    fun clearToken() {
        check(values.edit().remove("token").commit()) { "Не удалось удалить токен" }
    }

    var clientId: String
        get() = values.getString("client_id", "").orEmpty()
        set(value) { values.edit().putString("client_id", value.trim().take(64)).apply() }

    /** Файл, где клиент помнит созданную встречу, чтобы не плодить новые при переподключении. */
    fun cacheFile(): File = File(app.filesDir, "telemost_meeting.json")

    fun dropMeeting() { cacheFile().delete() }

    /** Official OAuth consent page; no account password is handled by MRTT. */
    fun authorizeUrl(): String? = clientId.takeIf { Regex("^[A-Za-z0-9]{8,64}$").matches(it) }
        ?.let { id ->
            Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
                .appendQueryParameter("response_type", "token")
                .appendQueryParameter("client_id", id)
                .appendQueryParameter("scope", "telemost-api:conferences.create")
                .appendQueryParameter("force_confirm", "yes")
                .build().toString()
        }

    companion object {
        const val ENV_TOKEN = "MRTT_TELEMOST_TOKEN"
        const val ENV_CACHE = "MRTT_TELEMOST_CACHE"
        const val AUTO_LINK = "tm:auto"
    }
}
