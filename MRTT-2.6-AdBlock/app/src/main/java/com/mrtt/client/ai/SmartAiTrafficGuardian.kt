package com.mrtt.client

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Автономный адаптивный контроллер трафика MRTT Smart AI (14 сетевых сценариев).
 * - Мгновенный O(1) hot-path с кэшем мёртвых сайтов (circuit breaker) и защитой от флаппинга маршрутов.
 * - Отличает «сайт сам мёртв» (не гоняем впустую через VPN!) от «сайт тормозит напрямую, но жив через VPN».
 * - Выдаёт целевые метки для непрерывного online-обучения OnDeviceDomainNet на каждом событии.
 */
internal object SmartAiTrafficGuardian {

    enum class TrafficScenario(val label: String) {
        RU_FAST_DIRECT("РФ-сайт быстрый напрямую"),
        RU_SLOW_FALLBACK_VPN("РФ-сайт тормозит напрямую -> автоперевод на VPN"),
        DNS_SUDDEN_FAILOVER("Текущий DNS отказал -> мгновенное переключение DNS"),
        GEO_AI_UNLOCK("AI-сервис с геоблокировкой -> Xbox/Comss DNS + VPN"),
        NEW_AD_INTERCEPTED("Появилась реклама -> мгновенно вырезана"),
        MEDIA_PROTECTED("Медиа/видео защищено от блокировки"),
        SLOW_MEDIA_BOOST("Медленная загрузка медиа/файла -> ускорение туннеля и DNS"),
        FOREIGN_VPN("Зарубежный ресурс -> VPN + самый быстрый DNS"),
        SITE_DEAD_DOWN("Сайт полностью мёртв -> не тратим ресурсы VPN"),
        ISP_DPI_THROTTLED("DPI-блокировка провайдера -> VPN + DoH/быстрый DNS"),
        CAPTIVE_PORTAL_DIRECT("Портал входа Wi-Fi -> всегда напрямую"),
        RU_CRITICAL_DIRECT("Банк / Госуслуги РФ -> строго напрямую с РФ DNS"),
        FLAP_STABILIZED("Защита от скачков -> удерживаем стабильный маршрут"),
        TELEMETRY_FLOOD_BLOCKED("Фоновый спам телеметрии -> мгновенно вырезан"),
        GAME_DIRECT_LOW_PING("Игра: прямой маршрут к серверу (минимальный пинг)"),
        GAME_BROKEN_DOMAIN_VPN_BYPASS("Игра: домен заблокирован/сломан -> обход через VPN + игровой DNS"),
        GAME_PING_SPIKE_STABILIZE("Игра: скачок пинга -> переключение на стабильный канал"),
        VOICE_VIDEO_CALL_LOW_JITTER("Звонок (голос/видео) -> стабильный канал без обрывов"),
        MESSENGER_KEEPALIVE("Мессенджер -> приоритетный стабильный канал"),
        LARGE_UPDATE_CDN_BOOST("Скачивание обновлений/игр -> максимальная пропускная способность"),
        DNS_SPOOF_DETECTED_ENCRYPTED_FAILOVER("Подмена UDP DNS (ТСПУ) -> переход на DoH / Quad9"),
    }

    data class LiveTrafficSignal(
        val domain: String,
        val isRussian: Boolean,
        val isProtectedForeign: Boolean,
        val isGeoAi: Boolean,
        val isMedia: Boolean,
        val directReachable: Boolean = true,
        val directLatencyMs: Int = 0,
        val tunnelReachable: Boolean = true,
        val dnsNxDomain: Boolean = false,
        val dnsSpoofDetected: Boolean = false,
        val httpStatus: Int = 200,
        val activeDnsId: String = "auto",
        val activeDnsFailed: Boolean = false,
        val fastestDnsId: String = "",
        val fastestDnsMs: Int = 0,
        val inAdAllow: Boolean = false,
        val repeatCount: Int = 1,
    )

    data class AdaptiveDecision(
        val scenario: TrafficScenario,
        val route: AiRouteAction,
        val adAction: AiAdAction,
        val contentKind: AiContentKind,
        val dnsPreset: String,
        val shouldSwitchGlobalDns: Boolean,
        val shouldBoostTunnel: Boolean,
        val shouldAutoBlockAd: Boolean,
        val skipTunnelWaste: Boolean,
        val trainTargetRussian: Float,
        val trainTargetAd: Float,
        val trainTargetMedia: Float,
        val trainTargetDirect: Float,
        val reason: String,
    )

    private data class DnsHealth(
        var okCount: Int = 0,
        var failCount: Int = 0,
        var emaLatencyMs: Float = 80f,
    )

    private data class RouteFlipRecord(
        val lastRoute: AiRouteAction,
        val switchedAtMs: Long,
    )

    private val CAPTIVE_PORTALS = setOf(
        "connectivitycheck.gstatic.com",
        "captive.apple.com",
        "msftconnecttest.com",
        "www.msftconnecttest.com",
        "detectportal.firefox.com",
        "clients3.google.com",
        "nmcheck.gnome.org",
    )

    private val RU_CRITICAL_SERVICES = setOf(
        "gosuslugi.ru", "esia.gosuslugi.ru", "sberbank.ru", "online.sberbank.ru",
        "tbank.ru", "alfabank.ru", "vtb.ru", "nalog.gov.ru", "sbp.nspk.ru",
        "nspk.ru", "cbr.ru", "mos.ru", "pochta.ru",
    )

    private val VOICE_CALL_DOMAINS = setOf(
        "discord.gg", "discord.media", "zoom.us", "meet.google.com", "teams.microsoft.com",
    )

    private val MESSENGER_DOMAINS = setOf(
        "telegram.org", "t.me", "whatsapp.com", "whatsapp.net", "signal.org",
    )

    private val UPDATE_CDN_DOMAINS = setOf(
        "play.googleapis.com", "gvt1.com", "dl.google.com", "rustore.ru", "steamstatic.com",
    )

    @Volatile private var gameModeUntilMs: Long = 0L
    private const val GAME_MODE_HOLD_MS = 300_000L // 5 минут приоритета игры

    fun isGameModeActive(nowMs: Long = currentTimeMs()): Boolean = nowMs < gameModeUntilMs

    fun activateGameMode(nowMs: Long = currentTimeMs()) {
        gameModeUntilMs = nowMs + GAME_MODE_HOLD_MS
    }

    private val dnsHealthMap = ConcurrentHashMap<String, DnsHealth>()
    private val domainLastGoodDns = ConcurrentHashMap<String, String>()
    private val deadDomainsUntilMs = ConcurrentHashMap<String, Long>()
    private val lastRouteFlip = ConcurrentHashMap<String, RouteFlipRecord>()

    private const val DEAD_CIRCUIT_TTL_MS = 180_000L // 3 минуты не дёргаем мёртвый сайт
    private const val FLAP_GUARD_MS = 120_000L       // 2 минуты защита от скачков DIRECT <-> VPN

    fun recordDnsOutcome(presetId: String, domain: String, ok: Boolean, latencyMs: Int) {
        if (presetId.isBlank()) return
        val h = dnsHealthMap.getOrPut(presetId) { DnsHealth() }
        synchronized(h) {
            if (ok) {
                h.okCount++
                h.failCount = (h.failCount - 1).coerceAtLeast(0)
                if (latencyMs > 0) h.emaLatencyMs = h.emaLatencyMs * 0.7f + latencyMs * 0.3f
                if (domain.isNotBlank()) domainLastGoodDns[domain] = presetId
            } else {
                h.failCount++
            }
        }
    }

    fun isDnsDegraded(presetId: String): Boolean {
        val h = dnsHealthMap[presetId] ?: return false
        synchronized(h) {
            return h.failCount >= 2 || h.emaLatencyMs > 1200f
        }
    }

    fun markDomainDead(domain: String, nowMs: Long = currentTimeMs()) {
        deadDomainsUntilMs[domain] = nowMs + DEAD_CIRCUIT_TTL_MS
        if (deadDomainsUntilMs.size > 512) deadDomainsUntilMs.clear()
    }

    fun isDomainInDeadCache(domain: String, nowMs: Long = currentTimeMs()): Boolean {
        val until = deadDomainsUntilMs[domain] ?: return false
        if (nowMs >= until) {
            deadDomainsUntilMs.remove(domain)
            return false
        }
        return true
    }

    fun recordRouteChoice(domain: String, route: AiRouteAction, nowMs: Long = currentTimeMs()) {
        lastRouteFlip[domain] = RouteFlipRecord(route, nowMs)
    }

    fun lastGoodDnsFor(domain: String): String? = domainLastGoodDns[domain]

    fun resetHealth() {
        dnsHealthMap.clear()
        domainLastGoodDns.clear()
        deadDomainsUntilMs.clear()
        lastRouteFlip.clear()
        gameModeUntilMs = 0L
    }

    private fun currentTimeMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    /**
     * Мгновенно принимает адаптивное решение по 14 сетевым сценариям.
     */
    fun evaluateScenario(sig: LiveTrafficSignal, nowMs: Long = currentTimeMs()): AdaptiveDecision {
        val d = sig.domain.trim().lowercase().trimEnd('.')

        // Сценарий 11: Captive-портал Wi-Fi — строго напрямую, никогда не блокируем и не ломаем вход в Wi-Fi
        if (CAPTIVE_PORTALS.any { d == it || d.endsWith(".$it") }) {
            return AdaptiveDecision(
                scenario = TrafficScenario.CAPTIVE_PORTAL_DIRECT,
                route = AiRouteAction.DIRECT,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = "operator",
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = true,
                trainTargetRussian = 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 1f,
                reason = "Системная проверка Wi-Fi/Captive-портала — всегда напрямую",
            )
        }

        // Сценарий 5 & 14: Реклама или фоновый спам телеметрии (мгновенно вырезаем без ожидания)
        val adSig = AdSignatureEngine.match(d)
        if (adSig.isAd && !sig.inAdAllow) {
            val isFlood = sig.repeatCount >= 3 || d.contains("telemetry") || d.contains("metrics") || d.contains("appmetrica") || d.contains("analytics")
            return AdaptiveDecision(
                scenario = if (isFlood) TrafficScenario.TELEMETRY_FLOOD_BLOCKED else TrafficScenario.NEW_AD_INTERCEPTED,
                route = if (sig.isRussian) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.BLOCK,
                contentKind = AiContentKind.AD_TRACKER,
                dnsPreset = sig.fastestDnsId.ifBlank { sig.activeDnsId },
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = true,
                skipTunnelWaste = true,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 1f,
                trainTargetMedia = 0f,
                trainTargetDirect = if (sig.isRussian) 1f else 0f,
                reason = if (isFlood) "Фоновый спам телеметрии (${adSig.signature}) — заблокирован" else "${adSig.signature} — мгновенная блокировка в AdBlock",
            )
        }

        // Сценарии 15, 16, 17: 100% определение игры (максимальная скорость, минимальный пинг, без обрывов)
        val gameMatch = GameSignatureEngine.match(d)
        if (gameMatch.isGame) {
            activateGameMode(nowMs)
            val gameDns = sig.fastestDnsId.ifBlank { if (!sig.directReachable) "xbox" else "cloudflare" }
            // Сценарий 16: домен игры сломан/заблокирован напрямую, но доступен через VPN -> мгновенно в VPN!
            if (!sig.directReachable && sig.tunnelReachable) {
                recordRouteChoice(d, AiRouteAction.VPN, nowMs)
                return AdaptiveDecision(
                    scenario = TrafficScenario.GAME_BROKEN_DOMAIN_VPN_BYPASS,
                    route = AiRouteAction.VPN,
                    adAction = AiAdAction.ALLOW,
                    contentKind = AiContentKind.CONTENT,
                    dnsPreset = gameDns,
                    shouldSwitchGlobalDns = gameDns != sig.activeDnsId,
                    shouldBoostTunnel = true,
                    shouldAutoBlockAd = false,
                    skipTunnelWaste = false,
                    trainTargetRussian = 0f,
                    trainTargetAd = 0f,
                    trainTargetMedia = 0f,
                    trainTargetDirect = 0f,
                    reason = "${gameMatch.label}: домен недоступен напрямую -> VPN + игровой DNS ($gameDns)",
                )
            }
            // Сценарий 17: скачок пинга (> 140 мс напрямую) -> стабилизируем через лучший маршрут и быстрый DNS
            if (sig.directLatencyMs > 140 && sig.tunnelReachable) {
                recordRouteChoice(d, AiRouteAction.VPN, nowMs)
                return AdaptiveDecision(
                    scenario = TrafficScenario.GAME_PING_SPIKE_STABILIZE,
                    route = AiRouteAction.VPN,
                    adAction = AiAdAction.ALLOW,
                    contentKind = AiContentKind.CONTENT,
                    dnsPreset = gameDns,
                    shouldSwitchGlobalDns = gameDns != sig.activeDnsId,
                    shouldBoostTunnel = true,
                    shouldAutoBlockAd = false,
                    skipTunnelWaste = false,
                    trainTargetRussian = if (sig.isRussian) 1f else 0f,
                    trainTargetAd = 0f,
                    trainTargetMedia = 0f,
                    trainTargetDirect = 0f,
                    reason = "${gameMatch.label}: скачок пинга (${sig.directLatencyMs} мс) -> стабилизация через VPN + $gameDns",
                )
            }
            // Сценарий 15: игровой сервер доступен напрямую с низким пингом -> прямой кратчайший путь без лишних хопов!
            recordRouteChoice(d, AiRouteAction.DIRECT, nowMs)
            return AdaptiveDecision(
                scenario = TrafficScenario.GAME_DIRECT_LOW_PING,
                route = AiRouteAction.DIRECT,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = gameDns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = true,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 1f,
                reason = "${gameMatch.label}: прямой кратчайший маршрут на сервер (${sig.directLatencyMs} мс), фоновые зонды приостановлены",
            )
        }

        // Сценарий 18: Голосовые и видеозвонки (стабильность без обрывов и без ложного AdBlock)
        if (VOICE_CALL_DOMAINS.any { d == it || d.endsWith(".$it") }) {
            val dns = sig.fastestDnsId.ifBlank { "cloudflare" }
            return AdaptiveDecision(
                scenario = TrafficScenario.VOICE_VIDEO_CALL_LOW_JITTER,
                route = AiRouteAction.VPN,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.MEDIA,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 1f,
                trainTargetDirect = 0f,
                reason = "Голосовой/видеозвонок -> стабильный канал с минимальным джиттером ($dns)",
            )
        }

        // Сценарий 19: Мессенджеры (приоритетный keepalive, уведомления не пропадают)
        if (MESSENGER_DOMAINS.any { d == it || d.endsWith(".$it") }) {
            val dns = sig.fastestDnsId.ifBlank { "cloudflare" }
            return AdaptiveDecision(
                scenario = TrafficScenario.MESSENGER_KEEPALIVE,
                route = AiRouteAction.VPN,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 0f,
                reason = "Мессенджер -> стабильный приоритетный VPN-канал ($dns)",
            )
        }

        // Сценарий 20: Магазины приложений и загрузка крупных обновлений/патчей
        if (UPDATE_CDN_DOMAINS.any { d == it || d.endsWith(".$it") }) {
            val dns = sig.fastestDnsId.ifBlank { if (sig.isRussian) "yandex" else "cloudflare" }
            return AdaptiveDecision(
                scenario = TrafficScenario.LARGE_UPDATE_CDN_BOOST,
                route = if (sig.isRussian && sig.directReachable) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.MEDIA,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 1f,
                trainTargetDirect = if (sig.isRussian) 1f else 0f,
                reason = "CDN обновлений/загрузок -> максимальная скорость без AdBlock ($dns)",
            )
        }

        // Сценарий 21: Обнаружена подмена обычного UDP DNS (8.8.8.8 / 1.1.1.1 -> ложный NXDOMAIN)
        // Немедленно уходим на зашифрованный DoH (doh-cloudflare) или чистый Quad9 (9.9.9.9)!
        if (sig.dnsSpoofDetected) {
            val safeDns = if (sig.activeDnsId == "quad9") "doh-cloudflare" else "doh-cloudflare"
            return AdaptiveDecision(
                scenario = TrafficScenario.DNS_SPOOF_DETECTED_ENCRYPTED_FAILOVER,
                route = if (sig.isRussian && sig.directReachable) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = safeDns,
                shouldSwitchGlobalDns = sig.activeDnsId != safeDns && sig.activeDnsId != "quad9" && !sig.activeDnsId.startsWith("doh-"),
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = if (sig.isRussian) 1f else 0f,
                reason = "Перехват/подмена UDP DNS провайдером -> переключение на зашифрованный DNS ($safeDns / Quad9)",
            )
        }

        // Сценарий 9: Сайт полностью мёртв (лёг сервер: 5xx, NXDOMAIN, либо не отвечает НИ напрямую, НИ через VPN!)
        // НЕ переводим мёртвый РФ-сайт на VPN и НЕ тратим ресурсы туннеля!
        val serverDown = sig.dnsNxDomain ||
            sig.httpStatus in 500..599 ||
            (!sig.directReachable && !sig.tunnelReachable) ||
            isDomainInDeadCache(d, nowMs)
        if (serverDown) {
            markDomainDead(d, nowMs)
            return AdaptiveDecision(
                scenario = TrafficScenario.SITE_DEAD_DOWN,
                route = if (sig.isRussian) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = sig.activeDnsId,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = true,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = if (sig.isRussian) 1f else 0f,
                reason = "Сайт сам недоступен (HTTP ${sig.httpStatus} / NXDOMAIN / нет ответа нигде) — не тратим VPN-туннель (пауза 3 мин)",
            )
        }

        // Сценарий 7: Долгая загрузка медиа/картинок/файлов (> 2500 мс)
        if (sig.isMedia && (!sig.directReachable || sig.directLatencyMs > 2500)) {
            val dns = sig.fastestDnsId.ifBlank { if (sig.isRussian) "yandex" else "cloudflare" }
            return AdaptiveDecision(
                scenario = TrafficScenario.SLOW_MEDIA_BOOST,
                route = if (sig.isRussian && sig.directReachable && sig.directLatencyMs <= 2500) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.MEDIA,
                dnsPreset = dns,
                shouldSwitchGlobalDns = dns != sig.activeDnsId,
                shouldBoostTunnel = true,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 1f,
                trainTargetDirect = 0f,
                reason = "Медиа/файл грузится долго (${sig.directLatencyMs} мс) — ускорение DNS ($dns) и защита от AdBlock",
            )
        }

        // Сценарий 6: Медиа/видео CDN
        if (sig.isMedia) {
            return AdaptiveDecision(
                scenario = TrafficScenario.MEDIA_PROTECTED,
                route = if (sig.isRussian && !sig.isProtectedForeign) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.MEDIA,
                dnsPreset = sig.fastestDnsId.ifBlank { if (sig.isRussian) "yandex" else "cloudflare" },
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 1f,
                trainTargetDirect = if (sig.isRussian) 1f else 0f,
                reason = "Медиа/CDN-контент защищён от блокировки",
            )
        }

        // Сценарий 4: Gemini / Google AI Studio / геоблокированный AI-сервис
        if (sig.isGeoAi) {
            val geoBlocked = !sig.directReachable || sig.httpStatus == 403 || sig.httpStatus == 451 || sig.activeDnsFailed
            val bestUnlock = sig.fastestDnsId.takeIf { it == "xbox" || it == "comss" } ?: "xbox"
            return AdaptiveDecision(
                scenario = TrafficScenario.GEO_AI_UNLOCK,
                route = AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = if (geoBlocked) bestUnlock else sig.fastestDnsId.ifBlank { bestUnlock },
                shouldSwitchGlobalDns = geoBlocked && bestUnlock != sig.activeDnsId,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 0f,
                reason = if (geoBlocked) "AI-сервис ограничен (HTTP ${sig.httpStatus}) -> переключён на $bestUnlock + VPN"
                else "AI-сервис -> VPN + быстрый разблокирующий DNS ($bestUnlock)",
            )
        }

        // Сценарий 3: Внезапный отказ текущего DNS ИЛИ сайт не пускает (403/451) -> мгновенное переключение на ДРУГОЙ DNS
        if (sig.activeDnsFailed || sig.httpStatus == 403 || sig.httpStatus == 451 || isDnsDegraded(sig.activeDnsId)) {
            val backup = sig.fastestDnsId.takeIf { it.isNotBlank() && it != sig.activeDnsId }
                ?: when {
                    sig.isRussian -> if (sig.activeDnsId == "yandex") "nsdi" else "yandex"
                    sig.activeDnsId == "xbox" -> "comss"
                    sig.activeDnsId == "cloudflare" -> "xbox"
                    else -> "xbox"
                }
            return AdaptiveDecision(
                scenario = TrafficScenario.DNS_SUDDEN_FAILOVER,
                route = if (sig.isRussian && sig.directReachable && sig.directLatencyMs <= 2500) AiRouteAction.DIRECT else AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = backup,
                shouldSwitchGlobalDns = backup != sig.activeDnsId,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = if (sig.isRussian && sig.directReachable && sig.directLatencyMs <= 2500) 1f else 0f,
                reason = "Сайт не пускает / DNS «${sig.activeDnsId}» отказал (HTTP ${sig.httpStatus}) -> автопереключение на «$backup»",
            )
        }

        // Сценарий 12: Критичные российские банки и госсервисы (Сбер, Т-Банк, Госуслуги, ФНС, СБП)
        if (RU_CRITICAL_SERVICES.any { d == it || d.endsWith(".$it") } && sig.directReachable) {
            val dns = sig.fastestDnsId.takeIf { it == "yandex" || it == "nsdi" || it == "msk-ix" } ?: "yandex"
            return AdaptiveDecision(
                scenario = TrafficScenario.RU_CRITICAL_DIRECT,
                route = AiRouteAction.DIRECT,
                adAction = AiAdAction.ALLOW,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 1f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 1f,
                reason = "Банк/госсервис РФ -> строго напрямую с РФ DNS ($dns) во избежание антифрод-блокировки",
            )
        }

        // Сценарий 13: Защита от флаппинга маршрутов (если недавно уже переключили — держим стабильный маршрут)
        val desiredRoute = when {
            sig.isProtectedForeign -> AiRouteAction.VPN
            sig.isRussian && (!sig.directReachable || sig.directLatencyMs > 2500) -> AiRouteAction.VPN
            sig.isRussian -> AiRouteAction.DIRECT
            else -> AiRouteAction.VPN
        }
        val prevFlip = lastRouteFlip[d]
        if (prevFlip != null && prevFlip.lastRoute != desiredRoute && (nowMs - prevFlip.switchedAtMs) < FLAP_GUARD_MS && !sig.isProtectedForeign) {
            return AdaptiveDecision(
                scenario = TrafficScenario.FLAP_STABILIZED,
                route = prevFlip.lastRoute,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = sig.fastestDnsId.ifBlank { sig.activeDnsId },
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = if (sig.isRussian) 1f else 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = if (prevFlip.lastRoute == AiRouteAction.DIRECT) 1f else 0f,
                reason = "Стабилизация маршрута (защита от скачков DIRECT<->VPN)",
            )
        }
        recordRouteChoice(d, desiredRoute, nowMs)

        // Сценарий 2: Российский сайт напрямую тормозит/недоступен, НО жив через VPN -> перевод на VPN
        if (sig.isRussian && (!sig.directReachable || sig.directLatencyMs > 2500) && sig.tunnelReachable) {
            val dns = sig.fastestDnsId.ifBlank { "yandex" }
            return AdaptiveDecision(
                scenario = TrafficScenario.RU_SLOW_FALLBACK_VPN,
                route = AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 1f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 0f,
                reason = "РФ-сайт тормозит напрямую (${sig.directLatencyMs} мс), но жив через VPN -> переведён на VPN",
            )
        }

        // Сценарий 1: Российский сайт быстрый напрямую
        if (sig.isRussian && !sig.isProtectedForeign) {
            val dns = sig.fastestDnsId.ifBlank { "yandex" }
            return AdaptiveDecision(
                scenario = TrafficScenario.RU_FAST_DIRECT,
                route = AiRouteAction.DIRECT,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 1f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 1f,
                reason = "РФ-сайт быстро отвечает напрямую -> Напрямую + $dns",
            )
        }

        // Сценарий 10: DPI-блокировка провайдера (DNS отвечает, но прямой TCP рвётся/висит, а через VPN работает)
        if (!sig.isRussian && !sig.directReachable && sig.tunnelReachable) {
            val dns = sig.fastestDnsId.ifBlank { "doh-cloudflare" }
            return AdaptiveDecision(
                scenario = TrafficScenario.ISP_DPI_THROTTLED,
                route = AiRouteAction.VPN,
                adAction = AiAdAction.IGNORE,
                contentKind = AiContentKind.CONTENT,
                dnsPreset = dns,
                shouldSwitchGlobalDns = false,
                shouldBoostTunnel = false,
                shouldAutoBlockAd = false,
                skipTunnelWaste = false,
                trainTargetRussian = 0f,
                trainTargetAd = 0f,
                trainTargetMedia = 0f,
                trainTargetDirect = 0f,
                reason = "Обнаружена DPI-блокировка провайдера -> VPN + $dns",
            )
        }

        // Сценарий 8: Зарубежный ресурс -> VPN + самый быстрый DNS
        val dns = sig.fastestDnsId.ifBlank { "cloudflare" }
        return AdaptiveDecision(
            scenario = TrafficScenario.FOREIGN_VPN,
            route = AiRouteAction.VPN,
            adAction = AiAdAction.IGNORE,
            contentKind = AiContentKind.CONTENT,
            dnsPreset = dns,
            shouldSwitchGlobalDns = false,
            shouldBoostTunnel = false,
            shouldAutoBlockAd = false,
            skipTunnelWaste = false,
            trainTargetRussian = 0f,
            trainTargetAd = 0f,
            trainTargetMedia = 0f,
            trainTargetDirect = 0f,
            reason = "Зарубежный ресурс -> VPN + самый быстрый DNS ($dns)",
        )
    }
}
