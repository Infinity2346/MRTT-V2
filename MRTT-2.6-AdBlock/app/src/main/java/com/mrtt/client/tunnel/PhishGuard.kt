package com.mrtt.client

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Сайты-подделки. Проверяет Go на телефоне, здесь — предупреждение и память о выборе.
 * Адреса сайтов никуда не отправляются.
 */
internal object PhishGuard {
    private const val PREFS = "mrtt_phish"
    private const val CHANNEL = "mrtt_phish_v1"
    private const val MAX = 200
    private val siteName = Regex("[a-z0-9а-яё_-]+(?:\\.[a-z0-9а-яё_-]+)+")
    private val closed = MutableStateFlow<List<String>?>(null)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun read(context: Context, key: String) = prefs(context).getString(key, "").orEmpty().split('\n').filter { it.isNotEmpty() }

    /** Сайты, доступ к которым закрыл пользователь. */
    fun blocked(context: Context): StateFlow<List<String>?> {
        if (closed.value == null) closed.value = read(context, "block")
        return closed
    }

    /** Команды для Go при старте туннеля. */
    fun commands(context: Context, enabled: Boolean): List<String> = listOf(if (enabled) "PHISH|ON" else "PHISH|OFF") +
        read(context, "allow").map { "PHISH|ALLOW|$it" } + read(context, "block").map { "PHISH|BLOCK|$it" }

    /** Строка MRTT_PHISH|сайт|марка|настоящий|почему. */
    fun warn(context: Context, line: String) {
        val part = line.split('|')
        val site = part.getOrNull(0)?.trim()?.lowercase().orEmpty()
        val brand = part.getOrNull(1).orEmpty().take(60)
        val real = part.getOrNull(2).orEmpty().take(80)
        if (!siteName.matches(site) || brand.isBlank()) return
        NotificationHelper.ensureAuxChannel(context, CHANNEL, "Сайты-подделки", "Предупреждение до ввода пароля")
        fun action(kind: String) = PendingIntent.getBroadcast(context, 0,
            Intent(context, PhishReceiver::class.java).setAction(kind).setData(Uri.fromParts("mrttphish", site, null)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val text = "$site — это не $real. Не вводите пароль и данные карты."
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_custom)
            .setContentTitle("Похоже на подделку: $brand")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, "Закрыть доступ", action(BLOCK))
            .addAction(0, "Это нормальный сайт", action(ALLOW))
            .build()
        // Без разрешения на уведомления строка всё равно остаётся в журнале.
        runCatching { NotificationManagerCompat.from(context).notify(site, NOTIFICATION_ID, notification) }
    }

    fun choose(context: Context, site: String, block: Boolean) {
        if (!siteName.matches(site)) return
        val target = if (block) "block" else "allow"
        val other = if (block) "allow" else "block"
        prefs(context).edit()
            .putString(target, (read(context, target) - site + site).takeLast(MAX).joinToString("\n"))
            .putString(other, (read(context, other) - site).joinToString("\n"))
            .apply()
        closed.value = read(context, "block")
        TunnelManager.sendPhishCommand("PHISH|${if (block) "BLOCK" else "ALLOW"}|$site")
        NotificationManagerCompat.from(context).cancel(site, NOTIFICATION_ID)
    }

    private const val NOTIFICATION_ID = 7_401
    const val BLOCK = "com.mrtt.client.PHISH_BLOCK"
    const val ALLOW = "com.mrtt.client.PHISH_ALLOW"
}

class PhishReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val site = intent.data?.schemeSpecificPart ?: return
        when (intent.action) {
            PhishGuard.BLOCK -> PhishGuard.choose(context, site, block = true)
            PhishGuard.ALLOW -> PhishGuard.choose(context, site, block = false)
        }
    }
}
