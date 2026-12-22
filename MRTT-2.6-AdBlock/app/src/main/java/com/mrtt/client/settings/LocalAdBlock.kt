package com.mrtt.client

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Запуск локального DNS-фильтра [AdBlockVpnService] — режим «Только AdBlock (без VPN-туннеля)».
 *
 * Android допускает только один VPN, поэтому локальный фильтр работает только пока не поднят
 * основной туннель. План (какие приложения фильтруются) применяется в момент `establish()`:
 * после смены режимов приложений работающий фильтр нужно перезапустить.
 */
internal object LocalAdBlock {
    sealed interface Outcome {
        /** Фильтр запущен или перезапущен с актуальным планом. */
        data object Started : Outcome

        /** Нужно разрешение VPN — покажите [Intent] через startActivityForResult. */
        data class NeedPermission(val intent: Intent) : Outcome

        /** Основной VPN работает (или подключается) — запуск отложен до отключения. */
        data object TunnelRunning : Outcome

        /** В белом списке нет приложений с AdBlock — фильтр не нужен и остановлен. */
        data object NoApps : Outcome

        /** Ошибка запуска. */
        data class Failed(val message: String) : Outcome
    }

    /**
     * Реакция на выбор режима приложения: при режимах с AdBlock включает главный фильтр
     * (при необходимости скачивает списки), для «Только AdBlock» запускает локальный
     * DNS-фильтр, для остальных режимов — перезапускает его, если он работает.
     * Возвращает null, когда локальный фильтр не запущен и перезапускать нечего.
     */
    suspend fun onModeSelected(context: Context, mode: String): Outcome? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (AppModes.usesAdBlock(mode) && !masterEnabled(app)) {
            // Первое включение скачивает включённые списки — может занять несколько секунд.
            val error = runCatching { AdBlock(app.filesDir).change(true) }.exceptionOrNull()
            if (error != null) return@withContext Outcome.Failed(error.message ?: "Не удалось включить AdBlock")
        }
        if (mode == AppModes.ADBLOCK) startOrPostpone(app) else refreshIfRunning(app)
    }

    /** Включает главный AdBlock (если выключен) и запускает локальный DNS-фильтр. */
    suspend fun start(context: Context): Outcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!masterEnabled(app)) {
            val error = runCatching { AdBlock(app.filesDir).change(true) }.exceptionOrNull()
            if (error != null) return@withContext Outcome.Failed(error.message ?: "Не удалось включить AdBlock")
        }
        startOrPostpone(app)
    }

    /**
     * Перезапускает уже работающий фильтр с новым планом (смена режима, флажка, БС/ЧС, импорт).
     * null — фильтр не запущен, вмешиваться не нужно.
     */
    suspend fun refreshIfRunning(context: Context): Outcome? = withContext(Dispatchers.IO) {
        if (!AdBlockVpnService.running.value) return@withContext null
        applyPlan(context.applicationContext)
    }

    private fun masterEnabled(app: Context): Boolean =
        runCatching { AdBlock(app.filesDir).isMasterEnabled() }.getOrDefault(false)

    private suspend fun startOrPostpone(app: Context): Outcome {
        if (TunnelManager.running.value || TunnelManager.isConnecting.value) {
            // Android разрешает только один VPN: запустим локальный фильтр после отключения.
            AdBlockVpnService.markResumeAfterTunnel()
            return Outcome.TunnelRunning
        }
        return applyPlan(app)
    }

    private suspend fun applyPlan(app: Context): Outcome {
        val plan = runCatching { AppRouting.localPlan(app) }.getOrElse {
            return Outcome.Failed(it.message ?: "Не удалось построить план маршрутизации")
        }
        if (AppRouting.missingLocalAppsError(plan, app.packageName) != null) {
            if (AdBlockVpnService.running.value) AdBlockVpnService.stop(app)
            return Outcome.NoApps
        }
        val permission = AdBlockVpnService.permissionIntent(app)
        if (permission != null) return Outcome.NeedPermission(permission)
        // При работающем фильтре start() вызывает onStartCommand, который пересоздаёт TUN
        // с новым планом: addAllowedApplication/addDisallowedApplication работают только
        // в момент establish().
        val error = runCatching { AdBlockVpnService.start(app) }.exceptionOrNull()
        if (error != null) return Outcome.Failed(error.message ?: "Не удалось запустить локальный фильтр")
        return Outcome.Started
    }
}
