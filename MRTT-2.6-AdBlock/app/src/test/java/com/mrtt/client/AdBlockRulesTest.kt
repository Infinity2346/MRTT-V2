package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AdBlockRulesTest {
    @Test
    fun parsesHostsAdblockAndDomainSetFormats() {
        assertEquals("ads.example.com", ListParser.parse("0.0.0.0 ads.example.com"))
        assertNull(ListParser.parse("127.0.0.1 localhost"))
        assertEquals("+.tracker.net", ListParser.parse("||tracker.net^"))
        assertEquals("+.tracker.net", ListParser.parse("||tracker.net^\$third-party"))
        assertNull(ListParser.parse("||tracker.net^\$domain=a.com"))
        assertEquals("+.metrics.ru", ListParser.parse("+.metrics.ru"))
        assertEquals("exact.example.org", ListParser.parse("exact.example.org"))
        assertEquals("+.wild.example.org", ListParser.parse("wild.example.org", wildcardPlain = true))
        assertEquals("+.clash.example", ListParser.parse("DOMAIN-SUFFIX,clash.example"))
        assertNull(ListParser.parse("# comment"))
        assertNull(ListParser.parse("1.2.3.4"))
        assertEquals("ads.example.com", ListParser.parse("0.0.0.0 ads.example.com # реклама"))
        // Правила оформления страницы не должны закрывать весь сайт.
        for (line in listOf("mail.ru##.banner", "dzen.ru#@#.ad", "ya.ru#$#body { margin: 0 }", "ok.ru#%#window.a = 1")) {
            assertNull(line, ListParser.parse(line))
        }
    }

    @Test
    fun appModesLegacyAndEffective() {
        val parsed = AppModes.parse("""{"a":"direct_adblock","b":"tunnel"}""")
        assertEquals(AppModes.ADBLOCK, parsed["a"])
        assertEquals(AppModes.DIRECT, AppModes.effective("x", setOf("x"), false, emptyMap()))
        assertEquals(AppModes.TUNNEL_ADBLOCK, AppModes.effective("x", setOf("x"), true, emptyMap()))
        assertNull(AppModes.effective("y", setOf("x"), false, emptyMap()))
    }

    @Test
    fun routingPlanSplitsApps() {
        val modes = mapOf("vpn" to AppModes.TUNNEL, "ad" to AppModes.ADBLOCK, "d" to AppModes.DIRECT)
        val plan = AppRouting.buildTunnelPlan(setOf("ad", "d"), false, modes) { true }
        // «Только AdBlock» входит в VPN (DNS перехватывается и фильтруется),
        // но помечен directExit — трафик выводится мимо удалённого узла.
        // «Напрямую» обходит VPN полностью, как и раньше.
        assertEquals(setOf("d"), plan.disallowed)
        assertEquals(setOf("ad"), plan.directExit)
        assertEquals(DnsPolicyKind.PER_APP, plan.dnsPolicy)
        assertEquals(setOf("vpn"), plan.dnsExempt)
        assertTrue(plan.allowed == null)
        val white = AppRouting.buildTunnelPlan(setOf("vpn"), true, mapOf("vpn" to AppModes.TUNNEL)) { true }
        assertEquals(DnsPolicyKind.NONE, white.dnsPolicy)
        assertFalse(white.allowed.isNullOrEmpty())
    }

    @Test
    fun adBlockDisabledByDefaultAndRemovesStaleActiveFile() {
        val dir = Files.createTempDirectory("adblock-test-").toFile()
        try {
            val ab = AdBlock(dir)
            val initial = ab.status()
            assertFalse(initial.enabled)
            assertEquals(0, initial.rules)
            assertFalse(ab.active.exists())

            // Подкладываем «осиротевший» adblock.list при выключенном master.
            ab.active.writeText("+.ads.example\n")
            assertFalse(ab.syncAndCheckEnabled())
            assertFalse(ab.active.exists())
            assertFalse(ab.status().enabled)
            assertEquals(0, ab.status().rules)
            assertFalse(ab.verdict("ads.example").blocked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adBlockMutationsDoNotAutoEnableMaster() {
        val dir = Files.createTempDirectory("adblock-mut-").toFile()
        try {
            val ab = AdBlock(dir)
            assertFalse(ab.addCustom("ads.example").enabled)
            assertFalse(ab.importList("mine", "tracker.example\n").enabled)
            assertFalse(ab.setSource("ads", false).enabled)
            assertFalse(ab.setSource("ads", true).enabled)
            assertFalse(ab.active.exists())
            assertFalse(ab.syncAndCheckEnabled())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adBlockDisablingDefaultSourcePersistsAcrossReads() {
        val dir = Files.createTempDirectory("adblock-def-").toFile()
        try {
            val ab = AdBlock(dir)
            assertTrue(ab.status().sources.first { it.source.id == "trackers" }.enabled)
            ab.setSource("trackers", false)
            val reloaded = AdBlock(dir).status()
            assertFalse(reloaded.sources.first { it.source.id == "trackers" }.enabled)
            assertFalse(reloaded.enabled)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun oldSeparateListsMoveIntoOneEntryPerKind() {
        val dir = Files.createTempDirectory("adblock-migrate-").toFile()
        try {
            File(dir, "adblock.state.json").writeText(
                """{"master":true,"enabled":["ru-ads","smarttv"],"seenDefaults":["ads","trackers","ru-ads","adguard-dns"]}""",
            )
            val lists = File(dir, "adblock-lists").apply { mkdirs() }
            File(lists, "ads.list").writeText("+.ads.example\nx.ads.example\nlone.example\n")
            File(lists, "ru-ads.list").writeText("+.ads.example\n+.y.ads.example\n")
            val ab = AdBlock(dir)
            assertEquals(setOf("ads", "trackers"), ab.status().sources.filter { it.enabled }.map { it.source.id }.toSet())
            // Файл прежней сборки собирается заново: один раз и без повторов.
            assertTrue(ab.syncAndCheckEnabled())
            assertEquals(listOf("+.ads.example", "lone.example"), ab.active.readLines())
            assertTrue(ab.verdict("x.ads.example").blocked)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun adBlockEnableThenDisableRemovesActiveFile() {
        val dir = Files.createTempDirectory("adblock-toggle-").toFile()
        try {
            val ab = AdBlock(dir)
            // Отключаем сетевые списки по умолчанию, чтобы тест работал офлайн.
            AdBlock.CATALOG.filter { it.enabledByDefault }.forEach { ab.setSource(it.id, false) }
            ab.addCustom("ads.example")
            assertFalse(ab.status().enabled)

            val enabled = ab.change(true)
            assertTrue(enabled.enabled)
            assertTrue(ab.active.isFile)
            assertTrue(ab.verdict("ads.example").blocked)

            val disabled = ab.change(false)
            assertFalse(disabled.enabled)
            assertEquals(0, disabled.rules)
            assertFalse(ab.active.exists())
            assertFalse(ab.verdict("ads.example").blocked)

            // Повторное чтение через новый экземпляр и наличие «старого» состояния без seenDefaults.
            val stateFile = File(dir, "adblock.state.json")
            assertTrue(stateFile.isFile)
            assertFalse(AdBlock(dir).syncAndCheckEnabled())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localPlanRespectsWhitelistAndBlacklist() {
        val selfPkg = "app.mrtt"
        val emptyWhite = AppRouting.buildLocalPlan(emptySet(), whitelist = true, emptyMap()) { true }
        assertEquals(emptySet<String>(), emptyWhite.allowed)
        assertNotNull(AppRouting.missingLocalAppsError(emptyWhite, selfPkg))

        val vpnOnlyWhite = AppRouting.buildLocalPlan(
            setOf("vpn"),
            whitelist = true,
            mapOf("vpn" to AppModes.TUNNEL),
        ) { true }
        assertEquals(emptySet<String>(), vpnOnlyWhite.allowed)
        assertNotNull(AppRouting.missingLocalAppsError(vpnOnlyWhite, selfPkg))

        val mixedWhite = AppRouting.buildLocalPlan(
            setOf("both", "ad", "vpn", "d"),
            whitelist = true,
            mapOf("ad" to AppModes.ADBLOCK, "vpn" to AppModes.TUNNEL, "d" to AppModes.DIRECT),
        ) { true }
        assertEquals(setOf("both", "ad"), mixedWhite.allowed)
        assertEquals(emptySet<String>(), mixedWhite.disallowed)
        assertNull(AppRouting.missingLocalAppsError(mixedWhite, selfPkg))

        val black = AppRouting.buildLocalPlan(
            setOf("d"),
            whitelist = false,
            mapOf("vpn" to AppModes.TUNNEL, "ad" to AppModes.ADBLOCK),
        ) { true }
        assertNull(black.allowed)
        assertEquals(setOf("d", "vpn"), black.disallowed)
        assertNull(AppRouting.missingLocalAppsError(black, selfPkg))
    }

    @Test
    fun displayBadgeReflectsAdBlockEnabled() {
        assertEquals("VPN" to true, AppModes.displayBadge(AppModes.TUNNEL_ADBLOCK, adBlockEnabled = false))
        assertEquals(AppModes.TUNNEL, AppModes.displayIconMode(AppModes.TUNNEL_ADBLOCK, adBlockEnabled = false))
        assertEquals("AD · выкл." to false, AppModes.displayBadge(AppModes.ADBLOCK, adBlockEnabled = false))
        assertEquals("VPN" to true, AppModes.displayBadge(AppModes.TUNNEL, adBlockEnabled = false))
        assertEquals("Напрямую" to true, AppModes.displayBadge(AppModes.DIRECT, adBlockEnabled = false))
        assertEquals("VPN + AD" to true, AppModes.displayBadge(AppModes.TUNNEL_ADBLOCK, adBlockEnabled = true))
        assertEquals("AD" to true, AppModes.displayBadge(AppModes.ADBLOCK, adBlockEnabled = true))
        assertNull(AppModes.displayBadge(null, adBlockEnabled = false))
    }
}
