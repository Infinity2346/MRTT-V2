package com.mrtt.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Каталог строго российских списков доменов (100% РФ — без зарубежных сайтов,
 * общих иностранных CDN и рекламных трекеров).
 *
 * Почему нельзя грузить сырой `MetaCubeX/category-ru.list`:
 * 1. Он использует wildcard `+.ru`, а конкретные `.ru`-домены (gosuslugi.ru,
 *    sberbank.ru, yandex.ru, ozon.ru и т.д.) оттуда выкинуты как «избыточные».
 * 2. Вместо них в сыром файле ~1000+ записей с иностранными/общими TLD
 *    (`.com`, `.de`, `.nl`, `.ae`, `.eu`, `.cn`, `akamaized.net`, `amazonaws.com`,
 *    `ubs.com`, `edna.io`) и рекламные/телеметрийные поддомены.
 *
 * Поэтому каждый пресет:
 * - содержит проверенные базовые домены (в порядке приоритета);
 * - при загрузке с MetaCubeX пропускает каждую строку через [isStrictlyRussianDomain]
 *   (только российские домены верхнего уровня + узкий белый список 100% российских
 *   сервисов на международных TLD вроде `vk.com`, `userapi.com`, `yastatic.net`);
 * - отбрасывает зарубежные бренды, общие CDN, рекламу и телеметрию.
 */
internal object RuDomainLists {
    private const val CACHE_TTL_MS = 30 * 60 * 1000L
    private const val MAX_DOMAINS_PER_PRESET = 1_500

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

    data class Preset(
        val id: String,
        val name: String,
        val description: String,
        /** Ключи geosite MetaCubeX (могут быть пустыми для мгновенного встроенного списка). */
        val remoteKeys: List<String> = emptyList(),
        /** Проверенные базовые RU-домены в порядке приоритета (всегда доступны офлайн). */
        val seedDomains: List<String> = emptyList(),
    ) {
        val supportsRefresh: Boolean get() = remoteKeys.isNotEmpty()
    }

    data class DownloadResult(
        val domains: List<String>,
        val fromCache: Boolean = false,
        val offlineFallback: Boolean = false,
    )

    private val cache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    val presets: List<Preset> = listOf(
        Preset(
            id = "ru-core",
            name = "Основные RU-сайты",
            description = "Госуслуги, банки, Яндекс, VK, MAX, Ozon, WB, Авито, операторы, доставка и СМИ · мгновенно",
            seedDomains = CORE_RU_DOMAINS,
        ),
        Preset(
            id = "ru-gov",
            name = "Госуслуги и гос. сайты",
            description = "Госуслуги, ФНС, СФР, суды, ЕМИАС и региональные порталы РФ",
            remoteKeys = listOf("category-gov-ru"),
            seedDomains = listOf(
                "gosuslugi.ru", "esia.gosuslugi.ru", "gu-st.ru", "mos.ru", "nalog.gov.ru",
                "gov.ru", "government.ru", "kremlin.ru", "sfr.gov.ru", "pfr.gov.ru",
                "fssp.gov.ru", "emias.mos.ru", "emias.info", "gorzdrav.spb.ru",
                "customs.ru", "rosreestr.gov.ru", "rospotrebnadzor.ru", "roskomnadzor.gov.ru",
                "xn--b1aew.xn--p1ai", "xn--90adear.xn--p1ai", "pochta.ru", "rzd.ru",
            ),
        ),
        Preset(
            id = "ru-bank",
            name = "Банки и финансы",
            description = "Российские банки, СБП, МИР и финансовые сервисы",
            remoteKeys = listOf("category-bank-ru"),
            seedDomains = listOf(
                "sberbank.ru", "online.sberbank.ru", "sber.ru", "tbank.ru", "tinkoff.ru",
                "vtb.ru", "online.vtb.ru", "alfabank.ru", "gazprombank.ru", "raiffeisen.ru",
                "sovcombank.ru", "psbank.ru", "rshb.ru", "open.ru", "pochtabank.ru",
                "bank.ozon.ru", "finance.ozon.ru", "bank.yandex.ru", "pay.yandex.ru",
                "mtsbank.ru", "mkb.ru", "otpbank.ru", "bspb.ru", "akbars.ru",
                "uralsib.ru", "rsb.ru", "rencredit.ru", "yoomoney.ru",
                "nspk.ru", "sbp.nspk.ru", "mironline.ru", "mirpayonline.ru",
                "cbr.ru", "moex.ru", "banki.ru", "sravni.ru", "bcs.ru", "finam.ru",
            ),
        ),
        Preset(
            id = "ru-social",
            name = "VK, MAX, ОК, Mail",
            description = "ВКонтакте, MAX, Одноклассники, Почта Mail.ru, RuStore, Дзен",
            remoteKeys = listOf("vk", "ok", "dzen"),
            seedDomains = listOf(
                "vk.com", "vk.ru", "m.vk.com", "id.vk.com", "api.vk.com", "login.vk.ru",
                "vk.me", "vk.cc", "vkvideo.ru", "vkplay.ru", "userapi.com",
                "vk-cdn.net", "cdn-vk.net", "vkuser.net", "vkuservideo.net", "vkuseraudio.com",
                "max.ru", "web.max.ru", "api.max.ru", "oneme.ru",
                "ok.ru", "apiok.ru", "odnoklassniki.ru", "okcdn.ru", "mycdn.me",
                "mail.ru", "e.mail.ru", "cloud.mail.ru", "id.mail.ru", "imgsmail.ru",
                "rustore.ru", "dzen.ru", "dzeninfra.ru", "rutube.ru", "rtbcdn.ru",
                "rambler.ru", "sferum.ru", "myteam.mail.ru",
            ),
        ),
        Preset(
            id = "yandex",
            name = "Яндекс",
            description = "Поиск, Почта, Диск, Музыка, Карты, Такси, Маркет, Еда, Кинопоиск",
            remoteKeys = listOf("yandex"),
            seedDomains = listOf(
                "yandex.ru", "ya.ru", "id.yandex.ru", "passport.yandex.ru",
                "mail.yandex.ru", "disk.yandex.ru", "music.yandex.ru", "maps.yandex.ru",
                "taxi.yandex.ru", "go.yandex.ru", "market.yandex.ru", "eda.yandex.ru",
                "lavka.yandex.ru", "pay.yandex.ru", "bank.yandex.ru", "plus.yandex.ru",
                "pogoda.yandex.ru", "translate.yandex.ru", "alice.yandex.ru",
                "cloud.yandex.ru", "kinopoisk.ru", "hd.kinopoisk.ru",
                "yastatic.net", "yandex.net", "yandexcloud.net",
            ),
        ),
        Preset(
            id = "sber",
            name = "Сбер",
            description = "СберБанк, Сбер ID, Мегамаркет, Купер, Самокат, Домклик, 2ГИС",
            remoteKeys = listOf("sber"),
            seedDomains = listOf(
                "sberbank.ru", "online.sberbank.ru", "sber.ru", "id.sber.ru",
                "megamarket.ru", "kuper.ru", "sbermarket.ru", "samokat.ru",
                "sbermobile.ru", "sbercloud.ru", "sberhealth.ru", "eapteka.ru",
                "domclick.ru", "2gis.ru", "sberauto.ru", "sberdevices.ru",
                "sberlogistics.ru", "okko.ru", "sberbank-ins.ru",
            ),
        ),
        Preset(
            id = "ozon",
            name = "Ozon",
            description = "Ozon, Ozon Банк, Ozon Seller и медиа-CDN",
            remoteKeys = listOf("ozon"),
            seedDomains = listOf(
                "ozon.ru", "api.ozon.ru", "bank.ozon.ru", "finance.ozon.ru",
                "seller.ozon.ru", "ozone.ru", "ir.ozone.ru", "cdn1.ozone.ru",
                "o3.ru", "ozonusercontent.com",
            ),
        ),
        Preset(
            id = "wildberries",
            name = "Wildberries",
            description = "Wildberries, WB и серверы изображений",
            remoteKeys = listOf("wildberries"),
            seedDomains = listOf(
                "wildberries.ru", "wb.ru", "seller.wildberries.ru", "wbbasket.ru",
                "wbstatic.net", "wbcontent.net", "rwb.ru", "paywb.ru", "geobasket.ru",
            ),
        ),
        Preset(
            id = "avito",
            name = "Авито и Юла",
            description = "Объявления и сервисы Авито / Юла",
            remoteKeys = listOf("avito"),
            seedDomains = listOf("avito.ru", "m.avito.ru", "avito.st", "youla.ru"),
        ),
        Preset(
            id = "ru-telecom",
            name = "Операторы и связь",
            description = "МТС, МегаФон, Билайн, t2, Yota, Ростелеком, Дом.ру, МГТС",
            remoteKeys = listOf("megafon", "rostelecom"),
            seedDomains = listOf(
                "mts.ru", "login.mts.ru", "lk.mts.ru", "megafon.ru", "lk.megafon.ru",
                "beeline.ru", "t2.ru", "tele2.ru", "yota.ru", "sbermobile.ru",
                "rt.ru", "rostelecom.ru", "onlime.ru", "dom.ru", "domru.ru",
                "ertelecom.ru", "mgts.ru", "ttk.ru", "akado.ru", "wink.ru",
            ),
        ),
        Preset(
            id = "ru-retail",
            name = "Магазины и доставка",
            description = "DNS, М.Видео, Магнит, Пятёрочка, аптеки, Почта, СДЭК",
            remoteKeys = listOf("category-retail-ru", "cdek"),
            seedDomains = listOf(
                "dns-shop.ru", "mvideo.ru", "eldorado.ru", "citilink.ru", "regard.ru",
                "lamoda.ru", "goldapple.ru", "letu.ru", "rivegauche.ru", "sportmaster.ru",
                "detmir.ru", "lemanapro.ru", "obi.ru", "petrovich.ru", "vseinstrumenti.ru",
                "magnit.ru", "5ka.ru", "perekrestok.ru", "vkusvill.ru", "samokat.ru",
                "kuper.ru", "auchan.ru", "metro-cc.ru", "dixy.ru", "krasnoeibeloe.ru",
                "dodopizza.ru", "rostics.ru", "vkusnoitochka.ru", "burgerkingrus.ru",
                "apteka.ru", "zdravcity.ru", "eapteka.ru", "rigla.ru", "366.ru",
                "pochta.ru", "cdek.ru", "boxberry.ru", "dpd.ru", "dellin.ru", "pecom.ru",
                "5post.ru", "chitai-gorod.ru", "labirint.ru", "litres.ru",
            ),
        ),
        Preset(
            id = "ru-media",
            name = "Видео, ТВ и музыка",
            description = "Кинопоиск, Rutube, VK Видео, Иви, Wink, KION, Start, Смотрим",
            remoteKeys = listOf("rutube", "kinopoisk", "wink", "category-entertainment-ru"),
            seedDomains = listOf(
                "kinopoisk.ru", "rutube.ru", "rtbcdn.ru", "vkvideo.ru",
                "ivi.ru", "wink.ru", "kion.ru", "start.ru", "okko.ru",
                "smotrim.ru", "1tv.ru", "ntv.ru", "matchtv.ru", "tnt-online.ru",
                "ctc.ru", "music.yandex.ru", "dzen.ru",
            ),
        ),
        Preset(
            id = "ru-travel",
            name = "Транспорт, карты, авто",
            description = "2ГИС, РЖД, авиабилеты, метро, Авто.ру, Дром, погода",
            remoteKeys = listOf("category-travel-ru", "autoru", "2gis"),
            seedDomains = listOf(
                "2gis.ru", "maps.yandex.ru", "rzd.ru", "pass.rzd.ru",
                "aeroflot.ru", "s7.ru", "uralairlines.ru", "utair.ru",
                "tutu.ru", "aviasales.ru", "onetwotrip.ru", "ostrovok.ru", "sutochno.ru",
                "mosmetro.ru", "transport.mos.ru", "avtodor-tr.ru",
                "delimobil.ru", "belkacar.ru", "citydrive.ru", "whoosh-bike.ru",
                "auto.ru", "drom.ru", "drive2.ru", "exist.ru", "emex.ru", "autodoc.ru",
                "gismeteo.ru",
            ),
        ),
        Preset(
            id = "ru-news",
            name = "Новости и форумы",
            description = "Российские СМИ, IT-издания, Пикабу, DTF, VC, 4PDA",
            remoteKeys = listOf("category-media-ru", "category-tech-media-ru", "category-forums-ru", "4pda"),
            seedDomains = listOf(
                "ria.ru", "rbc.ru", "tass.ru", "lenta.ru", "gazeta.ru",
                "kommersant.ru", "vedomosti.ru", "iz.ru", "kp.ru", "aif.ru",
                "mk.ru", "rg.ru", "interfax.ru", "fontanka.ru", "rambler.ru",
                "sports.ru", "sport-express.ru", "pikabu.ru", "dtf.ru", "vc.ru",
                "4pda.to", "3dnews.ru", "ixbt.ru", "ferra.ru", "cnews.ru", "opennet.ru",
            ),
        ),
        Preset(
            id = "ru-work",
            name = "Работа, учёба, мед.",
            description = "HeadHunter, Циан, ЕМИАС, Инвитро, Дневник.ру, Контур, хостинг РФ",
            remoteKeys = listOf("headhunter", "category-medicine-ru", "category-education-ru"),
            seedDomains = listOf(
                "hh.ru", "hhcdn.ru", "superjob.ru", "rabota.ru", "zarplata.ru", "profi.ru",
                "cian.ru", "domclick.ru", "emias.mos.ru", "emias.info", "gorzdrav.spb.ru",
                "medsi.ru", "invitro.ru", "gemotest.ru", "helix.ru", "prodoctorov.ru",
                "dnevnik.ru", "uchi.ru", "foxford.ru", "resh.edu.ru", "sdamgia.ru",
                "fipi.ru", "skillbox.ru", "gb.ru", "netology.ru", "practicum.yandex.ru",
                "kontur.ru", "diadoc.ru", "1c.ru", "reg.ru", "nic.ru",
                "timeweb.ru", "selectel.ru", "beget.ru",
            ),
        ),
        Preset(
            id = "ru-ai",
            name = "Российский ИИ",
            description = "Алиса, YandexGPT, Сбер Салют, Cloud.ru (только РФ)",
            remoteKeys = listOf("category-ai-ru"),
            seedDomains = listOf(
                "alice.yandex.ru", "ya.ru", "salute.sber.ru",
                "developers.sber.ru", "cloud.ru", "gptunnel.ru", "aiesa.ru",
            ),
        ),
        Preset(
            id = "kaspersky",
            name = "Касперский и Dr.Web",
            description = "Только российские домены (.ru), без зарубежных версий",
            remoteKeys = listOf("kaspersky"),
            seedDomains = listOf(
                "kaspersky.ru", "support.kaspersky.ru", "my.kaspersky.ru", "drweb.ru",
            ),
        ),
        Preset(
            id = "ru-all",
            name = "Все RU-сайты (полный)",
            description = "Базовые + все категории MetaCubeX (.ru/.рф и сервисы РФ)",
            remoteKeys = listOf(
                "category-gov-ru",
                "category-bank-ru",
                "category-ecommerce-ru",
                "category-retail-ru",
                "category-media-ru",
                "category-entertainment-ru",
                "category-travel-ru",
                "category-medicine-ru",
                "category-education-ru",
                "yandex",
                "vk",
                "sber",
                "ozon",
                "wildberries",
            ),
            seedDomains = CORE_RU_DOMAINS,
        ),
    )

    fun byId(id: String): Preset? = presets.firstOrNull { it.id == id }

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
        limit: Int = MAX_DOMAINS_PER_PRESET,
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

    fun clearCache() {
        cache.clear()
    }

    /** Загружает пресет (мгновенно для встроенного или с кэшем/параллельной загрузкой для MetaCubeX). */
    suspend fun download(id: String, forceRefresh: Boolean = false): DownloadResult = withContext(Dispatchers.IO) {
        val preset = requireNotNull(byId(id)) { "Неизвестный список" }
        if (preset.remoteKeys.isEmpty()) {
            return@withContext DownloadResult(filterRussianDomains(preset.seedDomains))
        }
        if (!forceRefresh) {
            val cached = cache[id]
            if (cached != null && System.currentTimeMillis() - cached.first < CACHE_TTL_MS) {
                return@withContext DownloadResult(cached.second, fromCache = true)
            }
        }

        val fetched = coroutineScope {
            preset.remoteKeys.map { key ->
                async { runCatching { fetchRemoteKey(key) }.getOrNull() }
            }.awaitAll()
        }
        val anySuccess = fetched.any { it != null }
        val remoteDomains = fetched.asSequence().filterNotNull().flatten().toList()
        val combined = filterRussianDomains(preset.seedDomains, remoteDomains)

        if (!anySuccess && combined.isEmpty()) {
            throw java.io.IOException("Не удалось скачать список российских доменов")
        }
        if (anySuccess) {
            cache[id] = System.currentTimeMillis() to combined
        }
        DownloadResult(
            domains = combined,
            fromCache = false,
            offlineFallback = !anySuccess,
        )
    }

    private suspend fun fetchRemoteKey(key: String): List<String> {
        val urls = listOf(
            "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/$key.list",
            "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@meta/geo/geosite/$key.list",
        )
        val connect = TunnelHttpConnection.route(limit = 4 * 1024 * 1024)
        var lastError: Exception? = null
        for (url in urls) {
            currentCoroutineContext().ensureActive()
            val connection = connect(URI.create(url).toURL())
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 15_000
                connection.useCaches = false
                if (connection.responseCode != 200) {
                    throw java.io.IOException("HTTP ${connection.responseCode}")
                }
                val domains = ArrayList<String>(256)
                connection.inputStream.use { input ->
                    input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            currentCoroutineContext().ensureActive()
                            ListParser.parse(line, wildcardPlain = true)?.removePrefix("+.")?.let { domain ->
                                if (isStrictlyRussianDomain(domain)) domains.add(domain)
                            }
                        }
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
        throw lastError ?: java.io.IOException("Не удалось загрузить $key")
    }
}
