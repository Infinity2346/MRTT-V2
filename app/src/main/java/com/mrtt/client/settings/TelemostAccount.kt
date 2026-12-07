package com.mrtt.client

import android.content.Context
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

    fun saveToken(token: String) {
        val clean = token.trim()
        val edit = values.edit()
        if (clean.isEmpty()) edit.remove("token") else edit.putString("token", secrets.encrypt(clean))
        check(edit.commit()) { "Не удалось сохранить токен" }
    }

    var clientId: String
        get() = values.getString("client_id", "").orEmpty()
        set(value) { values.edit().putString("client_id", value.trim().take(64)).apply() }

    /** Файл, где клиент помнит созданную встречу, чтобы не плодить новые при переподключении. */
    fun cacheFile(): File = File(app.filesDir, "telemost_meeting.json")

    fun dropMeeting() { cacheFile().delete() }

    /** Адрес входа Яндекса: после согласия токен показывается на странице подтверждения. */
    fun authorizeUrl(): String? = clientId.takeIf { Regex("^[A-Za-z0-9]{8,64}$").matches(it) }
        ?.let { "https://oauth.yandex.ru/authorize?response_type=token&client_id=$it" }

    companion object {
        const val ENV_TOKEN = "MRTT_TELEMOST_TOKEN"
        const val ENV_CACHE = "MRTT_TELEMOST_CACHE"
        const val AUTO_LINK = "tm:auto"
    }
}
