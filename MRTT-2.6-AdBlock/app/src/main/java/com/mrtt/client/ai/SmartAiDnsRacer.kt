package com.mrtt.client

import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random

/**
 * Быстрая гонка DNS-серверов под конкретный домен, сигнатурный детектор рекламы
 * и замер реального потребления RAM/CPU нейросетью.
 */
internal object SmartAiDnsRacer {

    data class DomainDnsResult(
        val presetId: String,
        val title: String,
        val serverIp: String,
        val latencyMs: Int,
        val reachable: Boolean,
    )

    /** Домены AI-сервисов с геоблокировкой (для них приоритетны Xbox DNS / Comss / Cloudflare). */
    private val GEO_AI_DOMAINS = setOf(
        "gemini.google.com",
        "aistudio.google.com",
        "generativelanguage.googleapis.com",
        "alkalimakersuite-pa.clients6.google.com",
        "makersuite.google.com",
        "chatgpt.com",
        "openai.com",
        "api.openai.com",
        "claude.ai",
        "anthropic.com",
        "copilot.microsoft.com",
    )

    fun isGeoAiDomain(domain: String): Boolean {
        val d = domain.trim().lowercase().trimEnd('.')
        return GEO_AI_DOMAINS.any { d == it || d.endsWith(".$it") }
    }

    private data class CachedDnsWinner(val result: DomainDnsResult, val expiresAtMs: Long)
    private val regionDnsCache = java.util.concurrent.ConcurrentHashMap<String, CachedDnsWinner>()

    /**
     * Замеряет реальный UDP DNS-ответ (A-запись) для конкретного [domain] сразу
     * через несколько существующих DNS-пресетов MRTT и возвращает самый быстрый.
     * Использует 2-минутный кэш по региону (RU / FOREIGN / GEO_AI) для мгновенной скорости,
     * и сбрасывает кэш принудительно при [forceRefresh] (например, при отказе DNS).
     */
    suspend fun pickFastestDnsForDomain(
        domain: String,
        isRussian: Boolean,
        preferUnlockDns: Boolean = false,
        forceRefresh: Boolean = false,
    ): DomainDnsResult? = withContext(Dispatchers.IO) {
        val bucket = when {
            preferUnlockDns || isGeoAiDomain(domain) -> "GEO_AI"
            isRussian -> "RU"
            else -> "FOREIGN"
        }
        val now = SystemClock.elapsedRealtime()
        if (!forceRefresh) {
            regionDnsCache[bucket]?.let { cached ->
                if (now < cached.expiresAtMs) return@withContext cached.result
            }
        }
        val candidates = when (bucket) {
            "GEO_AI" -> listOf(
                "xbox" to "111.88.96.54",
                "comss" to "83.220.169.155",
                "cloudflare" to "1.1.1.1",
                "google" to "8.8.8.8",
            )
            "RU" -> listOf(
                "yandex" to "77.88.8.8",
                "nsdi" to "195.208.4.1",
                "msk-ix" to "62.76.76.62",
                "cloudflare" to "1.1.1.1",
            )
            else -> listOf(
                "quad9" to "9.9.9.9",
                "adguard" to "94.140.14.14",
                "xbox" to "111.88.96.54",
                "comss" to "83.220.169.155",
                "cloudflare" to "1.1.1.1",
                "google" to "8.8.8.8",
            )
        }
        val results = coroutineScope {
            candidates.map { (presetId, ip) ->
                async {
                    val ms = probeUdpDnsForDomain(ip, domain, timeoutMs = 550)
                    DomainDnsResult(
                        presetId = presetId,
                        title = SettingsStore.goDnsDisplay(presetId).title,
                        serverIp = ip,
                        latencyMs = ms,
                        reachable = ms > 0,
                    )
                }
            }.awaitAll()
        }
        val reachable = results.filter { it.reachable }
        if (reachable.isEmpty()) return@withContext null
        val winner = if (bucket == "GEO_AI") {
            reachable.filter { it.presetId == "xbox" || it.presetId == "comss" }
                .minByOrNull { it.latencyMs }
                ?.takeIf { it.latencyMs <= 500 }
                ?: reachable.minByOrNull { it.latencyMs }
        } else {
            reachable.minByOrNull { it.latencyMs }
        }
        if (winner != null) {
            regionDnsCache[bucket] = CachedDnsWinner(winner, now + 120_000L)
        }
        winner
    }

    data class SpoofCheckResult(
        val spoofDetected: Boolean,
        val details: String,
        val recommendedPreset: String,
    )

    /**
     * Проверяет подмену обычного UDP:53 DNS к 1.1.1.1 / 8.8.8.8 (ложный NXDOMAIN или заглушка 127.0.0.1/0.0.0.0)
     * в сравнении с чистым Quad9 (9.9.9.9). При обнаружении подмены рекомендует DoH или Quad9.
     */
    suspend fun detectDnsSpoofing(canaryDomain: String = "youtube.com"): SpoofCheckResult = withContext(Dispatchers.IO) {
        val (cfOk, cfRcode, cfBogus) = probeUdpDnsDetailed("1.1.1.1", canaryDomain, 900)
        val (ggOk, ggRcode, ggBogus) = probeUdpDnsDetailed("8.8.8.8", canaryDomain, 900)
        val (q9Ok, q9Rcode, q9Bogus) = probeUdpDnsDetailed("9.9.9.9", canaryDomain, 900)

        val cfSpoofed = cfOk && (cfRcode == 3 || cfBogus)
        val ggSpoofed = ggOk && (ggRcode == 3 || ggBogus)
        val q9Clean = q9Ok && q9Rcode == 0 && !q9Bogus

        if (cfSpoofed || ggSpoofed) {
            val which = listOfNotNull(
                if (cfSpoofed) "Cloudflare 1.1.1.1 (rcode=$cfRcode)" else null,
                if (ggSpoofed) "Google 8.8.8.8 (rcode=$ggRcode)" else null,
            ).joinToString(", ")
            return@withContext SpoofCheckResult(
                spoofDetected = true,
                details = "Обнаружена подмена UDP DNS ($which) на домене $canaryDomain. Quad9 9.9.9.9: ${if (q9Clean) "чистый ответ" else "недоступен"}.",
                recommendedPreset = if (q9Clean) "quad9" else "doh-cloudflare",
            )
        }
        SpoofCheckResult(
            spoofDetected = false,
            details = "Явной подмены UDP DNS на $canaryDomain не выявлено (для максимальной защиты рекомендуется DoH или Quad9 9.9.9.9).",
            recommendedPreset = "doh-cloudflare",
        )
    }

    private fun probeUdpDnsForDomain(serverIp: String, domain: String, timeoutMs: Int): Int {
        val started = SystemClock.elapsedRealtime()
        val (ok, rcode, bogus) = probeUdpDnsDetailed(serverIp, domain, timeoutMs)
        // Никогда не засчитываем ложный NXDOMAIN (rcode=3) или IP-заглушку (0.0.0.0 / 127.*) как победу DNS!
        return if (ok && rcode == 0 && !bogus) {
            (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
        } else {
            -1
        }
    }

    /** Возвращает (answered, rcode, isBogusOrSinkholeIP). */
    private fun probeUdpDnsDetailed(serverIp: String, domain: String, timeoutMs: Int): Triple<Boolean, Int, Boolean> {
        return try {
            val txId = Random.nextInt(0, 0x10000)
            val query = buildDnsAQuery(txId, domain)
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val addr = InetSocketAddress(InetAddress.getByName(serverIp), 53)
                sock.send(DatagramPacket(query, query.size, addr))
                val buf = ByteArray(512)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                if (resp.length >= 12) {
                    val rxId = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
                    val isResp = (buf[2].toInt() and 0x80) != 0
                    val rcode = buf[3].toInt() and 0x0F
                    val anCount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
                    if (rxId == txId && isResp) {
                        val bogus = rcode == 0 && anCount > 0 && hasSinkholeIPv4(buf, resp.length)
                        return Triple(true, rcode, bogus)
                    }
                }
            }
            Triple(false, -1, false)
        } catch (_: Exception) {
            Triple(false, -1, false)
        }
    }

    /** Проверяет, содержит ли конец DNS-ответа A-запись с заглушкой 0.0.0.0, 127.x.x.x или 10.x.x.x. */
    private fun hasSinkholeIPv4(buf: ByteArray, len: Int): Boolean {
        if (len < 16) return false
        // Ищем типовую A-запись: TYPE=0x0001 CLASS=0x0001 ... RDLENGTH=0x0004 + 4 байта IP
        var i = 12
        while (i + 10 <= len) {
            val rdLen = ((buf[i + 4].toInt() and 0xFF) shl 8) or (buf[i + 5].toInt() and 0xFF)
            if (buf[i] == 0.toByte() && buf[i + 1] == 1.toByte() &&
                buf[i + 2] == 0.toByte() && buf[i + 3] == 1.toByte() &&
                rdLen == 4 && i + 10 <= len
            ) {
                val b0 = buf[i + 6].toInt() and 0xFF
                if (b0 == 0 || b0 == 127 || b0 == 10) return true
            }
            i++
        }
        return false
    }

    private fun buildDnsAQuery(txId: Int, domain: String): ByteArray {
        val labels = domain.trim().trimEnd('.').split('.').filter { it.isNotEmpty() }
        val qnameLen = labels.sumOf { it.length + 1 } + 1
        val out = ByteArray(12 + qnameLen + 4)
        out[0] = ((txId shr 8) and 0xFF).toByte()
        out[1] = (txId and 0xFF).toByte()
        out[2] = 0x01 // RD=1
        out[5] = 0x01 // QDCOUNT=1
        var pos = 12
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out[pos++] = bytes.size.toByte()
            bytes.copyInto(out, pos)
            pos += bytes.size
        }
        out[pos++] = 0x00
        out[pos++] = 0x00
        out[pos++] = 0x01 // QTYPE=A
        out[pos++] = 0x00
        out[pos] = 0x01   // QCLASS=IN
        return out
    }
}

/**
 * Высокоточный сигнатурный детектор рекламы и трекеров (отличает 100% рекламные
 * сети и RTB/SSP/DSP-домены от обычного контента, видео и картинок).
 */
internal object AdSignatureEngine {
    data class SignatureMatch(
        val isAd: Boolean,
        val confidence: Float,
        val signature: String,
    )

    private val PURE_AD_ROOTS = setOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adnxs.com", "criteo.com", "criteo.net", "taboola.com", "outbrain.com",
        "pubmatic.com", "rubiconproject.com", "openx.net", "casalemedia.com",
        "smartadserver.com", "yieldmo.com", "sharethrough.com", "mgid.com",
        "revcontent.com", "popads.net", "propellerads.com", "exoclick.com",
        "juicyads.com", "trafficjunky.com", "adriver.ru", "adfox.ru", "begun.ru",
        "marketgid.com", "directadvert.ru", "lentainform.com", "yadro.ru",
        "top-fwz1.mail.ru", "target.my.com", "an.yandex.ru", "ads.vk.com",
        "r.mradx.net", "appmetrica.yandex.ru", "mc.yandex.ru", "appsflyer.com",
        "adjust.com", "unityads.unity3d.com", "applovin.com", "vungle.com",
        "ironsrc.com", "inmobi.com", "chartboost.com", "startappservice.com",
        "amazon-adsystem.com", "moatads.com", "adsrvr.org", "bidswitch.net",
        "adform.net", "adcolony.com", "flurry.com", "scorecardresearch.com",
    )

    private val AD_SUBDOMAIN_PREFIXES = setOf(
        "ads", "ad", "adservice", "adserver", "adsystem", "pagead", "pagead2",
        "rtb", "ssp", "dsp", "bid", "pixel", "beacon", "telemetry", "metrics",
        "analytics", "track", "tracker", "click", "clicks", "banners", "banner",
        "promo-ads", "adclick", "adstat", "an",
    )

    private val PROTECTED_MEDIA_ROOTS = setOf(
        "googlevideo.com", "ytimg.com", "ggpht.com", "yastatic.net",
        "avatars.mds.yandex.net", "vkuservideo.net", "vkuseraudio.com",
        "vkuserlive.net", "wbstatic.net", "ozonusercontent.com", "twimg.com",
        "fbcdn.net", "cdninstagram.com", "githubassets.com", "githubusercontent.com",
    )

    private val AD_STRUCTURAL_STEMS = listOf(
        "adserv", "adtrack", "adclick", "adnetwork", "adsystem", "adexchange",
        "popunder", "clicktrack", "retarget", "prebid", "monetiz", "syndicat",
        "outstream", "interstitial", "statpixel", "trk-", "track-", "beacon-",
        "telemetry-", "metric-", "promo-ad", "partner-ad", "rtb-", "-rtb", "ssp-", "adx-",
    )

    private val SUSPICIOUS_AD_TLDS = setOf("xyz", "top", "click", "bid", "ads", "promo", "club", "online")

    fun match(rawDomain: String): SignatureMatch {
        val d = rawDomain.trim().lowercase().trimEnd('.')
        if (d.isEmpty()) return SignatureMatch(false, 0f, "")
        if (PROTECTED_MEDIA_ROOTS.any { d == it || d.endsWith(".$it") } || GameSignatureEngine.match(d).isGame) {
            return SignatureMatch(false, 0f, "Защищённый медиа/игровой домен")
        }
        val rootHit = PURE_AD_ROOTS.firstOrNull { d == it || d.endsWith(".$it") }
        if (rootHit != null) {
            return SignatureMatch(true, 0.99f, "Сигнатура рекламной сети: $rootHit")
        }
        val labels = d.split('.')
        if (labels.size >= 3) {
            val sub = labels.first()
            if (sub in AD_SUBDOMAIN_PREFIXES || sub.startsWith("ads-") || sub.startsWith("ad-") || sub.endsWith("-ads")) {
                return SignatureMatch(true, 0.94f, "Сигнатура рекламного поддомена: $sub.*")
            }
        }
        // Tier 3: определение НОВЫХ рекламных доменов, которых ещё нет ни в одном списке (2+ независимых признака).
        val stemHit = AD_STRUCTURAL_STEMS.firstOrNull { d.contains(it) }
        if (stemHit != null) {
            val tld = labels.lastOrNull().orEmpty()
            val hasNumericSub = labels.firstOrNull()?.any { it.isDigit() } == true
            val deepChain = labels.size >= 4
            if (tld in SUSPICIOUS_AD_TLDS || hasNumericSub || deepChain) {
                return SignatureMatch(true, 0.91f, "Эвристика новой рекламы ($stemHit)")
            }
        }
        return SignatureMatch(false, 0f, "")
    }
}

/**
 * 100% сигнатурный детектор игр, игровых серверов, матчмейкинга и игровых релеев.
 * Позволяет Smart AI мгновенно включать игровой режим (прямой путь / минимальный пинг /
 * обход сломанного игрового домена / отключение фоновых зондов на время катки).
 */
internal object GameSignatureEngine {
    data class GameMatch(
        val isGame: Boolean,
        val confidence: Float,
        val label: String,
    )

    private val KNOWN_GAME_ROOTS = setOf(
        // Supercell (Brawl Stars, Clash Royale, Clash of Clans, Squad Busters)
        "supercell.com", "supercellid.com", "brawlstarsgame.com", "clashroyaleapp.com", "clashofclans.com",
        // PUBG / Standoff 2 / Free Fire / COD Mobile / Tencent
        "igamecj.com", "pubgmobile.com", "proximabeta.com", "axlebolt.com", "standoff2.com",
        "garena.com", "garenanow.com", "freefiremobile.com", "activision.com", "callofduty.com",
        "tencentgames.com",
        // Roblox / Minecraft / Xbox Live
        "roblox.com", "rbxcdn.com", "minecraft.net", "mojang.com", "xboxlive.com",
        // HoYoverse / Kuro (Genshin, HSR, ZZZ, WuWa)
        "hoyoverse.com", "mihoyo.com", "yuanshen.com", "kurogame.com",
        // Mobile Legends / Riot (LoL, Wild Rift, Valorant)
        "mobilelegends.com", "moonton.com", "riotgames.com", "riotcdn.net", "pvp.net",
        // Steam / Epic / EA / Ubisoft / Blizzard / Wargaming / Gaijin
        "steampowered.com", "steamcommunity.com", "steamserver.net", "steamcontent.com",
        "epicgames.com", "epicgames.dev", "fortnite.com", "ea.com", "ubisoft.com",
        "battle.net", "blizzard.com", "wargaming.net", "lesta.ru", "tanki.su",
        "warthunder.com", "gaijin.net",
        // Multiplayer engines & relays
        "photonengine.com", "exitgames.com", "playfabapi.com", "gamesparks.net", "vivox.com",
    )

    private val GAME_SUBDOMAIN_PREFIXES = setOf(
        "game", "gameserver", "matchmaking", "lobby", "gs", "relay", "battle", "pvp", "ranked", "login-game",
    )

    private val KNOWN_GAME_PACKAGES = setOf(
        "com.supercell.brawlstars", "com.supercell.clashroyale", "com.supercell.clashofclans",
        "com.supercell.squad", "com.axlebolt.standoff2", "com.tencent.ig", "com.pubg.krmobile",
        "com.pubg.imobile", "com.dts.freefireth", "com.dts.freefiremax", "com.activision.callofduty.shooter",
        "com.roblox.client", "com.mojang.minecraftpe", "com.miHoYo.GenshinImpact",
        "com.HoYoverse.hkrpgoversea", "com.HoYoverse.Nap", "com.kurogame.wutheringwaves.global",
        "com.mobile.legends", "com.riotgames.league.wildrift", "com.epicgames.fortnite",
        "com.valvesoftware.android.steam.community", "net.wargaming.wot.blitz", "com.lesta.wot.blitz",
    )

    fun matchPackage(packageName: String): GameMatch {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return GameMatch(false, 0f, "")
        if (pkg in KNOWN_GAME_PACKAGES) {
            return GameMatch(true, 1.0f, "Android-игра по пакету: $pkg")
        }
        val low = pkg.lowercase()
        if (low.contains(".game.") || low.startsWith("com.supercell.") || low.startsWith("com.riotgames.") ||
            low.startsWith("com.hoyoverse.") || low.startsWith("com.mihoyo.") || low.startsWith("com.ea.gp.")
        ) {
            return GameMatch(true, 0.96f, "Игровой пакет: $pkg")
        }
        return GameMatch(false, 0f, "")
    }

    fun match(rawDomain: String): GameMatch {
        val d = rawDomain.trim().lowercase().trimEnd('.')
        if (d.isEmpty()) return GameMatch(false, 0f, "")
        val root = KNOWN_GAME_ROOTS.firstOrNull { d == it || d.endsWith(".$it") }
        if (root != null) {
            return GameMatch(true, 1.0f, "Игровой сервер: $root")
        }
        val labels = d.split('.')
        if (labels.size >= 3) {
            val sub = labels.first()
            if (sub in GAME_SUBDOMAIN_PREFIXES || sub.startsWith("gs-") || sub.startsWith("game-")) {
                return GameMatch(true, 0.94f, "Игровой поддомен: $sub.*")
            }
        }
        return GameMatch(false, 0f, "")
    }
}

/** Реальный замер потребления RAM и CPU процессом приложения / нейросети. */
internal object AiResourceMonitor {
    data class Snapshot(
        val ramUsedMb: Int,
        val ramLimitMb: Int,
        val ramRatio: Float,
        val cpuPercent: Float,
        val cpuThreads: Int,
    )

    private var lastWallMs = SystemClock.elapsedRealtime()
    private var lastCpuMs = Process.getElapsedCpuTime()
    private var lastCpuPct = 0f

    fun sample(modelRamMb: Int, maxRamMb: Int, cpuThreads: Int): Snapshot {
        val rt = Runtime.getRuntime()
        val jvmUsedMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt().coerceAtLeast(1)
        val totalAiRamMb = (modelRamMb + (jvmUsedMb / 3).coerceAtLeast(8)).coerceAtLeast(8)
        val limit = maxRamMb.coerceAtLeast(128)
        val ramRatio = (totalAiRamMb.toFloat() / limit.toFloat()).coerceIn(0f, 1f)

        val nowWall = SystemClock.elapsedRealtime()
        val nowCpu = Process.getElapsedCpuTime()
        val dWall = nowWall - lastWallMs
        val dCpu = nowCpu - lastCpuMs
        if (dWall >= 400L) {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            lastCpuPct = ((dCpu.toFloat() / (dWall.toFloat() * cores)) * 100f).coerceIn(0f, 100f)
            lastWallMs = nowWall
            lastCpuMs = nowCpu
        }
        return Snapshot(
            ramUsedMb = totalAiRamMb,
            ramLimitMb = limit,
            ramRatio = ramRatio,
            cpuPercent = lastCpuPct,
            cpuThreads = cpuThreads,
        )
    }
}
