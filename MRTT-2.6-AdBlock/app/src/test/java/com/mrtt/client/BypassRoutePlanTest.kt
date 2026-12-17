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
}
