package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRoutingSelectionTest {
    private val selfPkg = "com.mrtt.client"

    @Test
    fun defaultsToWhitelistWhenUnconfiguredAndPreservesLegacyBlacklist() {
        assertTrue(SettingsStore.resolveDefaultWhitelist(null, null, null))
        assertTrue(SettingsStore.resolveDefaultWhitelist(null, "", "{}"))
        assertTrue(SettingsStore.resolveDefaultWhitelist(null, " , ", "  "))
        assertFalse(SettingsStore.resolveDefaultWhitelist(null, "ru.sberbank", ""))
        assertFalse(SettingsStore.resolveDefaultWhitelist(null, "", """{"ru.sberbank":"direct"}"""))
        assertFalse(SettingsStore.resolveDefaultWhitelist(false, "", ""))
        assertTrue(SettingsStore.resolveDefaultWhitelist(true, "ru.sberbank", ""))
    }

    @Test
    fun blocksStartInWhitelistWithoutInstalledTunnelApp() {
        val installed = setOf(selfPkg, "org.telegram.messenger", "com.android.chrome")

        val emptyPlan = AppRouting.buildTunnelPlan(emptySet(), whitelist = true, emptyMap()) { it in installed }
        assertEquals(AppRouting.NO_APPS_SELECTED_MESSAGE, AppRouting.missingTunnelAppsError(emptyPlan, selfPkg))

        val selfOnlyPlan = AppRouting.buildTunnelPlan(setOf(selfPkg), whitelist = true, emptyMap()) { it in installed }
        assertEquals(AppRouting.NO_APPS_SELECTED_MESSAGE, AppRouting.missingTunnelAppsError(selfOnlyPlan, selfPkg))

        val missingPkgPlan = AppRouting.buildTunnelPlan(setOf("com.removed.app"), whitelist = true, emptyMap()) { it in installed }
        assertEquals(AppRouting.NO_APPS_SELECTED_MESSAGE, AppRouting.missingTunnelAppsError(missingPkgPlan, selfPkg))

        val directOnlyPlan = AppRouting.buildTunnelPlan(
            setOf("org.telegram.messenger"),
            whitelist = true,
            mapOf("org.telegram.messenger" to AppModes.DIRECT),
        ) { it in installed }
        assertEquals(AppRouting.NO_APPS_SELECTED_MESSAGE, AppRouting.missingTunnelAppsError(directOnlyPlan, selfPkg))

        val selectedPlan = AppRouting.buildTunnelPlan(setOf("org.telegram.messenger"), whitelist = true, emptyMap()) { it in installed }
        assertNull(AppRouting.missingTunnelAppsError(selectedPlan, selfPkg))

        val tunnelModePlan = AppRouting.buildTunnelPlan(
            emptySet(),
            whitelist = true,
            mapOf("com.android.chrome" to AppModes.TUNNEL),
        ) { it in installed }
        assertNull(AppRouting.missingTunnelAppsError(tunnelModePlan, selfPkg))
    }

    @Test
    fun allowsEmptyBlacklistWhenExplicitlySelected() {
        val plan = AppRouting.buildTunnelPlan(emptySet(), whitelist = false, emptyMap()) { true }
        assertNull(AppRouting.missingTunnelAppsError(plan, selfPkg))
    }

    @Test
    fun selectingModeAndTogglingCheckboxPreservesAdblockAndDirect() {
        val pkg = "com.example.browser"
        val (sel1, modes1) = AppModes.applyModeSelection(pkg, AppModes.ADBLOCK, emptySet(), emptyMap())
        assertTrue(pkg in sel1)
        assertEquals(AppModes.ADBLOCK, AppModes.effective(pkg, sel1, whitelist = true, modes1))

        // Имитация: у приложения уже задан ADBLOCK без галочки (из прошлой версии) — ставим галочку.
        val (sel2, modes2) = AppModes.toggleSelection(pkg, emptySet(), mapOf(pkg to AppModes.ADBLOCK))
        assertTrue(pkg in sel2)
        assertEquals(AppModes.ADBLOCK, modes2[pkg])
        assertEquals(AppModes.ADBLOCK, AppModes.effective(pkg, sel2, whitelist = true, modes2))

        // То же для DIRECT.
        val (selDirect, modesDirect) = AppModes.toggleSelection(pkg, emptySet(), mapOf(pkg to AppModes.DIRECT))
        assertTrue(pkg in selDirect)
        assertEquals(AppModes.DIRECT, modesDirect[pkg])

        // Снятие галочки убирает приложение и сбрасывает явный режим.
        val (sel3, modes3) = AppModes.toggleSelection(pkg, sel2, modes2)
        assertFalse(pkg in sel3)
        assertNull(modes3[pkg])
        assertNull(AppModes.effective(pkg, sel3, whitelist = true, modes3))

        // Повторная установка без явного режима даёт TUNNEL_ADBLOCK в БС и DIRECT в ЧС.
        val (sel4, modes4) = AppModes.toggleSelection(pkg, sel3, modes3)
        assertEquals(AppModes.TUNNEL_ADBLOCK, AppModes.effective(pkg, sel4, whitelist = true, modes4))
        assertEquals(AppModes.DIRECT, AppModes.effective(pkg, sel4, whitelist = false, modes4))
    }

    @Test
    fun perAppDnsNormalizesPacksAndExtractsEndpoints() {
        assertNull(AppDns.normalize(null))
        assertNull(AppDns.normalize(""))
        assertNull(AppDns.normalize("   "))
        assertNull(AppDns.normalize("evil"))
        assertNull(AppDns.normalize("xbox|1"))
        assertNull(AppDns.normalize("xbox\nSTOP"))
        assertEquals("xbox", AppDns.normalize(" XBOX "))
        assertEquals("doh-xbox", AppDns.normalize("doh-xbox"))
        assertEquals("operator", AppDns.normalize("operator"))
        assertEquals("custom:9.9.9.9,1.1.1.1", AppDns.normalize("custom:9.9.9.9, 1.1.1.1"))

        val map0 = emptyMap<String, String>()
        val map1 = AppDns.withOverride("com.google.android.apps.bard", "xbox", map0)
        val map2 = AppDns.withOverride("org.telegram.messenger", "custom:9.9.9.9", map1)
        assertEquals(map2, AppDns.parse(AppDns.pack(map2)))
        assertEquals("Xbox DNS", AppDns.shortLabel(map2["com.google.android.apps.bard"]))
        assertEquals("111.88.96.54, 111.88.96.55", AppDns.summary(map2["com.google.android.apps.bard"]))
        assertEquals("Свой DNS", AppDns.shortLabel(map2["org.telegram.messenger"]))
        assertEquals("9.9.9.9", AppDns.summary(map2["org.telegram.messenger"]))

        // Сброс возвращает null и убирает пакет из карты, не затрагивая остальные.
        val map3 = AppDns.withOverride("com.google.android.apps.bard", "", map2)
        assertEquals(mapOf("org.telegram.messenger" to "custom:9.9.9.9"), map3)
        assertEquals("", AppDns.pack(emptyMap()))

        // При общем UID с несколькими пакетами выбор детерминированный (по алфавиту).
        val shared = mapOf("b.pkg" to "comss", "a.pkg" to "xbox")
        assertEquals("xbox", AppDns.pickForPackages(arrayOf("b.pkg", "a.pkg"), shared))
        assertNull(AppDns.pickForPackages(arrayOf("other.pkg"), shared))

        // Разбор JSON отбрасывает повреждённые и запрещённые значения.
        val parsed = AppDns.parse("""{"ok":"doh-xbox","bad":"evil","inj":"xbox|1","empty":""}""")
        assertEquals(mapOf("ok" to "doh-xbox"), parsed)

        assertEquals(
            listOf(
                AppDns.Endpoint("udp", "111.88.96.54", 53),
                AppDns.Endpoint("udp", "111.88.96.55", 53),
            ),
            AppDns.endpoints("xbox"),
        )
        assertEquals(
            listOf(AppDns.Endpoint("doh", "xbox-dns.ru", 443, "https://xbox-dns.ru/dns-query")),
            AppDns.endpoints("doh-xbox"),
        )
        assertEquals(
            listOf(
                AppDns.Endpoint("udp", "9.9.9.9", 53),
                AppDns.Endpoint("udp", "2001:4860:4860::8888", 54),
                AppDns.Endpoint("tcp", "8.8.8.8", 53),
                AppDns.Endpoint("tls", "dns.google", 853),
                AppDns.Endpoint("doh", "dns.google", 443, "https://dns.google/dns-query"),
            ),
            AppDns.endpoints("custom:9.9.9.9,udp://[2001:4860:4860::8888]:54,tcp://8.8.8.8,tls://dns.google,https://dns.google/dns-query"),
        )
        assertEquals(
            listOf(AppDns.Endpoint("udp", "2001:4860:4860::8888", 53)),
            AppDns.endpoints("custom:2001:4860:4860::8888"),
        )
        assertEquals(emptyList<AppDns.Endpoint>(), AppDns.endpoints("operator"))
    }

    @Test
    fun localPlanWhitelistFiltersOnlyAppsWithAdblock() {
        val installed = setOf(selfPkg, "org.telegram.messenger", "com.android.chrome")

        // «Только AdBlock» — приложение попадает в локальный фильтр.
        val adblockPlan = AppRouting.buildLocalPlan(
            setOf("org.telegram.messenger"),
            whitelist = true,
            mapOf("org.telegram.messenger" to AppModes.ADBLOCK),
        ) { it in installed }
        assertEquals(setOf("org.telegram.messenger"), adblockPlan.allowed)
        assertEquals(emptySet<String>(), adblockPlan.disallowed)
        assertNull(AppRouting.missingLocalAppsError(adblockPlan, selfPkg))

        // Наследственный идентификатор из старых версий разбирается как «Только AdBlock».
        assertEquals(
            mapOf("org.telegram.messenger" to AppModes.ADBLOCK),
            AppModes.parse("""{"org.telegram.messenger":"direct_adblock"}"""),
        )

        // «VPN + AdBlock» тоже использует фильтр.
        val tunnelAdPlan = AppRouting.buildLocalPlan(
            setOf("com.android.chrome"),
            whitelist = true,
            mapOf("com.android.chrome" to AppModes.TUNNEL_ADBLOCK),
        ) { it in installed }
        assertEquals(setOf("com.android.chrome"), tunnelAdPlan.allowed)
        assertNull(AppRouting.missingLocalAppsError(tunnelAdPlan, selfPkg))

        // Единственное приложение с DIRECT — фильтр запускать нечего.
        val directPlan = AppRouting.buildLocalPlan(
            setOf("org.telegram.messenger"),
            whitelist = true,
            mapOf("org.telegram.messenger" to AppModes.DIRECT),
        ) { it in installed }
        assertEquals(emptySet<String>(), directPlan.allowed)
        assertEquals(
            AppRouting.NO_ADBLOCK_APPS_SELECTED_MESSAGE,
            AppRouting.missingLocalAppsError(directPlan, selfPkg),
        )
    }

    @Test
    fun localPlanBlacklistKeepsAdblockAppsAndDropsDirectAndTunnel() {
        val installed = setOf(selfPkg, "org.telegram.messenger", "com.android.chrome", "com.example.game")
        val plan = AppRouting.buildLocalPlan(
            setOf("org.telegram.messenger", "com.android.chrome"),
            whitelist = false,
            mapOf(
                "org.telegram.messenger" to AppModes.DIRECT,
                "com.android.chrome" to AppModes.TUNNEL,
            ),
        ) { it in installed }

        // В чёрном списке DIRECT и «Только VPN» исключаются из фильтра,
        // «Только AdBlock» и неотмеченные приложения фильтруются.
        assertNull(plan.allowed)
        assertEquals(setOf("org.telegram.messenger", "com.android.chrome"), plan.disallowed)
        assertFalse(plan.disallowed.contains("com.example.game"))
        assertNull(AppRouting.missingLocalAppsError(plan, selfPkg))
    }

    @Test
    fun adblockModeAppsJoinVpnButTrafficExitsDirect() {
        val installed = setOf(selfPkg, "com.example.game", "com.direct.app", "com.vpn.only")

        // «Только AdBlock» входит в VPN-интерфейс: его DNS должен перехватываться
        // и фильтроваться при работающем туннеле. Обещание «без VPN» сохраняется
        // через directExit — трафик выводится мимо удалённого узла (direct_exit.go).
        // «Напрямую» обходит VPN полностью — как и раньше.
        val chS = AppRouting.buildTunnelPlan(
            setOf("com.example.game", "com.direct.app"),
            whitelist = false,
            mapOf(
                "com.example.game" to AppModes.ADBLOCK,
                "com.direct.app" to AppModes.DIRECT,
            ),
        ) { it in installed }
        assertFalse("ADBLOCK-приложение остаётся в VPN", "com.example.game" in chS.disallowed)
        assertTrue("ADBLOCK-приложение помечено directExit", "com.example.game" in chS.directExit)
        assertTrue("DIRECT-приложение обходит туннель", "com.direct.app" in chS.disallowed)
        assertFalse("DIRECT-приложение не в directExit", "com.direct.app" in chS.directExit)
        assertNull(chS.allowed)
        assertEquals(DnsPolicyKind.ALL, chS.dnsPolicy)
        assertEquals(emptySet<String>(), chS.dnsExempt)

        // БС: «Только AdBlock» входит в allowed — туннель запускается, даже если
        // выбраны только такие приложения (фильтрация + прямой выход).
        val bS = AppRouting.buildTunnelPlan(
            setOf("com.example.game"),
            whitelist = true,
            mapOf("com.example.game" to AppModes.ADBLOCK),
        ) { it in installed }
        assertEquals(setOf("com.example.game"), bS.allowed)
        assertEquals(setOf("com.example.game"), bS.directExit)
        assertNull(AppRouting.missingTunnelAppsError(bS, selfPkg))

        // «Только VPN» — в туннеле, но вне DNS-фильтра; «Напрямую» — вне туннеля.
        val plan = AppRouting.buildTunnelPlan(
            setOf("com.vpn.only", "com.direct.app"),
            whitelist = false,
            mapOf(
                "com.vpn.only" to AppModes.TUNNEL,
                "com.direct.app" to AppModes.DIRECT,
            ),
        ) { it in installed }
        assertEquals(setOf("com.vpn.only"), plan.dnsExempt)
        assertTrue("com.direct.app" in plan.disallowed)
        assertEquals(DnsPolicyKind.PER_APP, plan.dnsPolicy)
    }
}
