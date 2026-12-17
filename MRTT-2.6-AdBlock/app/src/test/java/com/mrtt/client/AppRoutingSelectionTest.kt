package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
