package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BypassRoutePlanTest {
    private fun cidr(s: String): Ipv4Cidr = requireNotNull(BypassRoutes.parseCidr(s)) { "Invalid CIDR: $s" }

    private fun isCovered(cidrs: List<Ipv4Cidr>, ip: String): Boolean {
        val target = cidr(ip)
        return cidrs.any { it.contains(target) }
    }

    @Test
    fun complementModeNeverDropsUpperIpv4WhenTruncatingManyHoles() {
        // Генерируем 600 разрозненных /32 дыр (как после резолва большого списка доменов).
        // Без бинарного поиска complementCidrs даёт >5000 CIDR, а старый .take(5000)
        // отрезал всю верхнюю половину IPv4 (включая YouTube 142.250.x.x и Telegram 149.154.x.x).
        val holes = (1..600).map { i ->
            val a = 5 + (i % 70)
            val b = (i * 13) % 256
            val c = (i * 29) % 256
            val d = (i * 37) % 254 + 1
            cidr("$a.$b.$c.$d/32")
        }

        val plan = BypassRoutes.computeRoutePlan(
            holes = holes,
            forced = emptyList(),
            preferExcludeRoutes = false,
            maxRoutes = 256,
        )

        assertFalse(plan.useExcludeRoutes)
        assertTrue(plan.truncated)
        assertTrue("Expected <= 256 routes, got ${plan.allowed.size}", plan.allowed.size <= 256)
        assertTrue("Expected at least 1 applied exclude", plan.appliedExcludes > 0)
        assertTrue("Expected fewer excludes than 600", plan.appliedExcludes < 600)

        // Верхняя часть IPv4 (YouTube, Telegram, Google, Discord, конец диапазона) обязана остаться в VPN!
        assertTrue("YouTube 142.250.74.46 dropped!", isCovered(plan.allowed, "142.250.74.46/32"))
        assertTrue("YouTube 172.217.16.14 dropped!", isCovered(plan.allowed, "172.217.16.14/32"))
        assertTrue("Telegram 149.154.167.50 dropped!", isCovered(plan.allowed, "149.154.167.50/32"))
        assertTrue("Telegram 91.108.56.130 dropped!", isCovered(plan.allowed, "91.108.56.130/32"))
        assertTrue("Upper IPv4 220.10.10.10 dropped!", isCovered(plan.allowed, "220.10.10.10/32"))
        assertTrue("End IPv4 255.255.255.254 dropped!", isCovered(plan.allowed, "255.255.255.254/32"))
        assertTrue("Cloudflare DNS 1.1.1.1 dropped!", isCovered(plan.allowed, "1.1.1.1/32"))

        // Первая дыра должна быть реально исключена (не покрыта allowed).
        assertFalse(isCovered(plan.allowed, holes.first().toString()))
        // Последняя (не влезшая в лимит) дыра безопасно остаётся внутри VPN.
        assertTrue(isCovered(plan.allowed, holes.last().toString()))
    }

    @Test
    fun excludeRouteModeKeepsFullDefaultRouteAndCapsExcludesSafely() {
        val holes = (1..1_500).map { i ->
            val a = 77 + (i % 10)
            val b = (i / 256) % 256
            val c = i % 256
            cidr("$a.$b.$c.1/32")
        }

        val plan = BypassRoutes.computeRoutePlan(
            holes = holes,
            forced = emptyList(),
            preferExcludeRoutes = true,
            maxRoutes = 1_024,
        )

        assertTrue(plan.useExcludeRoutes)
        assertTrue(plan.truncated)
        assertEquals(listOf(Ipv4Cidr.ALL), plan.allowed)
        assertTrue(plan.excluded.size <= 1_024)
        assertEquals(plan.excluded.size, plan.appliedExcludes)
        // Первая (самая приоритетная) дыра попала в excludeRoute; последняя — нет.
        assertTrue(plan.excluded.any { it.contains(holes.first()) })
        assertFalse(plan.excluded.any { it.contains(holes.last()) })
    }

    @Test
    fun filterDomainHolesProtectsTelegramYoutubeDnsAndBogons() {
        val candidates = listOf(
            cidr("77.88.55.242/32"),   // Yandex (RU) — разрешено
            cidr("87.240.137.164/32"), // VK (RU) — разрешено
            cidr("1.1.1.1/32"),        // DNS — защищено
            cidr("8.8.8.8/32"),        // DNS — защищено
            cidr("9.9.9.9/32"),        // extraProtected (DNS туннеля) — защищено
            cidr("149.154.167.50/32"), // Telegram DC — защищено
            cidr("91.108.56.100/32"),  // Telegram DC — защищено
            cidr("142.250.74.46/32"),  // Google/YouTube — защищено
            cidr("172.217.16.14/32"),  // Google/YouTube — защищено
            cidr("0.0.0.0/32"),        // bogon/sinkhole — защищено
            cidr("127.0.0.1/32"),      // loopback — защищено
            cidr("10.70.0.1/32"),      // RFC1918 — защищено
            cidr("192.168.1.1/32"),    // RFC1918 — защищено
            cidr("100.64.0.1/32"),     // CGNAT — защищено
            cidr("0.0.0.0/0"),         // весь мир — защищено
        )

        val kept = BypassRoutes.filterDomainHoles(candidates, extraProtected = listOf(cidr("9.9.9.9/32")))

        assertEquals(
            listOf(cidr("77.88.55.242/32"), cidr("87.240.137.164/32")),
            kept,
        )
    }

    @Test
    fun ignoresDefaultAndLoopbackHolesInRoutePlan() {
        val plan = BypassRoutes.computeRoutePlan(
            holes = listOf(cidr("0.0.0.0/0"), cidr("127.0.0.1/32")),
            forced = emptyList(),
            preferExcludeRoutes = true,
        )
        assertEquals(listOf(Ipv4Cidr.ALL), plan.allowed)
        assertTrue(plan.excluded.isEmpty())
        assertEquals(0, plan.appliedExcludes)
        assertFalse(plan.truncated)
    }

    @Test
    fun telegramRuleDetectionMatchesKnownDomainsOnly() {
        assertTrue(BypassRoutes.isTelegramRule("telegram.org"))
        assertTrue(BypassRoutes.isTelegramRule("web.telegram.org"))
        assertTrue(BypassRoutes.isTelegramRule("t.me"))
        assertTrue(BypassRoutes.isTelegramRule("*.telegram.me"))
        assertTrue(BypassRoutes.isTelegramRule("telegra.ph"))
        assertFalse(BypassRoutes.isTelegramRule("tele2.ru"))
        assertFalse(BypassRoutes.isTelegramRule("gosuslugi.ru"))
    }

    @Test
    fun prepareGeoIpCidrsFiltersForeignCdnsForRuAndSortsLargestFirst() {
        val raw = listOf(
            "194.54.12.0/22",    // Sber (RU)
            "2.92.0.0/14",       // Rostelecom (RU, крупный)
            "77.88.32.0/20",     // Yandex (RU) — смежная пара с .48.0/20
            "77.88.48.0/20",
            "104.28.12.176/28",  // Cloudflare WARP (утечка из MetaCubeX geoip/ru)
            "172.68.10.0/24",    // Cloudflare
            "74.125.61.176/29",  // Google (утечка из MetaCubeX geoip/ru)
            "2.16.20.0/23",      // Akamai (утечка из MetaCubeX geoip/ru)
            "146.75.169.192/28", // Fastly (утечка из MetaCubeX geoip/ru)
            "149.154.167.50/32", // Telegram
            "157.240.1.0/24",    // Meta
            "66.22.192.0/24",    // Discord
            "10.0.0.0/8",        // RFC1918
            "9.9.9.9/32",        // extraProtected DNS
        )
        val ru = BypassRoutes.prepareGeoIpCidrs(
            tag = "ru",
            entries = raw,
            filterForeign = true,
            extraProtected = listOf(cidr("9.9.9.9/32")),
        )
        assertEquals(
            listOf(cidr("2.92.0.0/14"), cidr("77.88.32.0/19"), cidr("194.54.12.0/22")),
            ru,
        )

        // Для явно запрошенной не-RU категории (например geoip:cloudflare) Cloudflare не вырезается.
        val cf = BypassRoutes.prepareGeoIpCidrs(
            tag = "cloudflare",
            entries = listOf("104.28.12.176/28", "127.0.0.1/32"),
            filterForeign = true,
        )
        assertEquals(listOf(cidr("104.28.12.176/28")), cf)
    }

    @Test
    fun prepareGeoSiteHostsExpandsCategoryRuAndRejectsForeignLeaks() {
        val raw = listOf(
            "*.ru",
            "*.su",
            "*.xn--p1ai",
            "bilet.nspk.ru",
            "*.vk.com",
            "kp-config-smart-tv.akamaized.net",
            "kp-configs-smart-tv.s3.eu-central-1.amazonaws.com",
            "mvideo.edna.io",
            "*.ubs.com",
            "*.2gis.ae",
            "*.ozonru.eu",
            "*.adriver.ru",
            "*.ads.sber.ru",
            "*.youtube.com",
            "*.telegram.org",
        )
        val hosts = BypassRoutes.prepareGeoSiteHosts("category-ru", raw, excludeTelegram = true)
        assertTrue("Expected gosuslugi.ru from +.ru expansion", "gosuslugi.ru" in hosts)
        assertTrue("Expected sberbank.ru from +.ru expansion", "sberbank.ru" in hosts)
        assertTrue("Expected yandex.ru from +.ru expansion", "yandex.ru" in hosts)
        assertTrue("Expected bilet.nspk.ru", "bilet.nspk.ru" in hosts)
        assertTrue("Expected vk.com", "vk.com" in hosts)
        assertFalse("ru" in hosts)
        assertFalse("kp-config-smart-tv.akamaized.net" in hosts)
        assertFalse("kp-configs-smart-tv.s3.eu-central-1.amazonaws.com" in hosts)
        assertFalse("mvideo.edna.io" in hosts)
        assertFalse("ubs.com" in hosts)
        assertFalse("2gis.ae" in hosts)
        assertFalse("ozonru.eu" in hosts)
        assertFalse("adriver.ru" in hosts)
        assertFalse("ads.sber.ru" in hosts)
        assertFalse("youtube.com" in hosts)
        assertFalse("telegram.org" in hosts)
    }

    @Test
    fun excludeRouteModeHandlesLargeGeoIpSetAndPreservesPriority() {
        val priorityDomain = cidr("194.54.14.186/32")
        val largeGeo = (0 until 13_500).map { i ->
            val a = 5 + (i / 1_024)
            val b = (i / 4) % 256
            val c = (i % 4) * 64
            cidr("$a.$b.$c.0/26")
        }
        val plan = BypassRoutes.computeRoutePlan(
            holes = listOf(priorityDomain) + largeGeo,
            forced = emptyList(),
            preferExcludeRoutes = true,
            maxRoutes = BypassRoutes.MAX_GEOIP_EXCLUDE_ROUTES,
        )
        assertTrue(plan.useExcludeRoutes)
        assertTrue(plan.truncated)
        assertEquals(listOf(Ipv4Cidr.ALL), plan.allowed)
        assertTrue(plan.excluded.size <= BypassRoutes.MAX_GEOIP_EXCLUDE_ROUTES)
        assertTrue("Priority domain IP must survive geoip truncation", plan.excluded.any { it.contains(priorityDomain) })
    }

    @Test
    fun forcedRoutesIncludePublicVpnDnsButSkipPrivateAndBlacklistMode() {
        // Режим БС: публичный DNS-сервер VPN принудительно попадает в маршруты,
        // иначе запросы приложений идут мимо туннеля и AdBlock/отдельный DNS не работают.
        val forced = listOf(cidr("203.0.113.0/24"))
        val protected = listOf(cidr("111.88.96.54/32"), cidr("192.168.1.1/32"), cidr("10.1.2.3/32"))
        val merged = BypassRoutes.forcedWithProtectedDns(forced, protected)
        assertTrue("public VPN DNS must be forced", merged.contains(cidr("111.88.96.54/32")))
        assertFalse("private addresses must not be forced into the tunnel", merged.any { BypassRoutes.isBogonOrPrivate(it) })
        assertTrue("original forced routes must survive", merged.containsAll(forced))

        // Режим ЧС (forced пуст) — без изменений: там DNS уже покрыт 0.0.0.0/0.
        assertEquals(emptyList<Ipv4Cidr>(), BypassRoutes.forcedWithProtectedDns(emptyList(), protected))

        // Повторное добавление того же DNS не дублирует маршрут.
        val again = BypassRoutes.forcedWithProtectedDns(merged, protected)
        assertEquals(merged, again)
    }
}
