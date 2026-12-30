package com.mrtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Локальный диалоговый движок MRTT Smart AI:
 * - понимает свободные формулировки на русском и английском (включая названия
 *   сервисов без доменной зоны вроде «Gemini», «Ютуб», «Озон», «Госуслуги»);
 * - реально заходит на сайты (напрямую или через активный MRTT VPN), проверяет
 *   статус, заголовок, русскоязычность и сканирует HTML на встроенные рекламные
 *   и трекерные домены (не трогая видео/картинки);
 * - выбирает российский DNS для РФ-сайтов и глобальный DNS для зарубежных;
 * - формирует предложение правила с кнопками «Добавить это правило» / «Отклонить».
 */
internal object SmartAiChat {
    private val URL_OR_DOMAIN_REGEX = Regex(
        """(?:https?://)?([a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+)(?:/[^\s]*)?"""
    )
    private val EMBEDDED_URL_REGEX = Regex("""https?://([a-zA-Z0-9.-]+\.[a-zA-Z]{2,})(?:/|["'\s])""")
    private val TITLE_REGEX = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val CYRILLIC_REGEX = Regex("""[А-Яа-яЁё]{3,}""")
    private val ACTION_TAG_REGEX = Regex("""\[\[MRTT_ACTION:(\{.*?\})\]\]""", RegexOption.DOT_MATCHES_ALL)
    private val WORKERS_NUM_REGEX = Regex("""\b(\d{1,3})\b""")

    private val AD_HOST_MARKERS = listOf(
        "an.yandex", "mc.yandex", "doubleclick", "googlesyndication", "googleadservices",
        "googletagmanager", "adservice", "adserver", "adsystem", "adnxs", "adriver",
        "criteo", "taboola", "outbrain", "top-fwz1.mail.ru", "target.my.com",
        "mytracker", "appmetrica", "appsflyer", "adjust.com", "ads.", "ad.", "banner",
        "tracker", "pixel.", "counter.", "telemetry", "rtb.", "ssp.", "dsp.",
    )

    private val MEDIA_PROTECT_MARKERS = listOf(
        "googlevideo", "ytimg", "ggpht", "yastatic", "avatars", "mds.yandex",
        "vkuservideo", "vkuseraudio", "vkuserlive", "wbstatic", "ozonusercontent",
        "twimg", "fbcdn", "cdninstagram", "static.", "cdn.", "img.", "images.", "video.",
    )

    /** Словарь популярных сервисов по русским/английским названиям (точные подсервисы идут ПЕРВЫМИ!). */
    private val SERVICE_ALIASES: List<Pair<List<String>, String>> = listOf(
        // Подсервисы Яндекса (СТРОГО выше общего «яндекс»!)
        listOf("яндекс диск", "яндекс.диск", "я.диск", "yandex disk") to "disk.yandex.ru",
        listOf("яндекс почта", "яндекс.почта", "yandex mail") to "mail.yandex.ru",
        listOf("яндекс музыка", "яндекс.музыка", "yandex music") to "music.yandex.ru",
        listOf("яндекс карты", "яндекс.карты", "yandex maps") to "maps.yandex.ru",
        listOf("яндекс маркет", "яндекс.маркет", "yandex market") to "market.yandex.ru",
        listOf("яндекс переводчик", "yandex translate") to "translate.yandex.ru",
        listOf("яндекс браузер", "yandex browser") to "browser.yandex.ru",
        // Подсервисы Google (СТРОГО выше общего «гугл»!)
        listOf("ai studio", "aistudio", "аи студио", "студио гугл", "google ai studio") to "aistudio.google.com",
        listOf("gemini", "гемини", "джемини") to "gemini.google.com",
        listOf("гугл диск", "google drive", "gdrive") to "drive.google.com",
        listOf("гугл почта", "gmail", "гмейл") to "mail.google.com",
        listOf("гугл карты", "google maps") to "maps.google.com",
        listOf("гугл переводчик", "google translate") to "translate.google.com",
        listOf("гугл фото", "google photos") to "photos.google.com",
        listOf("плей маркет", "google play", "play market") to "play.google.com",
        listOf("youtube music", "ютуб музыка") to "music.youtube.com",
        // Подсервисы VK / Сбер / Игры
        listOf("вк видео", "vk video", "vkvideo") to "vkvideo.ru",
        listOf("сбер онлайн", "сбербанк онлайн") to "online.sberbank.ru",
        listOf("бравл старс", "brawl stars") to "brawlstarsgame.com",
        listOf("стандофф", "standoff") to "standoff2.com",
        listOf("роблокс", "roblox") to "roblox.com",
        listOf("стим", "steam") to "store.steampowered.com",
        listOf("рустор", "rustore") to "rustore.ru",
        // Основные сервисы
        listOf("chatgpt", "чатгпт", "openai") to "chatgpt.com",
        listOf("claude", "клод", "anthropic") to "claude.ai",
        listOf("youtube", "ютуб", "ютюб") to "youtube.com",
        listOf("telegram", "телеграм", "телега") to "telegram.org",
        listOf("instagram", "инстаграм", "инста") to "instagram.com",
        listOf("facebook", "фейсбук") to "facebook.com",
        listOf("twitter", "твиттер") to "x.com",
        listOf("discord", "дискорд") to "discord.com",
        listOf("tiktok", "тикток") to "tiktok.com",
        listOf("twitch", "твич") to "twitch.tv",
        listOf("reddit", "реддит") to "reddit.com",
        listOf("github", "гитхаб") to "github.com",
        listOf("spotify", "спотифай") to "spotify.com",
        listOf("netflix", "нетфликс") to "netflix.com",
        listOf("google", "гугл") to "google.com",
        listOf("госуслуг", "gosuslugi") to "gosuslugi.ru",
        listOf("озон", "ozon") to "ozon.ru",
        listOf("вайлдберриз", "wildberries", "валдберис") to "wildberries.ru",
        listOf("авито", "avito") to "avito.ru",
        listOf("вконтакте", "вк ", " vk") to "vk.com",
        listOf("яндекс", "yandex") to "ya.ru",
        listOf("сбербанк", "сбер", "sberbank") to "sberbank.ru",
        listOf("тинькофф", "т-банк", "тбанк", "tbank") to "tbank.ru",
        listOf("альфабанк", "альфа-банк", "alfabank") to "alfabank.ru",
        listOf("втб", "vtb") to "vtb.ru",
        listOf("кинопоиск", "kinopoisk") to "kinopoisk.ru",
        listOf("рутуб", "rutube") to "rutube.ru",
        listOf("дзен", "dzen") to "dzen.ru",
        listOf("мейл", "mail.ru") to "mail.ru",
        listOf("мтс", "mts") to "mts.ru",
        listOf("мегафон", "megafon") to "megafon.ru",
        listOf("билайн", "beeline") to "beeline.ru",
        listOf("4pda", "4пда") to "4pda.to",
    )

    data class SiteProbe(
        val reachable: Boolean,
        val statusCode: Int = 0,
        val latencyMs: Int = 0,
        val viaTunnel: Boolean = false,
        val finalHost: String = "",
        val title: String = "",
        val contentType: String = "",
        val hasRussianText: Boolean = false,
        val foundAdDomains: List<String> = emptyList(),
        val error: String = "",
    ) {
        fun shortSummary(): String = if (reachable) {
            buildString {
                append("HTTP $statusCode · ${latencyMs} мс")
                append(if (viaTunnel) " (через MRTT)" else " (напрямую)")
                if (title.isNotBlank()) append(" · «${title.take(50)}»")
                if (foundAdDomains.isNotEmpty()) append(" · реклама: ${foundAdDomains.size}")
            }
        } else {
            "Недоступен: ${error.take(90)}"
        }
    }

    private fun buildProbeClient(proxy: TunnelProxyConfig?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(4000, TimeUnit.MILLISECONDS)
            .writeTimeout(3500, TimeUnit.MILLISECONDS)
        if (proxy != null) {
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && !proxy.password.isNullOrEmpty()) {
                val credential = Credentials.basic(proxy.username.orEmpty(), proxy.password)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", credential).build()
                }
            }
        }
        return builder.build()
    }

    suspend fun probeWebsite(domain: String): SiteProbe = withContext(Dispatchers.IO) {
        val proxy = TunnelProxy.current()
        val direct = runSingleProbe(domain, null)
        if (direct.reachable || proxy == null) return@withContext direct
        val tunneled = runSingleProbe(domain, proxy)
        if (tunneled.reachable) tunneled else direct
    }

    private fun runSingleProbe(domain: String, proxy: TunnelProxyConfig?): SiteProbe {
        val client = buildProbeClient(proxy)
        var lastError = ""
        for (scheme in listOf("https", "http")) {
            val started = SystemClock.elapsedRealtime()
            try {
                val req = Request.Builder()
                    .url("$scheme://$domain/")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val elapsed = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                    val contentType = resp.header("Content-Type").orEmpty()
                    val snippet = resp.body?.source()?.let { src ->
                        src.request(49_152L)
                        src.buffer.clone().readUtf8(minOf(src.buffer.size, 49_152L))
                    }.orEmpty()
                    val rawTitle = TITLE_REGEX.find(snippet)?.groupValues?.getOrNull(1).orEmpty()
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val hasRu = CYRILLIC_REGEX.containsMatchIn(rawTitle) || CYRILLIC_REGEX.containsMatchIn(snippet.take(6000))
                    val adDomains = scanHtmlForAdDomains(snippet, domain)
                    return SiteProbe(
                        reachable = true,
                        statusCode = resp.code,
                        latencyMs = elapsed,
                        viaTunnel = proxy != null,
                        finalHost = resp.request.url.host,
                        title = rawTitle,
                        contentType = contentType.substringBefore(';'),
                        hasRussianText = hasRu,
                        foundAdDomains = adDomains,
                    )
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        return SiteProbe(reachable = false, viaTunnel = proxy != null, error = lastError)
    }

    private fun scanHtmlForAdDomains(html: String, mainDomain: String): List<String> {
        val found = LinkedHashSet<String>()
        for (m in EMBEDDED_URL_REGEX.findAll(html)) {
            val host = m.groupValues[1].trim().lowercase().trimEnd('.')
            if (host == mainDomain || host.length < 4) continue
            if (MEDIA_PROTECT_MARKERS.any { host.contains(it) }) continue
            if (AD_HOST_MARKERS.any { host.contains(it) }) {
                ListParser.domainFromInput(host)?.let { found.add(it) }
                if (found.size >= 8) break
            }
        }
        return found.toList()
    }

    private fun extractDomainOrService(text: String): String? {
        for (match in URL_OR_DOMAIN_REGEX.findAll(text)) {
            val candidate = ListParser.domainFromInput(match.groupValues[1])
            if (candidate != null) return candidate
        }
        val padded = " ${text.lowercase()} "
        for ((aliases, domain) in SERVICE_ALIASES) {
            if (aliases.any { padded.contains(it) }) return domain
        }
        return null
    }

    private fun detectDnsPresetInText(lower: String): String? {
        val wantsDoh = lower.contains("doh") || lower.contains("https")
        val aliases = listOf(
            "xbox" to listOf("xbox", "иксбокс", "хбокс"),
            "comss" to listOf("comss", "комсс"),
            "mullvad" to listOf("mullvad", "муллвад"),
            "adguard" to listOf("adguard", "адгард"),
            "cloudflare" to listOf("cloudflare", "клаудфлер", "1.1.1.1"),
            "yandex" to listOf("yandex", "яндекс", "77.88.8.8", "российский dns", "российский днс"),
            "nsdi" to listOf("nsdi", "нсди"),
            "msk-ix" to listOf("msk-ix", "мск-икс"),
            "skydns" to listOf("skydns", "скайdns"),
            "quad9" to listOf("quad9", "9.9.9.9"),
            "opendns" to listOf("opendns", "cisco"),
            "controld" to listOf("controld", "control d"),
            "dns-sb" to listOf("dns.sb", "dns-sb"),
            "gcore" to listOf("gcore"),
            "alidns" to listOf("alidns"),
            "cleanbrowsing" to listOf("cleanbrowsing"),
            "google" to listOf("google dns", "гугл dns", "гугл днс", "8.8.8.8"),
            "auto" to listOf("авто dns", "auto dns", "автоднс"),
            "operator" to listOf("операторский", "operator"),
        )
        for ((baseId, keys) in aliases) {
            if (keys.any { lower.contains(it) }) {
                if (wantsDoh) {
                    val dohId = "doh-$baseId"
                    if (SettingsStore.dnsPresetById(dohId) != null) return dohId
                }
                if (baseId == "mullvad") return "doh-mullvad"
                return baseId
            }
        }
        // Прямое совпадение по любому id из SettingsStore.DNS_PRESETS
        for (preset in SettingsStore.DNS_PRESETS) {
            if (lower.contains(preset.id)) return preset.id
        }
        return null
    }

    suspend fun respond(
        context: Context,
        userText: String,
        onStreamPartial: (String) -> Unit = {},
    ): AiChatMessage {
        val trimmed = userText.trim()
        val lower = trimmed.lowercase()
        val domain = extractDomainOrService(trimmed)

        // 0. «Почему не подключилось?»: сначала правила на телефоне, они работают и без интернета.
        if (JournalDoctor.asksAbout(lower)) return readJournal(context, onStreamPartial)

        // 1. Проверка VPS-сервера MRTT
        if (lower.contains("vps") || lower.contains("впс") || (lower.contains("проверь") && lower.contains("сервер")) ||
            (lower.contains("статус") && lower.contains("сервер"))
        ) {
            val rep = SmartAiVpsMonitor.inspectServer(context)
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = buildString {
                    appendLine(rep.summary)
                    if (rep.advice.isNotBlank()) append(rep.advice)
                },
            )
        }

        // 1b. Проверка подмены DNS (ТСПУ на Google 8.8.8.8 / Cloudflare 1.1.1.1)
        if (lower.contains("подмен") || lower.contains("перехват") || (lower.contains("quad9") && lower.contains("провер"))) {
            val check = SmartAiDnsRacer.detectDnsSpoofing()
            val title = SettingsStore.goDnsDisplay(check.recommendedPreset).title
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "${check.details}\n\nРекомендую переключить DNS MRTT на «$title» (устойчив к перехвату UDP:53).",
                proposal = AiProposedAction(
                    kind = AiProposalKind.DNS_PRESET,
                    summary = "Защита от подмены DNS -> $title",
                    dnsPreset = check.recommendedPreset,
                ),
            )
        }

        // 2. Изменение числа воркеров MRTT («поставь 25 воркеров»)
        if (lower.contains("воркер") || lower.contains("поток")) {
            val n = WORKERS_NUM_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (n != null && n in 1..100) {
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Готов изменить число параллельных TURN-воркеров MRTT на $n (сохраню предыдущее значение для отката). Подтвердите ниже.",
                    proposal = AiProposedAction(
                        kind = AiProposalKind.WORKERS_COUNT,
                        summary = "Установить $n параллельных воркеров MRTT",
                        intParam = n,
                    ),
                )
            }
        }

        // 2b. Включение / выключение AdBlock MRTT
        if (domain == null && (lower.contains("adblock") || lower.contains("адблок") || lower.contains("блокировщик реклам"))) {
            val turnOn = lower.contains("включ") || lower.contains("активир")
            val turnOff = lower.contains("выключ") || lower.contains("отключ")
            if (turnOn || turnOff) {
                val target = turnOn && !turnOff
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Могу ${if (target) "включить" else "выключить"} главный фильтр AdBlock MRTT (предыдущее состояние сохранится для отката).",
                    proposal = AiProposedAction(
                        kind = AiProposalKind.ADBLOCK_TOGGLE,
                        summary = "${if (target) "Включить" else "Выключить"} AdBlock MRTT",
                        boolParam = target,
                    ),
                )
            }
        }

        // 3. Откат настроек
        if (lower.contains("откат") || lower.contains("верни настройк") || lower.contains("rollback")) {
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "Готов откатить последнее изменение AI и вернуть предыдущие настройки MRTT. Подтвердите ниже.",
                proposal = AiProposedAction(
                    kind = AiProposalKind.ROLLBACK,
                    summary = "Восстановить предыдущие настройки MRTT из последнего снимка",
                ),
            )
        }

        // 2. Проверка / переключение DNS (без конкретного сайта)
        if (domain == null && (lower.contains("dns") || lower.contains("днс"))) {
            val requestedPreset = detectDnsPresetInText(lower)
            if (requestedPreset != null && (lower.contains("постав") || lower.contains("выбер") || lower.contains("сделай") || lower.contains("переключ") || lower.contains("исправ"))) {
                val title = SettingsStore.goDnsDisplay(requestedPreset).title
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Могу переключить DNS MRTT на «$title» с обязательной проверкой через GoDnsProbe и автооткатом при ошибке.",
                    proposal = AiProposedAction(
                        kind = AiProposalKind.DNS_PRESET,
                        summary = "Переключить DNS MRTT на $title",
                        dnsPreset = requestedPreset,
                    ),
                )
            }
            val best = SmartAiEngine.runSmartDnsBenchmarkAndSelect(context)
            if (best == null) {
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Проверил DNS-пресеты MRTT, но сейчас ни один не ответил. Текущие настройки DNS сохранены.",
                )
            }
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "Протестировал DNS MRTT — быстрее и стабильнее всех ответил «${best.title}» (${best.latencyMs} мс, рейтинг ${best.score.toInt()}). Применить его?",
                proposal = AiProposedAction(
                    kind = AiProposalKind.DNS_PRESET,
                    summary = "Применить лучший DNS: ${best.title} (${best.latencyMs} мс)",
                    dnsPreset = best.presetId,
                ),
            )
        }

        // 3. Любое упоминание сайта/сервиса (даже просто «зайди на сайт Gemini» или «озон»):
        //    заходим на сайт, определяем РФ/зарубежный, выбираем РФ/глобальный DNS и ищем рекламу на странице!
        if (domain != null) {
            val probe = probeWebsite(domain)
            val analyzed = SmartAiEngine.analyzeDomain(context, domain, allowAutoApply = false)

            var region = analyzed?.region ?: AiRegion.UNKNOWN
            if (region == AiRegion.UNKNOWN) {
                region = if (RuDomainLists.isStrictlyRussianDomain(domain) || probe.hasRussianText && domain.endsWith(".ru")) {
                    AiRegion.RUSSIAN
                } else {
                    AiRegion.FOREIGN
                }
            }
            var contentKind = analyzed?.contentKind ?: AiContentKind.CONTENT
            if (probe.contentType.startsWith("video/") || probe.contentType.startsWith("image/")) {
                contentKind = AiContentKind.MEDIA
            }

            // Для РФ-сайтов: сначала напрямую, но если напрямую не отвечает или грузит > 2500 мс — переводим на VPN!
            val ruSlowDirect = region == AiRegion.RUSSIAN && (!probe.reachable || (!probe.viaTunnel && probe.latencyMs > 2500) || probe.viaTunnel)
            var route = when {
                region == AiRegion.RUSSIAN && !ruSlowDirect -> AiRouteAction.DIRECT
                else -> AiRouteAction.VPN
            }
            var adAction = analyzed?.adAction ?: AiAdAction.IGNORE

            // Для Gemini / AI Studio проверяем реальную доступность; если 403/блок/таймаут — выбираем Xbox DNS / Comss.
            val isGeoAi = SmartAiDnsRacer.isGeoAiDomain(domain)
            val geoBlocked = isGeoAi && (!probe.reachable || probe.statusCode == 403 || probe.statusCode == 451)
            val racedDns = SmartAiDnsRacer.pickFastestDnsForDomain(
                domain = domain,
                isRussian = region == AiRegion.RUSSIAN,
                preferUnlockDns = isGeoAi || geoBlocked,
            )
            var dnsPreset = when {
                geoBlocked -> racedDns?.presetId ?: "xbox"
                racedDns != null -> racedDns.presetId
                region == AiRegion.RUSSIAN -> "yandex"
                else -> "cloudflare"
            }

            // Если медиа/картинка/файл грузится долго (> 2500 мс) — оптимизируем туннель
            val slowMediaHint = if ((contentKind == AiContentKind.MEDIA || lower.contains("картинк") || lower.contains("файл") || lower.contains("долго")) &&
                (!probe.reachable || probe.latencyMs > 2500)
            ) {
                SmartAiEngine.boostTunnelForSlowMedia(context, domain)
            } else ""

            // Учитываем явные пожелания пользователя из сообщения
            val wantsDirect = lower.contains("напрям") || lower.contains("мимо vpn") || lower.contains("без vpn") || lower.contains("direct")
            val wantsVpn = lower.contains("через vpn") || lower.contains("в vpn") || lower.contains("через впн")
            val wantsBlock = lower.contains("заблок") || lower.contains("блокир") || lower.contains("убери реклам")
            val wantsAllow = lower.contains("разреш") || lower.contains("не блок") || lower.contains("исключен")
            val wantsRu = lower.contains("российск") || lower.contains(" рф")
            val wantsForeign = lower.contains("зарубеж") || lower.contains("иностран")
            val requestedDns = detectDnsPresetInText(lower)

            if (wantsRu) {
                region = AiRegion.RUSSIAN
                route = AiRouteAction.DIRECT
                dnsPreset = "yandex"
            }
            if (wantsForeign) {
                region = AiRegion.FOREIGN
                route = AiRouteAction.VPN
                dnsPreset = "cloudflare"
            }
            if (wantsDirect) route = AiRouteAction.DIRECT
            if (wantsVpn) route = AiRouteAction.VPN
            if (wantsBlock) {
                adAction = AiAdAction.BLOCK
                contentKind = AiContentKind.AD_TRACKER
            }
            if (wantsAllow) {
                adAction = AiAdAction.ALLOW
                if (contentKind == AiContentKind.AD_TRACKER) contentKind = AiContentKind.CONTENT
            }
            if (requestedDns != null) dnsPreset = requestedDns

            val dnsTitle = SettingsStore.goDnsDisplay(dnsPreset).title
            val adsOnPage = probe.foundAdDomains
            val summary = buildString {
                append("$domain -> ${route.label}, ${region.label}, DNS: $dnsTitle")
                if (adAction != AiAdAction.IGNORE) append(", AdBlock: ${adAction.label}")
                if (adsOnPage.isNotEmpty()) append(" + блок ${adsOnPage.size} рекл. доменов")
            }

            val reply = buildString {
                appendLine("Зашёл на $domain и проверил его:")
                if (probe.reachable) {
                    appendLine("• Доступность: HTTP ${probe.statusCode} за ${probe.latencyMs} мс (${if (probe.viaTunnel) "через MRTT VPN" else "напрямую"})")
                    if (probe.title.isNotBlank()) appendLine("• Заголовок: «${probe.title.take(80)}»")
                    if (probe.finalHost.isNotBlank() && !probe.finalHost.equals(domain, ignoreCase = true)) {
                        appendLine("• Редирект: ${probe.finalHost}")
                    }
                } else {
                    appendLine("• Прямой/туннельный ответ не получен (${probe.error.take(90)})")
                }
                appendLine("• Определение: ${region.label} ресурс -> маршрут «${route.label}», DNS «$dnsTitle»${racedDns?.let { " (${it.latencyMs} мс)" }.orEmpty()}")
                if (ruSlowDirect) {
                    appendLine("• РФ-сайт напрямую не ответил или грузился слишком долго (>2500 мс) — переведён на VPN")
                }
                if (geoBlocked) {
                    appendLine("• Обнаружено ограничение доступа к AI-сервису — подобран разблокирующий DNS ($dnsTitle)")
                }
                if (slowMediaHint.isNotBlank()) {
                    appendLine("• $slowMediaHint")
                }
                if (adsOnPage.isNotEmpty()) {
                    appendLine("• Найдена реклама/трекеры на странице (${adsOnPage.size}): ${adsOnPage.joinToString(", ")}")
                    append("Нажмите «Добавить это правило», чтобы применить маршрут/DNS и заблокировать найденную рекламу в AdBlock.")
                } else {
                    appendLine("• Встроенных рекламных доменов на главной странице не обнаружено (видео и медиа защищены).")
                    append("Нажмите «Добавить это правило», чтобы закрепить настройки для $domain и дообучить нейросеть.")
                }
            }

            val llmSiteReply = if (hasActiveBrain()) {
                queryActiveBrain(
                    userText = trimmed,
                    extraFacts = "Факты реальной проверки $domain:\n$reply",
                    onPartial = onStreamPartial,
                )
            } else null

            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = llmSiteReply ?: reply,
                siteSummary = probe.shortSummary(),
                proposal = AiProposedAction(
                    kind = AiProposalKind.DOMAIN_RULE,
                    summary = summary,
                    domain = domain,
                    region = region,
                    contentKind = contentKind,
                    route = route,
                    adAction = adAction,
                    dnsPreset = dnsPreset,
                    extraBlockDomains = adsOnPage,
                ),
            )
        }

        // 4. Если выбран облачный API-провайдер (NVIDIA / OpenMinds / Китай / др.) ИЛИ загружена локальная GGUF —
        //    отдаём ВСЕ свободные вопросы, просьбы и управление приложением напрямую в живую нейросеть!
        if (hasActiveBrain()) {
            if ((lower.contains("долго груз") || lower.contains("ускор") || lower.contains("медлен")) &&
                (lower.contains("картинк") || lower.contains("файл") || lower.contains("туннел") || lower.contains("загруз"))
            ) {
                val boostMsg = SmartAiEngine.boostTunnelForSlowMedia(context)
                val llmBoost = queryActiveBrain(trimmed, extraFacts = boostMsg, onPartial = onStreamPartial)
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = llmBoost ?: boostMsg,
                )
            }
            val llmRaw = queryActiveBrain(trimmed, onPartial = onStreamPartial)
            if (llmRaw != null) {
                val (cleanText, parsedProposal) = extractActionProposal(llmRaw)
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = cleanText.ifBlank { llmRaw },
                    proposal = parsedProposal,
                )
            }
        }

        // 5. Офлайн-резерв (если GGUF-модель ещё не загружена в RAM)
        if (lower.contains("время") || lower.contains("времени") || lower.contains("который час") ||
            lower.contains("какой час") || lower.contains("какая дата") || lower.contains("какое число") ||
            lower.contains("какой сегодня день")
        ) {
            val nowFull = SimpleDateFormat("HH:mm:ss, EEEE, dd.MM.yyyy", Locale("ru")).format(Date())
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "Сейчас на устройстве: $nowFull.",
            )
        }
        trySimpleMath(trimmed)?.let { mathAnswer ->
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = mathAnswer,
            )
        }
        if (lower.contains("шутк") || lower.contains("пошут") || lower.contains("анекдот") || lower.contains("рассмеш")) {
            val llmJoke = queryActiveBrain(trimmed)
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = llmJoke ?: nextBuiltInJoke(),
            )
        }
        if ((lower.contains("долго груз") || lower.contains("ускор") || lower.contains("медлен")) &&
            (lower.contains("картинк") || lower.contains("файл") || lower.contains("туннел") || lower.contains("загруз"))
        ) {
            val boostMsg = SmartAiEngine.boostTunnelForSlowMedia(context)
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = boostMsg,
            )
        }

        // 5. Свободное общение на ЛЮБЫЕ темы через живую локальную GGUF-модель (llama.cpp),
        //    если она загружена в RAM; иначе — встроенный офлайн-ассистент.
        val llmReply = queryActiveBrain(trimmed)
        return AiChatMessage(
            id = UUID.randomUUID().toString().take(8),
            timestampMs = System.currentTimeMillis(),
            fromUser = false,
            text = llmReply ?: answerFreeForm(trimmed, lower),
        )
    }

    private var jokeIdx = 0
    private val JOKES = listOf(
        "— Почему сетевой инженер никогда не теряется?\n— Потому что у него всегда есть маршрут по умолчанию (0.0.0.0/0)!",
        "Системный администратор звонит провайдеру:\n— У меня DNS упал!\n— Попробуйте перезагрузить роутер.\n— Я не могу, я на нём сижу и держу кабель зубами.",
        "Программист заходит в кафе и заказывает 1 кофе. Потом думает и говорит:\n— Хотя нет, давайте 256, чтобы в байт ровно влезло.",
        "— Доктор, у меня сайт не открывается!\n— Это точно DNS.\n— Но я даже телефон не включил!\n— Поверьте, всё равно DNS.",
        "Нейросеть спрашивает у VPN:\n— Куда мы идём?\n— Туда, где пинг меньше 20 мс и рекламы ноль!",
        "Почему баннерная реклама такая грустная?\n— Потому что её снова вырезал AdSignatureEngine за 0.01 миллисекунды.",
    )

    private fun nextBuiltInJoke(): String {
        val j = JOKES[jokeIdx % JOKES.size]
        jokeIdx++
        return j
    }

    private fun trySimpleMath(raw: String): String? {
        val m = Regex("""(-?\d+(?:[.,]\d+)?)\s*([+\-*/×÷])\s*(-?\d+(?:[.,]\d+)?)""").find(raw) ?: return null
        val a = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val op = m.groupValues[2]
        val b = m.groupValues[3].replace(',', '.').toDoubleOrNull() ?: return null
        val res = when (op) {
            "+" -> a + b
            "-" -> a - b
            "*", "×" -> a * b
            "/", "÷" -> if (b == 0.0) return "На ноль делить нельзя." else a / b
            else -> return null
        }
        val formatted = if (res == res.toLong().toDouble()) res.toLong().toString() else "%.4f".format(Locale.US, res).trimEnd('0').trimEnd('.')
        return "${m.groupValues[1]} $op ${m.groupValues[3]} = $formatted"
    }

    private fun journalReply(text: String, line: String = "", proposal: AiProposedAction? = null) = AiChatMessage(
        id = UUID.randomUUID().toString().take(8),
        timestampMs = System.currentTimeMillis(),
        fromUser = false,
        text = text,
        // Строка журнала показывается отдельно от ответа: в историю для API она не попадает.
        siteSummary = line,
        proposal = proposal,
    )

    private suspend fun readJournal(context: Context, onPartial: (String) -> Unit): AiChatMessage {
        val working = TunnelManager.running.value && TunnelManager.activeWorkers.value > 0
        // Пока часть воркеров работает, сбои остальных чинятся сами и туннелю не мешают.
        val journal = listOfNotNull(
            GoJournal.text().takeIf { it.isNotBlank() },
            TunnelManager.logs.value.filter { it.isError && !working }.joinToString("\n") { it.message }.takeIf { it.isNotBlank() },
            TunnelManager.lastFatalError.value?.takeIf { !working },
        ).joinToString("\n")
        val finding = JournalDoctor.diagnose(journal)
        if (working) {
            val state = "Сейчас MRTT подключён: работает ${TunnelManager.activeWorkers.value} из ${TunnelManager.targetWorkers.value}."
            if (finding == null || finding.fix != JournalDoctor.Fix.AUTO_DNS) {
                return journalReply("$state Ошибок, которые мешают туннелю, в журнале нет. Если не открывается один сайт, напишите его название.")
            }
        } else if (NetworkDns.current(context).isEmpty()) {
            return journalReply("Что случилось: MRTT не подключён.\nПочему: на телефоне сейчас нет интернета.\n" +
                "Что сделать: включите Wi-Fi или мобильную сеть и подключитесь снова.")
        }
        if (finding != null) {
            val proposal = when (finding.fix) {
                JournalDoctor.Fix.NONE -> null
                JournalDoctor.Fix.RECONNECT -> AiProposedAction(AiProposalKind.RECONNECT, "подключиться заново")
                JournalDoctor.Fix.AUTO_DNS -> AiProposedAction(AiProposalKind.DNS_PRESET, "поставить Авто DNS", dnsPreset = "auto")
            }
            return journalReply("Что случилось: ${finding.what}\nПочему: ${finding.why}\nЧто сделать: ${finding.todo}",
                "Строка журнала: ${finding.line}", proposal)
        }
        if (journal.isBlank()) return journalReply("Журнал пуст. Нажмите «Подключить» и, если не получится, спросите меня ещё раз.")
        val digest = JournalDoctor.digest(journal)
        val api = SmartAiEngine.activeApiProvider()
        if (api != null && digest.isNotBlank()) {
            return journalReply("Знакомой причины в журнале нет. Могу спросить «${api.name}»: туда уйдут строки выше. " +
                "Адреса, имена аккаунтов и сайты из них уже убраны.", digest,
                AiProposedAction(AiProposalKind.SEND_JOURNAL, "отправить эти строки в «${api.name}»", payload = digest))
        }
        if (LocalLlamaServer.isRunning() && digest.isNotBlank()) return explainJournal(digest, onPartial)
        return journalReply("Причина по журналу не видна, придумывать не буду. Подключитесь ещё раз. Если не поможет, " +
            "отправьте файл журнала владельцу сервера: «Логи» → «Поделиться».",
            proposal = AiProposedAction(AiProposalKind.RECONNECT, "подключиться заново"))
    }

    /** Объяснение модели по выжимке. В API она уходит только после согласия. */
    suspend fun explainJournal(digest: String, onPartial: (String) -> Unit = {}): AiChatMessage {
        val raw = queryActiveBrain(
            userText = "Разбери журнал подключения MRTT",
            extraFacts = "Строки журнала подключения:\n$digest\nОтветь тремя короткими частями: «Что случилось:», «Почему:», «Что сделать:». " +
                "Приведи строку журнала, на которой основан вывод. Если причина по этим строкам не видна, так и скажи и ничего не придумывай.",
            onPartial = onPartial,
            onlyThis = true,
        ) ?: return journalReply("Модель сейчас не отвечает. Причина по журналу не видна.")
        val (text, proposal) = extractActionProposal(raw)
        return journalReply(text.ifBlank { raw }, proposal = proposal)
    }

    private fun hasActiveBrain(): Boolean =
        SmartAiEngine.activeApiProvider() != null || LocalLlamaServer.isRunning()

    private fun extractActionProposal(rawText: String): Pair<String, AiProposedAction?> {
        val m = ACTION_TAG_REGEX.find(rawText) ?: return rawText to null
        val clean = rawText.replace(m.value, "").trim()
        val proposal = runCatching {
            val o = JSONObject(m.groupValues[1])
            val kindStr = o.optString("kind").uppercase()
            val summary = o.optString("summary").ifBlank { "Применить предложенное действие MRTT" }
            when (kindStr) {
                "DNS_PRESET" -> AiProposedAction(
                    kind = AiProposalKind.DNS_PRESET,
                    summary = summary,
                    dnsPreset = o.optString("dns_preset", "auto"),
                )
                "WORKERS_COUNT" -> AiProposedAction(
                    kind = AiProposalKind.WORKERS_COUNT,
                    summary = summary,
                    intParam = o.optInt("workers", 20).coerceIn(1, 100),
                )
                "ADBLOCK_TOGGLE" -> AiProposedAction(
                    kind = AiProposalKind.ADBLOCK_TOGGLE,
                    summary = summary,
                    boolParam = o.optBoolean("enabled", true),
                )
                "BOOST_TUNNEL" -> AiProposedAction(
                    kind = AiProposalKind.BOOST_TUNNEL,
                    summary = summary,
                    domain = o.optString("domain", ""),
                )
                "ROLLBACK" -> AiProposedAction(
                    kind = AiProposalKind.ROLLBACK,
                    summary = summary,
                )
                "DOMAIN_RULE" -> {
                    val dom = ListParser.domainFromInput(o.optString("domain")) ?: return@runCatching null
                    val route = if (o.optString("route").equals("DIRECT", true)) AiRouteAction.DIRECT else AiRouteAction.VPN
                    val ad = when (o.optString("ad_action").uppercase()) {
                        "BLOCK" -> AiAdAction.BLOCK
                        "ALLOW" -> AiAdAction.ALLOW
                        else -> AiAdAction.IGNORE
                    }
                    AiProposedAction(
                        kind = AiProposalKind.DOMAIN_RULE,
                        summary = summary,
                        domain = dom,
                        region = if (route == AiRouteAction.DIRECT) AiRegion.RUSSIAN else AiRegion.FOREIGN,
                        route = route,
                        adAction = ad,
                        dnsPreset = o.optString("dns_preset", "auto"),
                    )
                }
                else -> null
            }
        }.getOrNull()
        return clean to proposal
    }

    private suspend fun queryActiveBrain(
        userText: String,
        extraFacts: String = "",
        onPartial: (String) -> Unit = {},
        /** Не брать прежнюю переписку. */
        onlyThis: Boolean = false,
    ): String? {
        val apiProvider = SmartAiEngine.activeApiProvider()
        if (apiProvider == null && !LocalLlamaServer.isRunning()) return null
        val st = SmartAiEngine.stats.value
        val vpnOn = TunnelManager.running.value
        val nowFull = SimpleDateFormat("HH:mm:ss, EEEE, dd.MM.yyyy", Locale("ru")).format(Date())
        val systemPrompt = buildString {
            append("Ты MRTT Smart AI — живой, умный ИИ-помощник внутри Android-приложения MRTT VPN. ")
            append("Общайся естественно, без шаблонов, на русском языке, отвечай на ЛЮБЫЕ вопросы. ")
            append("Точное время сейчас: $nowFull. ")
            append("Состояние MRTT: VPN ${if (vpnOn) "включён" else "выключен"}, в памяти ${st.memorizedDomains} сайтов, шагов обучения ${st.trainingStepsCount}. ")
            append("Если пользователь просит изменить настройку в приложении MRTT (DNS, маршрут сайта, число воркеров, включить/выключить AdBlock, ускорить туннель или откатить изменение), ")
            append("в самом конце ответа добавь ровно один тег для кнопки подтверждения (пользователь сможет принять, отклонить или потом откатить): ")
            append("[[MRTT_ACTION:{\"kind\":\"DNS_PRESET\",\"dns_preset\":\"xbox\",\"summary\":\"Переключить DNS на Xbox DNS\"}]] ")
            append("или kind=WORKERS_COUNT (workers:1..100), kind=ADBLOCK_TOGGLE (enabled:true/false), kind=DOMAIN_RULE (domain,route:DIRECT|VPN,ad_action:BLOCK|ALLOW|IGNORE,dns_preset), kind=BOOST_TUNNEL, kind=ROLLBACK.")
            if (extraFacts.isNotBlank()) {
                append("\nОбязательно опирайся на эти реальные данные проверки:\n$extraFacts")
            }
        }
        val history = SmartAiEngine.chatMessages.value
            .filter { it.text != "…" }
            .takeLast(if (apiProvider != null) 8 else 4)
            .map { (if (it.fromUser) "user" else "assistant") to it.text }
            .ifEmpty { listOf("user" to userText) }
            .let { if (onlyThis) listOf("user" to userText) else it }

        if (apiProvider != null) {
            val res = SmartAiApiClient.chatStream(apiProvider, systemPrompt, history) { partial ->
                onPartial(ACTION_TAG_REGEX.replace(partial, "").trim())
            }
            return res.getOrElse { err -> "Ошибка API (${apiProvider.name}): ${err.message}" }
        }
        return LocalLlamaServer.chatStream(systemPrompt, history, maxTokens = 192) { partial ->
            onPartial(ACTION_TAG_REGEX.replace(partial, "").trim())
        }
    }

    private fun answerFreeForm(original: String, lower: String): String {
        val st = SmartAiEngine.stats.value
        val model = SmartAiEngine.modelStatus.value
        val vpnOn = TunnelManager.running.value
        val cfg = SmartAiEngine.settings.value
        val nowTime = SimpleDateFormat("HH:mm, dd.MM.yyyy", Locale.getDefault()).format(Date())

        return when {
            lower.contains("как тебя зовут") || lower.contains("твоё имя") || lower.contains("твое имя") ->
                "Меня зовут MRTT Smart AI! Я твой локальный нейросетевой помощник внутри MRTT (активная модель: ${model.modelId})."
            lower.contains("кто ты") || lower.contains("что ты такое") || lower.contains("расскажи о себе") ->
                "Я локальный AI-помощник прямо на твоём телефоне (без облака). Умею заходить на сайты, определять российские и зарубежные ресурсы, " +
                    "искать и блокировать рекламу без поломки видео, подбирать лучший DNS и настраивать маршруты MRTT."
            lower.matches(Regex("^(привет|здравствуй|хай|ку|hello|hi|салют|йоу|добрый день|доброе утро|добрый вечер)[!.,?\\s]*$")) ||
                lower.startsWith("привет ") ->
                "Привет! Рад пообщаться. Сейчас VPN ${if (vpnOn) "включён" else "выключен"}, в памяти ${st.memorizedDomains} сайтов. О чём поговорим или какой сайт проверить?"
            lower.contains("как дела") || lower.contains("как ты") || lower.contains("как настроение") ->
                "Отлично! Работаю локально на устройстве, всё под контролем (в памяти ${st.memorizedDomains} сайтов, шагов обучения: ${st.trainingStepsCount}). Как у тебя?"
            lower.contains("сколько времени") || lower.contains("который час") || lower.contains("какая дата") || lower.contains("какой день") ->
                "Сейчас на устройстве $nowTime."
            lower.contains("статист") || lower.contains("статус") || lower.contains("сколько сайтов") ->
                "Статистика MRTT Smart AI:\n" +
                    "• В памяти: ${st.memorizedDomains} сайтов (РФ: ${st.russianCount}, Зарубеж.: ${st.foreignCount})\n" +
                    "• Маршруты: Напрямую ${st.directRoutesCount} / VPN ${st.vpnRoutesCount}\n" +
                    "• Реклама: ${st.adsDetectedCount}, Медиа защищено: ${st.mediaProtectedCount}, Обучение: шаг #${st.trainingStepsCount}"
            lower.contains("бел") && lower.contains("спис") ->
                "При белых списках оператор режет прямые соединения до зарубежных IP. В MRTT для обхода работают VK Teams / MAX TURN, Яндекс Маяк и автоматический проброс панели/SSH через туннель. Для DNS в этом режиме лучше «Авто DNS (умный)» или «Яндекс»."
            lower.contains("маяк") ->
                "Яндекс Маяк хранит зашифрованный AES-256-GCM пул стартовых TURN-кредов на Яндекс Диске, который доступен при белых списках."
            lower.contains("модел") || lower.contains("qwen") || lower.contains("gguf") ->
                "Сейчас настроена модель ${model.modelId} (${model.phase.label}, RAM: ${model.ramUsageMb} / ${cfg.maxRamMb} МБ). Во вкладке «Обзор» можно добавить любую свою GGUF-модель по ссылке."
            lower.contains("реклам") || lower.contains("adblock") ->
                "Я отличаю рекламные/трекерные домены от видео и картинок, а если написать мне название любого сайта (например, «Озон» или «Яндекс»), я зайду на него, найду встроенные рекламные домены и предложу заблокировать их в один тап."
            lower.contains("маршрут") || lower.contains("напрям") || lower.contains("vpn") || lower.contains("впн") ->
                "Российские сайты я направляю напрямую с российским DNS (Яндекс), а зарубежные (Gemini, YouTube, Telegram и т.п.) — через VPN с Cloudflare DNS. Просто напиши название сайта, и я всё настрою."
            lower.contains("батар") || lower.contains("ram") || lower.contains("cpu") ->
                "Лимиты сейчас: RAM ${cfg.maxRamMb} МБ, CPU ${cfg.cpuThreads} пот., экономия батареи: ${if (cfg.batterySaverMode) "вкл" else "выкл"}."
            lower.contains("спасиб") || lower.contains("круто") || lower.contains("супер") || lower.contains("молодец") ->
                "Пожалуйста! Всегда на связи — пиши, если нужно что-то проверить или настроить."
            lower.contains("помощ") || lower.contains("help") || lower.contains("что умеешь") || lower.contains("команд") ->
                "Пиши в абсолютно любой форме! Например:\n" +
                    "• «Зайди на сайт Gemini» или просто «озон»\n" +
                    "• «Сделай чтобы ютуб шёл через VPN»\n" +
                    "• «Проверь лучший DNS»\n" +
                    "• «Как тебя зовут?» / «Статистика» / «Откати последнее изменение»"
            else ->
                "Я тебя понял («${original.take(90)}»). Если хочешь, чтобы я проверил конкретный сайт или настроил для него маршрут, DNS и блокировку рекламы — просто упомяни его название (например, «Gemini», «Озон», «YouTube» или любой домен), и я сразу зайду туда, всё проверю и предложу правило!"
        }
    }
}
