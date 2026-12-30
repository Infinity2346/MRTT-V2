package com.mrtt.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.Locale

/**
 * Один общий список российских сайтов (без зарубежных, общих иностранных CDN и трекеров):
 * встроенные домены, самые посещаемые в России сайты, списки MetaCubeX, hxehex и roscomvpn.
 *
 * Почему нельзя грузить сырой `MetaCubeX/category-ru.list`:
 * 1. Он использует wildcard `+.ru`, а конкретные `.ru`-домены (gosuslugi.ru,
 *    sberbank.ru, yandex.ru, ozon.ru и т.д.) оттуда выкинуты как «избыточные».
 * 2. Вместо них в сыром файле ~1000+ записей с иностранными/общими TLD
 *    (`.com`, `.de`, `.nl`, `.ae`, `.eu`, `.cn`, `akamaized.net`, `amazonaws.com`,
 *    `ubs.com`, `edna.io`) и рекламные/телеметрийные поддомены.
 *
 * Поэтому каждая скачанная строка проходит через [isStrictlyRussianDomain]: только российские
 * зоны и узкий белый список сервисов РФ в международных зонах вроде `vk.com`, `userapi.com`.
 */
internal object RuDomainLists {
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val MAX_DOMAINS = 8_000

    /** Сколько самых посещаемых в России сайтов просматриваем (граница группы в отчёте Chrome). */
    private const val POPULAR_RANK = 10_000

    /** Исключительно российские национальные и кириллические TLD (punycode). */
    internal val RUSSIAN_TLDS = setOf(
        "ru",
        "su",
        "xn--p1ai",     // .рф
        "moscow",
        "xn--80adxhks", // .москва
        "tatar",
        "xn--d1acj3b",  // .дети
        "xn--p1acf",    // .рус
        "yandex",
    )

    /**
     * Узкий список проверенных 100% российских сервисов/CDN, чей основной домен
     * зарегистрирован не в `.ru` (и без которого само российское приложение не откроется).
     * Поддомены допускаются только если не содержат рекламных/зарубежных меток.
     */
    private val VERIFIED_RUSSIAN_NON_RU_DOMAINS = setOf(
        // VK (ВКонтакте / VK Видео / VK Музыка)
        "vk.com",
        "vk.me",
        "vk.cc",
        "userapi.com",
        "vk-cdn.net",
        "cdn-vk.net",
        "vkuser.net",
        "vkuservideo.net",
        "vkuseraudio.com",
        "vkuserlive.net",
        // Яндекс (статика и инфраструктура РФ)
        "yastatic.net",
        "yandex.net",
        "yandexcloud.net",
        // Одноклассники / VK медиа-CDN
        "mycdn.me",
        // Wildberries / Ozon / Авито статика
        "wbstatic.net",
        "wbcontent.net",
        "ozonusercontent.com",
        "avito.st",
        // ЕМИАС (Москва) и 4PDA
        "emias.info",
        "4pda.to",
    )

    /** Токены (разделённые точкой или дефисом), однозначно указывающие на зарубежный сервис/CDN. */
    private val FOREIGN_TOKENS = setOf(
        "google", "googleapis", "googleanalytics", "googlesyndication", "googletagmanager",
        "googleusercontent", "googlevideo", "gstatic", "doubleclick",
        "youtube", "youtubei", "youtu", "ytimg", "ggpht",
        "telegram", "tdesktop", "telesco", "telegra",
        "facebook", "fbcdn", "instagram", "cdninstagram", "whatsapp", "threads",
        "twitter", "twimg", "tiktok", "tiktokcdn", "bytedance",
        "discord", "discordapp", "snapchat", "reddit", "twitch", "linkedin", "pinterest",
        "openai", "chatgpt", "anthropic", "claude", "gemini", "perplexity", "midjourney",
        "netflix", "nflxvideo", "spotify", "scdn", "soundcloud", "hulu", "disney",
        "cloudflare", "akamai", "akamaized", "akamaihd", "amazonaws", "cloudfront",
        "fastly", "edgekey", "edgesuite", "azureedge", "msecnd",
        "microsoft", "windowsupdate", "office365", "bing", "xbox", "azure",
        "apple", "icloud", "mzstatic",
        "github", "githubusercontent", "gitlab", "bitbucket", "stackoverflow",
        "steam", "steampowered", "steamcommunity", "steamstatic", "epicgames", "riotgames",
        "firebase", "crashlytics", "appsflyer", "adjust", "amplitude",
        "signal", "viber", "skype", "zoom", "slack", "notion", "figma", "dropbox",
        "paypal", "stripe", "ubs", "edna", "cloudflareinsights", "comss",
        "boosty", "donationalerts", "binance", "bybit", "okx",
    )

    /** Известные рекламные/трекинговые RU-домены, не нужные в списке обхода. */
    private val AD_AND_TRACKER_EXACT = setOf(
        "adfox.ru", "adriver.ru", "admetrica.ru", "apptracer.ru",
        "cxhub.ru", "mindbox.ru", "popmechanic.ru", "sbermarketing.ru",
        "trace-flow.ru", "vk-analytics.ru", "yandex-metrica.ru",
        "an.yandex.ru", "an.mail.ru", "bs.mail.ru", "bs.yandex.ru",
        "mc.yandex.ru", "amc.yandex.ru", "clck.yandex.ru", "informer.yandex.ru",
        "adfstat.yandex.ru", "metrika.yandex.ru", "appmetrica.yandex.ru",
        "top-fwz1.mail.ru", "top-staging.mail.ru", "r.mail.ru", "r0.mail.ru",
        "r1.mail.ru", "t.mail.ru", "b2.mail.ru", "relap.mail.ru", "xray.mail.ru",
        "radar.imgsmail.ru", "whiteline.mail.ru", "1l-hit.mail.ru", "1l-hit.vkplay.ru",
        "target.vk.ru", "adblogger.vk.ru", "advk.vk.ru", "ms.vk.ru",
        "ms.dzen.ru", "log.dzen.ru", "log.strm.yandex.ru", "visor.sberbank.ru",
        "clickstream.sberbank.ru", "report.ap.yandex-net.ru", "metrika.kontur.ru",
        "ad-cdek.ru", "a.mts.ru", "obs.mts.ru",
    )

    /** Токены в поддоменах (не в корневом имени), указывающие на рекламу или телеметрию. */
    private val AD_SUBDOMAIN_TOKENS = setOf(
        "ad", "ad4", "ads", "adsdk", "adv", "advert", "advertising",
        "adfox", "adriver", "admetrica", "adblogger", "analytics",
        "appmetrica", "apptracer", "clickstream", "counter", "counters",
        "informer", "log", "logs", "marketing", "metric", "metrica", "metrics",
        "metrika", "pixel", "reklama", "sentry", "stat", "stats",
        "target", "telemeter", "telemetry", "track", "tracker", "tracking",
    )

    internal val CORE_RU_DOMAINS: List<String> = listOf(
        // Государство и ключевые сервисы
        "gosuslugi.ru", "esia.gosuslugi.ru", "gu-st.ru", "mos.ru", "nalog.gov.ru",
        "gov.ru", "sfr.gov.ru", "fssp.gov.ru", "emias.mos.ru", "emias.info",
        // Банки и платежи РФ
        "sberbank.ru", "online.sberbank.ru", "sber.ru", "id.sber.ru",
        "tbank.ru", "tinkoff.ru", "vtb.ru", "online.vtb.ru",
        "alfabank.ru", "gazprombank.ru", "raiffeisen.ru", "sovcombank.ru",
        "psbank.ru", "rshb.ru", "pochtabank.ru", "bank.ozon.ru", "finance.ozon.ru",
        "mtsbank.ru", "mkb.ru", "yoomoney.ru", "nspk.ru", "sbp.nspk.ru",
        "mironline.ru", "cbr.ru", "banki.ru",
        // Яндекс
        "yandex.ru", "ya.ru", "id.yandex.ru", "passport.yandex.ru",
        "mail.yandex.ru", "disk.yandex.ru", "music.yandex.ru", "maps.yandex.ru",
        "taxi.yandex.ru", "go.yandex.ru", "market.yandex.ru", "eda.yandex.ru",
        "lavka.yandex.ru", "pay.yandex.ru", "bank.yandex.ru", "pogoda.yandex.ru",
        "kinopoisk.ru", "yastatic.net", "yandex.net",
        // VK, MAX, Одноклассники, Mail.ru, RuStore
        "vk.com", "vk.ru", "id.vk.com", "api.vk.com", "vk.me",
        "userapi.com", "vk-cdn.net", "cdn-vk.net", "vkvideo.ru", "vkplay.ru",
        "max.ru", "web.max.ru", "api.max.ru", "oneme.ru",
        "ok.ru", "okcdn.ru", "mycdn.me",
        "mail.ru", "e.mail.ru", "cloud.mail.ru", "imgsmail.ru",
        "rustore.ru", "dzen.ru", "rutube.ru", "rtbcdn.ru", "rambler.ru",
        // Маркетплейсы и объявления
        "ozon.ru", "api.ozon.ru", "ozone.ru", "ir.ozone.ru", "ozonusercontent.com",
        "wildberries.ru", "wb.ru", "wbstatic.net", "wbcontent.net", "wbbasket.ru",
        "megamarket.ru", "avito.ru", "avito.st", "youla.ru",
        // Операторы связи
        "mts.ru", "lk.mts.ru", "megafon.ru", "lk.megafon.ru",
        "beeline.ru", "t2.ru", "tele2.ru", "yota.ru",
        "rt.ru", "rostelecom.ru", "dom.ru", "mgts.ru",
        // Магазины, еда и аптеки
        "dns-shop.ru", "mvideo.ru", "eldorado.ru", "citilink.ru", "lamoda.ru",
        "goldapple.ru", "letu.ru", "sportmaster.ru", "detmir.ru", "lemanapro.ru",
        "vseinstrumenti.ru", "magnit.ru", "5ka.ru", "perekrestok.ru", "vkusvill.ru",
        "samokat.ru", "kuper.ru", "dodopizza.ru", "vkusnoitochka.ru",
        "apteka.ru", "zdravcity.ru", "eapteka.ru",
        // Доставка и почта
        "pochta.ru", "cdek.ru", "boxberry.ru", "5post.ru", "dellin.ru",
        // Транспорт, карты и авто
        "2gis.ru", "rzd.ru", "aeroflot.ru", "s7.ru", "uralairlines.ru",
        "tutu.ru", "aviasales.ru", "ostrovok.ru", "sutochno.ru",
        "mosmetro.ru", "transport.mos.ru", "auto.ru", "drom.ru", "drive2.ru",
        "gismeteo.ru",
        // Видео, ТВ, книги
        "ivi.ru", "wink.ru", "kion.ru", "start.ru", "smotrim.ru",
        "1tv.ru", "ntv.ru", "matchtv.ru", "litres.ru", "chitai-gorod.ru",
        // СМИ, форумы, работа, недвижимость
        "ria.ru", "rbc.ru", "tass.ru", "lenta.ru", "gazeta.ru",
        "kommersant.ru", "iz.ru", "kp.ru", "interfax.ru", "rg.ru",
        "pikabu.ru", "dtf.ru", "vc.ru", "4pda.to", "sports.ru",
        "hh.ru", "hhcdn.ru", "superjob.ru", "profi.ru", "cian.ru", "domclick.ru",
        // Работа, учёба, хостинг, безопасность
        "kontur.ru", "1c.ru", "reg.ru", "timeweb.ru", "selectel.ru",
        "dnevnik.ru", "uchi.ru", "sdamgia.ru", "kaspersky.ru", "drweb.ru",
    )

    /** Сайты по темам, которых нет в [CORE_RU_DOMAINS]: регионы, вузы, клиники, магазины, СМИ. */
    private val MORE_RU_DOMAINS: List<String> = listOf(
        "government.ru", "kremlin.ru", "pfr.gov.ru", "gorzdrav.spb.ru", "customs.ru",
        "rosreestr.gov.ru", "rospotrebnadzor.ru", "roskomnadzor.gov.ru", "xn--b1aew.xn--p1ai",
        "xn--90adear.xn--p1ai", "open.ru", "otpbank.ru", "bspb.ru", "akbars.ru", "uralsib.ru",
        "rsb.ru", "rencredit.ru", "mirpayonline.ru", "moex.ru", "sravni.ru", "bcs.ru", "finam.ru",
        "m.vk.com", "login.vk.ru", "vk.cc", "vkuser.net", "vkuservideo.net", "vkuseraudio.com",
        "apiok.ru", "odnoklassniki.ru", "id.mail.ru", "dzeninfra.ru", "sferum.ru", "myteam.mail.ru",
        "plus.yandex.ru", "translate.yandex.ru", "alice.yandex.ru", "cloud.yandex.ru",
        "hd.kinopoisk.ru", "yandexcloud.net", "sbermarket.ru", "sbermobile.ru", "sbercloud.ru",
        "sberhealth.ru", "sberauto.ru", "sberdevices.ru", "sberlogistics.ru", "okko.ru",
        "sberbank-ins.ru", "seller.ozon.ru", "cdn1.ozone.ru", "o3.ru", "seller.wildberries.ru",
        "rwb.ru", "paywb.ru", "geobasket.ru", "m.avito.ru", "ru-telecom", "Операторы и связь",
        "МТС, МегаФон, Билайн, t2, Yota, Ростелеком, Дом.ру, МГТС", "megafon", "rostelecom",
        "login.mts.ru", "onlime.ru", "domru.ru", "ertelecom.ru", "ttk.ru", "akado.ru", "regard.ru",
        "rivegauche.ru", "obi.ru", "petrovich.ru", "auchan.ru", "metro-cc.ru", "dixy.ru",
        "krasnoeibeloe.ru", "rostics.ru", "burgerkingrus.ru", "rigla.ru", "366.ru", "dpd.ru",
        "pecom.ru", "labirint.ru", "tnt-online.ru", "ctc.ru", "pass.rzd.ru", "utair.ru",
        "onetwotrip.ru", "avtodor-tr.ru", "delimobil.ru", "belkacar.ru", "citydrive.ru",
        "whoosh-bike.ru", "exist.ru", "emex.ru", "autodoc.ru", "vedomosti.ru", "aif.ru", "mk.ru",
        "fontanka.ru", "sport-express.ru", "3dnews.ru", "ixbt.ru", "ferra.ru", "cnews.ru",
        "opennet.ru", "rabota.ru", "zarplata.ru", "medsi.ru", "invitro.ru", "gemotest.ru",
        "helix.ru", "prodoctorov.ru", "foxford.ru", "resh.edu.ru", "fipi.ru", "skillbox.ru",
        "gb.ru", "netology.ru", "practicum.yandex.ru", "diadoc.ru", "nic.ru", "beget.ru",
        "salute.sber.ru", "developers.sber.ru", "cloud.ru", "gptunnel.ru", "aiesa.ru",
        "support.kaspersky.ru", "my.kaspersky.ru",
    )

    /** Встроенная часть общего списка: работает и без сети. */
    internal val builtIn: List<String> by lazy { filterRussianDomains(CORE_RU_DOMAINS + MORE_RU_DOMAINS) }

    /** Российские домены, которые в самой России заблокированы: напрямую они не откроются. */
    private val BLOCKED_IN_RUSSIA = setOf(
        "amdm.ru", "animespirit.ru", "bestchange.ru", "jut.su", "mangahub.ru", "novayagazeta.ru",
        "pimpletv.ru", "seasonvar.ru", "theins.ru",
    )

    data class DownloadResult(
        val domains: List<String>,
        /** Скачались не все источники. */
        val partial: Boolean = false,
    )

    /** Один источник: зеркала одного файла и то, как достать домен из строки. */
    private class Remote(val urls: List<String>, val domain: (String) -> String?)

    private const val RAW = "https://raw.githubusercontent.com"
    private const val CDN = "https://cdn.jsdelivr.net/gh"

    private fun domainFromListLine(line: String): String? =
        ListParser.parse(line.removePrefix("domain:").removePrefix("full:").substringBefore(" @"), wildcardPlain = true)
            ?.removePrefix("+.")

    private val remotes: List<Remote> = listOf(
        "category-gov-ru", "category-bank-ru", "category-ecommerce-ru", "category-retail-ru", "category-media-ru",
        "category-entertainment-ru", "category-travel-ru", "category-medicine-ru", "category-education-ru",
        "yandex", "vk", "sber", "ozon", "wildberries",
    ).map { key ->
        Remote(
            listOf(
                "$RAW/MetaCubeX/meta-rules-dat/meta/geo/geosite/$key.list",
                "$CDN/MetaCubeX/meta-rules-dat@meta/geo/geosite/$key.list",
            ),
            ::domainFromListLine,
        )
    } + listOf(
        "hxehex/russia-mobile-internet-whitelist" to "main/whitelist.txt",
        "hydraponique/roscomvpn-geosite" to "master/data/whitelist",
        "hydraponique/roscomvpn-geosite" to "master/data/category-ru",
    ).map { (repo, path) ->
        Remote(listOf("$RAW/$repo/$path", "$CDN/$repo@$path"), ::domainFromListLine)
    }

    @Volatile
    private var cache: Pair<Long, List<String>>? = null

    /**
     * Проверяет, что [rawDomain] — строго российский домен (не голый TLD, не IP,
     * не зарубежный домен/CDN и не рекламный трекер).
     */
    fun isStrictlyRussianDomain(rawDomain: String): Boolean {
        val domain = rawDomain.trim()
            .removePrefix("+.")
            .removePrefix("*.")
            .removePrefix(".")
            .trimEnd('.')
            .lowercase(Locale.US)
        if (domain.length !in 4..253 || '.' !in domain || ' ' in domain || '/' in domain || '*' in domain) {
            return false
        }
        val labels = domain.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() || it.length > 63 }) return false
        val tld = labels.last()
        if (tld.all { it.isDigit() }) return false

        if (BypassRoutes.isYouTubeRule(domain) || BypassRoutes.isTelegramRule(domain)) return false
        if (domain in AD_AND_TRACKER_EXACT) return false

        val isRussianTld = tld in RUSSIAN_TLDS
        val isVerifiedNonRu = !isRussianTld && VERIFIED_RUSSIAN_NON_RU_DOMAINS.any { base ->
            domain == base || domain.endsWith(".$base")
        }
        if (!isRussianTld && !isVerifiedNonRu) return false

        // Запрещаем зарубежные бренды и общие CDN (проверка по точным токенам через '-' и '.').
        val rootDomainLabels = if (domain.endsWith(".gov.ru") && labels.size >= 3) {
            labels.dropLast(3)
        } else {
            labels.dropLast(2)
        }
        for (label in labels.dropLast(1)) {
            val tokens = label.split('-')
            if (tokens.any { it in FOREIGN_TOKENS }) return false
        }
        for (label in rootDomainLabels) {
            val tokens = label.split('-')
            if (tokens.any { it in AD_SUBDOMAIN_TOKENS }) return false
        }
        return true
    }

    /** Объединяет базовые и загруженные домены, оставляя только 100% RU без дублей. */
    fun filterRussianDomains(
        seed: Collection<String>,
        remote: Collection<String> = emptyList(),
        limit: Int = MAX_DOMAINS,
    ): List<String> {
        val out = LinkedHashSet<String>()
        fun addNormalized(raw: String) {
            if (out.size >= limit) return
            val cleaned = raw.trim()
                .removePrefix("+.")
                .removePrefix("*.")
                .removePrefix(".")
                .trimEnd('.')
                .lowercase(Locale.US)
            if (isStrictlyRussianDomain(cleaned)) {
                out.add(cleaned)
            }
        }
        // Сначала приоритетные базовые сайты (они должны попадать в таблицу маршрутов первыми).
        seed.forEach(::addNormalized)
        remote.asSequence()
            .map { it.trim().removePrefix("+.").lowercase(Locale.US) }
            .sorted()
            .forEach(::addNormalized)
        return out.toList()
    }

    /** gosuslugi.ru и www.gosuslugi.ru → gosuslugi.ru; msk.spravka.com.ru → spravka.com.ru. */
    internal fun siteOf(host: String): String {
        val labels = host.lowercase(Locale.US).trimEnd('.').split('.')
        val shared = labels.size > 2 && labels.takeLast(2).joinToString(".") in SHARED_SUFFIXES
        return labels.takeLast(if (shared) 3 else 2).joinToString(".")
    }

    private val SHARED_SUFFIXES = setOf(
        "com.ru", "org.ru", "net.ru", "msk.ru", "spb.ru", "nov.ru", "gov.ru", "edu.ru", "ac.ru", "pp.ru",
        "int.ru", "mil.ru", "msk.su", "spb.su",
    )

    /** Общий список: сначала встроенные сайты, потом самые посещаемые, потом остальные. Без поддоменов. */
    internal fun combine(popular: Collection<String>, others: Collection<String>): List<String> {
        val all = filterRussianDomains(builtIn + popular.map(::siteOf), others)
        val known = all.toHashSet()
        return all.filter { domain ->
            siteOf(domain) !in BLOCKED_IN_RUSSIA &&
                generateSequence(domain.substringAfter('.', "")) { it.substringAfter('.', "") }
                    .takeWhile { it.isNotEmpty() }.none { it in known }
        }
    }

    /** Скачивает все источники и собирает один общий список. Без сети — встроенная часть. */
    suspend fun download(forceRefresh: Boolean = false): DownloadResult = coroutineScope {
        cache?.takeIf { !forceRefresh && System.currentTimeMillis() - it.first < CACHE_TTL_MS }
            ?.let { return@coroutineScope DownloadResult(it.second) }
        val slots = Semaphore(6)
        val popular = async(Dispatchers.IO) { slots.withPermit { attempt { fetchPopular() } } }
        val others = remotes.map { remote ->
            async(Dispatchers.IO) { slots.withPermit { attempt { fetch(remote.urls, 4, remote.domain) } } }
        }.awaitAll()
        val top = popular.await()
        val combined = withContext(Dispatchers.Default) { combine(top.orEmpty(), others.filterNotNull().flatten()) }
        val partial = top == null || others.any { it == null }
        if (!partial) cache = System.currentTimeMillis() to combined
        DownloadResult(combined, partial)
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Посещаемые в России сайты по открытому отчёту Chrome (CrUX). Файл выходит раз в месяц и
     * отсортирован по посещаемости, поэтому читаем только его начало.
     */
    private suspend fun fetchPopular(): List<String> {
        val month = java.time.YearMonth.now()
        val urls = (1L..3L).map {
            val name = month.minusMonths(it).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM"))
            "$RAW/InternetHealthReport/crux-top-lists-country/main/data/country/ru/$name.csv.gz"
        }
        var more = true
        return fetch(urls, 16, keepReading = { more }) { line ->
            val rank = line.substringAfterLast(',').toIntOrNull()
            if (rank != null && rank > POPULAR_RANK) more = false
            if (rank == null || !more) null else line.substringBeforeLast(',').substringAfter("://").substringBefore(':')
        }
    }

    private suspend fun fetch(
        urls: List<String>,
        limitMb: Int,
        domain: (String) -> String?,
    ): List<String> = fetch(urls, limitMb, { true }, domain)

    private suspend fun fetch(
        urls: List<String>,
        limitMb: Int,
        keepReading: () -> Boolean,
        domain: (String) -> String?,
    ): List<String> {
        val connect = TunnelHttpConnection.route(limit = limitMb * 1024 * 1024)
        var lastError: Exception? = null
        for (url in urls) {
            currentCoroutineContext().ensureActive()
            val connection = connect(URI.create(url).toURL())
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                if (connection.responseCode != 200) throw java.io.IOException("HTTP ${connection.responseCode}")
                val domains = ArrayList<String>(256)
                connection.inputStream.use { raw ->
                    val input = if (url.endsWith(".gz")) java.util.zip.GZIPInputStream(raw) else raw
                    val reader = input.bufferedReader(Charsets.UTF_8)
                    while (keepReading()) {
                        val line = reader.readLine() ?: break
                        domain(line.trim())?.let(domains::add)
                    }
                }
                return domains
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            } finally {
                connection.disconnect()
            }
        }
        throw lastError ?: java.io.IOException("Не удалось скачать список")
    }
}
