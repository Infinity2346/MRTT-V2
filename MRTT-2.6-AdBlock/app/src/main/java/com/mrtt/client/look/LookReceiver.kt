package com.mrtt.client

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/** Меняет украшения вне экрана: виджет, плитку и значок. Срабатывает в полночь, даже если MRTT не открывали. */
class LookReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        refresh(context)
        applyIcon(context)
        schedule(context)
    }

    companion object {
        private const val ICON_DELAY_MS = 10L * 60L * 1000L

        internal fun refresh(context: Context) {
            runCatching { TunnelWidgetProvider.refresh(context.applicationContext) }
            QuickToggleTileService.requestTileUpdate(context.applicationContext)
        }

        /** Следующая проверка: в полночь или скоро, если значок ждёт, пока приложение закроют. */
        internal fun schedule(context: Context) {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val pending = PendingIntent.getBroadcast(context, 0, Intent(context, LookReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val midnight = millisToMidnight() + 1_000L
            val wait = if (iconPending(context)) minOf(midnight, ICON_DELAY_MS) else midnight
            runCatching {
                // Не просим точное время: значок или виджет могут смениться на пару минут позже.
                alarms.setAndAllowWhileIdle(AlarmManager.RTC, System.currentTimeMillis() + wait, pending)
            }.onFailure { Log.w("MRTT", "Look alarm failed", it) }
        }

        private fun wantedAlias(context: Context): String {
            val look = LookStore.get(context)
            return if (look.holidayIcon == true) look.holidayOn()?.alias ?: DEFAULT_ALIAS else DEFAULT_ALIAS
        }

        private const val DEFAULT_ALIAS = "MainActivity"
        private val aliases = listOf(DEFAULT_ALIAS) + Holiday.entries.map { it.alias }

        private fun component(context: Context, alias: String) = ComponentName(context, "com.mrtt.client.$alias")

        private fun enabled(context: Context, alias: String): Boolean =
            when (context.packageManager.getComponentEnabledSetting(component(context, alias))) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> alias == DEFAULT_ALIAS
                else -> false
            }

        private fun iconPending(context: Context): Boolean = runCatching {
            val wanted = wantedAlias(context)
            aliases.any { enabled(context, it) != (it == wanted) }
        }.getOrDefault(false)

        /**
         * Android закрывает экран, открытый через прежний значок, поэтому меняем его,
         * только когда MRTT не на экране. VPN живёт в своей службе и не обрывается.
         */
        internal fun applyIcon(context: Context) {
            if (AppActivity.isForeground || TunnelManager.isConnecting.value || !iconPending(context)) return
            val wanted = wantedAlias(context)
            runCatching {
                // Сначала включаем новый: ни на миг не остаёмся совсем без значка.
                for (alias in listOf(wanted) + (aliases - wanted)) {
                    val on = alias == wanted
                    if (enabled(context, alias) == on) continue
                    context.packageManager.setComponentEnabledSetting(component(context, alias),
                        if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP)
                }
            }.onFailure { Log.w("MRTT", "Launcher icon change failed", it) }
        }
    }
}
