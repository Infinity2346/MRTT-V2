package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RouteRulesTest {
    private fun cidr(s: String): Ipv4Cidr = requireNotNull(BypassRoutes.parseCidr(s))

    private fun lines(addresses: List<String>, domains: List<String>, entries: (String, Int) -> List<String> = { _, _ -> emptyList() }) =
        buildList { RouteRules.write(addresses, domains, entries) { add(it) } }

    @Test
    fun sortsRulesForAndroidAndGo() {
        val out = lines(
            addresses = listOf("203.0.113.0/24", "geoip:ru", "192.168.1.5", "0.0.0.0/0"),
            domains = listOf("*.Example.ru", "www.example.ru", "telegram.org", "geosite:shop"),
        ) { rule, _ ->
            if (rule == "geoip:ru") listOf("5.8.0.0/16", "149.154.160.0/20", "10.0.0.0/8") else error("нет\nбазы")
        }
        // Домашняя сеть первой: её Go через свой выход целиком не заменит.
        assertEquals(listOf("s 192.168.1.5/32", "s 203.0.113.0/24"), out.filter { it.startsWith("s ") })
        assertEquals(listOf("e geosite:shop — нет базы"), out.filter { it.startsWith("e ") })
        // Telegram и служебные сети из российской базы мимо туннеля не идут.
        assertEquals(setOf("r 203.0.113.0/24", "r 192.168.1.5/32", "r 5.8.0.0/16"), out.filter { it.startsWith("r ") }.toSet())
        assertEquals(listOf("d example.ru"), out.filter { it.startsWith("d ") })
        assertTrue(out.indexOfFirst { it.startsWith("r ") } > out.indexOfLast { it.startsWith("s ") || it.startsWith("e ") })
    }

    @Test
    fun readsOnlyItsOwnFile() {
        val file = File.createTempFile("routes", ".txt")
        try {
            file.writeText("H 1\ns 10.0.0.0/8\ne ошибка\nr 10.0.0.0/8\ns 11.0.0.0/8\n")
            val got = requireNotNull(RouteRules.read(file, "H 1"))
            assertEquals(listOf(cidr("10.0.0.0/8")), got.local)
            assertEquals(listOf("ошибка"), got.errors)
            assertNull(RouteRules.read(file, "H 2"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun androidGetsFewRoutes() {
        val many = (0 until 500).map { cidr("20.${it / 256}.${it % 256}.0/25") }
        val modern = RouteRules.systemPlan(listOf(cidr("192.168.0.0/16"), cidr("1.1.1.0/24")) + many, listOf("1.1.1.1"), true)
        assertEquals("0.0.0.0/0", modern.allowedIps)
        assertTrue(modern.excludedCidrs.size <= 64)
        assertTrue(cidr("192.168.0.0/16") in modern.excludedCidrs)
        assertFalse("DNS туннеля не исключается", modern.excludedCidrs.any { it.overlaps(cidr("1.1.1.1/32")) })

        val old = RouteRules.systemPlan(listOf(cidr("192.168.0.0/16")) + many, emptyList(), false)
        assertTrue(old.allowedCount in 2..200)
        assertEquals("0.0.0.0/0", RouteRules.systemPlan(emptyList(), emptyList(), true).allowedIps)
    }
}
