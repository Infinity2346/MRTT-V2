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
}
