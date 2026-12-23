package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuDomainListsTest {
    @Test
    fun commonListKeepsOrderAndDropsSubdomainsBlockedAndForeign() {
        val list = RuDomainLists.combine(
            popular = listOf("www.livelib.ru", "m.livelib.ru", "apkpure.com", "seasonvar.ru", "shop.example.com.ru"),
            others = listOf("cdn.livelib.ru", "zzz-example.ru", "mc.yandex.ru"),
        )
        assertEquals(list.distinct(), list)
        assertEquals("gosuslugi.ru", list.first())
        assertTrue("livelib.ru" in list && "example.com.ru" in list && "zzz-example.ru" in list)
        assertTrue(list.indexOf("livelib.ru") < list.indexOf("zzz-example.ru"))
        for (domain in listOf("cdn.livelib.ru", "apkpure.com", "seasonvar.ru", "mc.yandex.ru", "esia.gosuslugi.ru")) {
            assertFalse(domain, domain in list)
        }
    }

    @Test
    fun corePresetIncludesMajorRealRussianSitesAndApps() {
        val core = RuDomainLists.builtIn
        val expected = listOf(
            "gosuslugi.ru", "sberbank.ru", "yandex.ru", "ya.ru", "vk.com", "vk.ru",
            "max.ru", "ok.ru", "mail.ru", "tbank.ru", "vtb.ru", "alfabank.ru",
            "ozon.ru", "wildberries.ru", "wb.ru", "avito.ru", "rustore.ru",
            "dzen.ru", "rutube.ru", "kinopoisk.ru", "2gis.ru", "mts.ru",
            "megafon.ru", "beeline.ru", "t2.ru", "rt.ru", "mos.ru", "nalog.gov.ru",
            "rzd.ru", "pochta.ru", "cdek.ru", "dns-shop.ru", "mvideo.ru",
            "goldapple.ru", "auto.ru", "hh.ru", "emias.info", "4pda.to",
        )
        for (domain in expected) {
            assertTrue("Core RU list missing $domain", domain in core)
        }
        // Приоритетные сайты должны идти в начале списка (не теряться при алфавитной сортировке).
        assertTrue(core.indexOf("gosuslugi.ru") < 10)
        assertTrue(core.indexOf("sberbank.ru") < 20)
        assertTrue("autodoc.ru" in core)
    }

    @Test
    fun rejectsForeignDomainsSharedCdnsBareTldsAndTrackers() {
        val rejected = listOf(
            // Голые TLD и мусор
            "ru", "su", "xn--p1ai", "moscow", "", "127.0.0.1", "77.88.8.8",
            // Зарубежные сервисы
            "youtube.com", "youtu.be", "googlevideo.com", "google.com", "gstatic.com",
            "telegram.org", "t.me", "web.telegram.org", "instagram.com", "facebook.com",
            "whatsapp.com", "discord.com", "x.com", "twitter.com", "openai.com",
            "chatgpt.com", "github.com", "microsoft.com", "apple.com", "icloud.com",
            "netflix.com", "spotify.com", "tiktok.com", "steampowered.com", "reddit.com",
            // Реальные утечки из сырого MetaCubeX category-ru.list
            "kp-config-smart-tv.akamaized.net",
            "kp-configs-smart-tv.s3.eu-central-1.amazonaws.com",
            "mvideo.edna.io",
            "edna.io",
            "ubs.com",
            "ru.ccb.com",
            "cloudru.cn",
            "asiangooglenetwork.com",
            "2gis.ae",
            "2gis.cz",
            "2gis.com.cy",
            "kaspersky.nl",
            "kaspersky.de",
            "kaspersky.com",
            "dnl-00.geo.kaspersky.com",
            "wildberries.eu",
            "wildberries.es",
            "yandex.com",
            "yandex.com.tr",
            "yandex.com.ua",
            "odnoklassniki.eu",
            "bps-sberbank.by",
            "t-bank.by",
            "hh.kz",
            "comss.one",
            "boosty.to",
            "donationalerts.com",
            "de-rt.com",
            // Реклама / трекеры / Google-поддомены внутри .ru
            "google-analytics-suite.ozon.ru",
            "ads.yandex.ru",
            "mc.yandex.ru",
            "metrika.yandex.ru",
            "appmetrica.yandex.ru",
            "ad.mail.ru",
            "adfox.ru",
            "adriver.ru",
            "sentry.ozon.ru",
            "marketplace-sentry.wb.ru",
            "stats.avito.ru",
            "target.vk.ru",
            "log.dzen.ru",
        )
        for (domain in rejected) {
            assertFalse("Should reject non-RU/tracker domain: $domain", RuDomainLists.isStrictlyRussianDomain(domain))
        }
    }

    @Test
    fun acceptsValidRussianTldsAndVerifiedSubdomains() {
        val accepted = listOf(
            "gosuslugi.ru",
            "example.su",
            "xn--b1aew.xn--p1ai",     // мвд.рф
            "portal.moscow",
            "site.xn--80adxhks",      // .москва
            "kazan.tatar",
            "live.vkvideo.ru",
            "goldapple.ru",
            "autodoc.ru",
            "vk.com",
            "api.vk.com",
            "userapi.com",
            "yastatic.net",
            "wbstatic.net",
            "ozonusercontent.com",
            "avito.st",
            "mycdn.me",
            "emias.info",
            "4pda.to",
        )
        for (domain in accepted) {
            assertTrue("Should accept Russian domain: $domain", RuDomainLists.isStrictlyRussianDomain(domain))
        }
    }
}
