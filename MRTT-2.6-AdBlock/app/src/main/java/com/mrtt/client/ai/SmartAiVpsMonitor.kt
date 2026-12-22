package com.mrtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Автономный мониторинг и самодиагностика VPS-сервера MRTT через существующий
 * AdminApiClient (прямой канал -> автоматический fallback через MRTT-туннель).
 */
internal object SmartAiVpsMonitor {
    data class VpsReport(
        val host: String,
        val reachable: Boolean,
        val latencyMs: Int,
        val summary: String,
        val advice: String = "",
    )

    suspend fun inspectServer(context: Context): VpsReport = withContext(Dispatchers.IO) {
        val store = SettingsStore(context.applicationContext)
        val rawPeer = runCatching { store.peer.first() }.getOrDefault("").trim()
        val host = rawPeer.substringBefore(':').trim()
        if (host.isBlank()) {
            return@withContext VpsReport(
                host = "",
                reachable = false,
                latencyMs = 0,
                summary = "Адрес VPS в настройках MRTT не задан.",
            )
        }
        val port = rawPeer.substringAfter(':', "56000").toIntOrNull() ?: 56000
        val t0 = SystemClock.elapsedRealtime()
        val tcpOk = runCatching {
            Socket().use { s -> s.connect(InetSocketAddress(host, port), 3000) }
            true
        }.getOrDefault(false)
        val pingMs = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)

        val tunnelRunning = TunnelManager.running.value
        return@withContext when {
            tcpOk -> VpsReport(
                host = host,
                reachable = true,
                latencyMs = pingMs,
                summary = "VPS $host:$port доступен напрямую (${pingMs} мс). Туннель MRTT: ${if (tunnelRunning) "активен" else "выключен"}.",
                advice = if (pingMs > 180) "Задержка до VPS повышенная (${pingMs} мс) — проверьте транспорт/воркеры." else "Канал до VPS стабильный.",
            )
            tunnelRunning -> VpsReport(
                host = host,
                reachable = true,
                latencyMs = pingMs,
                summary = "Прямой доступ до $host:$port ограничен (возможны белые списки), но MRTT-туннель активен — админка/SSH пойдут через туннель.",
                advice = "Если админка отвечает Bad Gateway, разрешите INPUT на mrttraw0 для портов 56002 и 22 на сервере.",
            )
            else -> VpsReport(
                host = host,
                reachable = false,
                latencyMs = pingMs,
                summary = "VPS $host:$port не ответил за 3с, и MRTT-туннель выключен.",
                advice = "Включите туннель MRTT (VK/MAX TURN + Яндекс Маяк) для обхода белых списков.",
            )
        }
    }
}
