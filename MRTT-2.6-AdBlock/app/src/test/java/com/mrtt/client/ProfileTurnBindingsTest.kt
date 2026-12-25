package com.mrtt.client

import org.junit.Assert.*
import org.junit.Test

class ProfileTurnBindingsTest {
    @Test
    fun vkCreatesOnlyEnoughCallsForSelectedWorkers() {
        assertEquals(1, SettingsStore.vkCallCount(1))
        assertEquals(1, SettingsStore.vkCallCount(10))
        assertEquals(2, SettingsStore.vkCallCount(11))
        assertEquals(9, SettingsStore.vkCallCount(90))
        assertEquals(10, SettingsStore.vkCallCount(100))
        assertEquals(100, SettingsStore.VK_ACCOUNT_MAX_WORKERS)
    }

    @Test
    fun bindingKeyMatchesServerDerivation() {
        // Тот же вектор проверяет server/binding_owner_test.go.
        assertEquals("4zicLEvdPHwTvSca36INz4Hxmu3TobRKMdo8t888fz4", bindingKey("max", "client-password"))
    }

    private fun grant(provider: String): TurnBindingConfig = TurnBindingConfig.parse(
        """{"provider":"$provider","peer":"vpn.example:56000","url":"https://vpn.example/api/turn-binding","grant":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}""",
    )

    @Test
    fun switchingToOwnAccountPreservesBothImportedGrantsAndProvider() {
        val imported = ProfileTurnBindings("max", listOf(grant("vk"), grant("max")), defaultTunnel = true)
        val profile = requireNotNull(LegacyMrttLink.importProfile(LegacyMrttLink.shareProfile("VPN", "password", imported)))
        val options = ProfileTurnBindings.parse(requireNotNull(profile.importedBinding))
        assertTrue(options.serverSelected)
        val own = ProfileTurnBindings.parse(options.copy(serverSelected = false).encode())
        assertFalse(own.serverSelected)
        assertEquals("max", own.selected)
        assertEquals(listOf("vk", "max"), own.grants.map { it.provider })
        assertTrue(own.defaultTunnel)
        val server = ProfileTurnBindings.parse(own.copy(serverSelected = true).encode())
        assertTrue(server.serverSelected)
        assertEquals(options.active.grant, server.active.grant)
    }

    @Test
    fun oldBindingDefaultsToServerAccount() {
        assertTrue(ProfileTurnBindings.parse(grant("vk").encode()).serverSelected)
    }

    @Test
    fun ownAccountChoiceSurvivesServerAccessAdoption() {
        val own = ProfileTurnBindings("max", listOf(grant("max")), serverSelected = false)
        val server = own.copy(serverSelected = true)

        assertFalse(shouldAdoptServerProvider(own))
        assertTrue(shouldAdoptServerProvider(server))
        assertTrue(shouldAdoptServerProvider(null))
    }

    @Test
    fun refreshedAccessUpdatesDerivedGrantAndPreservesManualGrant() {
        val oldPin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val newPin = "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBA="
        val before = ConnectionProfile("id", "VPN", "vpn.example:56000", "", 1, 9000, "client-password",
            serverAccess = """{"bp":8443,"pin":"$oldPin","dns":"old.example","dk":"old-secret-123456"}""")
        val derived = TurnBindingConfig.parse(
            """{"provider":"max","peer":"vpn.example:56000","url":"https://vpn.example:8443/api/turn-binding",
                "grant":"${bindingKey("max", before.password)}","pin":"$oldPin","dns":"old.example","dk":"old-secret-123456"}""",
        )
        val legacy = ProfileTurnBindings("vk", listOf(grant("vk"), derived), serverSelected = false, derivedProviders = null)
        val updated = before.copy(
            serverAccess = """{"bp":9443,"pin":"$newPin","dns":"new.example","dk":"new-secret-123456"}""",
        )
        val result = ProfileTurnBindings.parse(legacy.encode()).withUpdatedServerAccess(before, updated)
        assertEquals(setOf("max"), result.derivedProviders)
        assertEquals(legacy.active.encode(), result.active.encode())
        assertFalse(result.serverSelected)
        val refreshed = result.grants.last()
        assertEquals(newPin, refreshed.pin)
        assertEquals("new.example", refreshed.dnsDomain)
        assertEquals("new-secret-123456", refreshed.dnsKey)
        assertEquals("https://vpn.example:9443/api/turn-binding", refreshed.endpoint)
        assertEquals(derived.grant, refreshed.grant)
        val explicit = legacy.copy(derivedProviders = emptySet())
        assertSame(explicit, explicit.withUpdatedServerAccess(before, updated))
    }

    @Test
    fun serverGrantKeepsLegacyWorkerFieldButUsesClientWorkerCount() {
        val max = grant("max")
        val saved = TurnBindingConfig.parse(max.encode())
        assertEquals(20, saved.workers)
        assertEquals(7, saved.workerCount(7))
        assertEquals(100, saved.workerCount(100))
        assertEquals(100, grant("vk").workerCount(101))
        assertEquals(1, grant("vk").workerCount(0))
    }

    @Test
    fun unboundServerAccessDoesNotAutoSelectServerBindingOrShowDot() {
        val pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val dk = "test-secret-123456"
        val unbound = """{"pin":"$pin","dns":"d.example","dk":"$dk","bound":[]}"""
        val boundVk = """{"pin":"$pin","dns":"d.example","dk":"$dk","prov":"vk","bound":["vk"]}"""
        val boundBoth = """{"pin":"$pin","dns":"d.example","dk":"$dk","prov":"max","bound":["max","vk"]}"""
        val legacyUnbound = """{"pin":"$pin","dns":"d.example","dk":"$dk"}"""
        val legacyBound = """{"pin":"$pin","dns":"d.example","dk":"$dk","prov":"vk"}"""

        assertFalse(shouldAutoSelectServerBinding(unbound))
        assertTrue(shouldAutoSelectServerBinding(boundVk))
        assertTrue(shouldAutoSelectServerBinding(boundBoth))
        assertFalse(shouldAutoSelectServerBinding(legacyUnbound))
        assertTrue(shouldAutoSelectServerBinding(legacyBound))

        assertEquals(emptyList<String>(), displayBoundProviders(unbound, null))
        assertEquals(listOf("vk"), displayBoundProviders(boundVk, null))
        assertEquals(listOf("vk", "max"), displayBoundProviders(boundBoth, null))
        assertEquals(emptyList<String>(), displayBoundProviders(legacyUnbound, null))

        // При обновлении подписки, когда серверная привязка снята (bound -> []), derived-привязка выключается.
        val before = ConnectionProfile("id", "VPN", "vpn.example:56000", "", 1, 9000, "client-password", serverAccess = boundVk)
        val after = before.copy(serverAccess = unbound)
        val derivedVk = TurnBindingConfig.parse(
            """{"provider":"vk","peer":"vpn.example:56000","url":"https://vpn.example:56002/api/turn-binding",
                "grant":"${bindingKey("vk", before.password)}","pin":"$pin","dns":"d.example","dk":"$dk"}""",
        )
        val stored = ProfileTurnBindings("vk", listOf(derivedVk), serverSelected = true, derivedProviders = setOf("vk"))
        val refreshed = stored.withUpdatedServerAccess(before, after)
        assertFalse(refreshed.serverSelected)
        assertEquals(emptyList<String>(), displayBoundProviders(unbound, refreshed))

        // Серверная привязка MAX без MDTT (dk пустой, но есть pin и bound=["max"]) включается автоматически.
        val boundMaxNoMdtt = """{"pin":"$pin","prov":"max","bound":["max"]}"""
        assertTrue(shouldAutoSelectServerBinding(boundMaxNoMdtt))
        val reAdded = refreshed.withUpdatedServerAccess(after, before.copy(serverAccess = boundMaxNoMdtt))
        assertTrue(reAdded.serverSelected)
    }

    @Test
    fun serviceIsNeverGuessedAndFollowsTheServer() {
        val pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val old = """{"pin":"$pin","auto":1}"""
        val derived = ProfileTurnBindings("vk", listOf(grant("vk"), grant("max"), grant("ok")),
            derivedProviders = setOf("vk", "max", "ok"))
        // Старая ссылка сервис не называет: VK наугад не показываем.
        assertEquals(emptyList<String>(), displayActiveProviders(old, derived, null))

        val ok = serverAccessWithService(old, "ok", listOf("ok", "vk", "max"))
        assertEquals(setOf("vk", "max", "ok"), serverAccessBoundProviders(ok))
        assertTrue(shouldAutoSelectServerBinding(ok))
        // Привязаны все три, а выбран OK: значок только OK.
        assertEquals(listOf("ok"), displayActiveProviders(ok, derived, null))
        assertEquals(listOf("max"), displayActiveProviders(ok, derived, "max"))
        assertEquals(listOf("vk", "max", "ok"), displayActiveProviders(serverAccessWithService(ok, "all", listOf("vk", "max", "ok")), derived, null))
        // Сервер сервис не выбирал или прислал непривязанный: берётся первый привязанный.
        assertEquals(listOf("max"), displayActiveProviders(serverAccessWithService(old, "", listOf("max")), derived, null))
        assertEquals(listOf("max"), displayActiveProviders(serverAccessWithService(old, "vk", listOf("max")), derived, null))
        assertEquals(old, serverAccessWithService(old, "", emptyList()))

        // Повторный импорт старой ссылки не стирает известный сервис, новая ссылка его меняет.
        assertEquals(listOf("ok"), displayActiveProviders(keepKnownService(old, ok), derived, null))
        val max = serverAccessWithService(old, "max", listOf("max"))
        assertEquals(max, keepKnownService(max, ok))
        assertEquals("", keepKnownService("", ok))
    }

    @Test
    fun threeServicesRunTogetherAndFallBackToWhatIsBound() {
        assertTrue(providerFits("all", listOf("vk", "max", "ok")))
        assertFalse(providerFits("all", listOf("vk", "max")))
        assertTrue(providerFits("both", listOf("vk", "ok")))
        assertFalse(providerFits("both", listOf("ok")))
        // «VK + MAX» не берёт OK, пока привязаны оба названных сервиса.
        assertEquals(listOf("vk", "max"), providerServices("both"))
        assertEquals(listOf("max", "ok"), providerServices("both", listOf("ok", "max")))
        assertEquals("VK + MAX + OK (Beta)", transportProviderTitle("all"))
        assertEquals("VK + MAX", transportProviderTitle("both"))
        assertEquals(listOf("all", "both", "ok", null), listOf(
            listOf("ok", "vk", "max"), listOf("max", "ok"), listOf("ok"), emptyList(),
        ).map(::widestProvider))

        val all = """{"pin":"sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","prov":"all","bound":["ok","vk","max"]}"""
        assertEquals("all", resolveBoundProvider("all", all))
        assertTrue(shouldAutoSelectServerBinding(all))
        assertEquals(listOf("vk", "max", "ok"), displayBoundProviders(all, null))
        // Один сервис отвязали: остаются два, затем один.
        assertEquals("both", resolveBoundProvider("all", """{"prov":"vk","bound":["vk","ok"]}"""))
        assertEquals("ok", resolveBoundProvider("all", """{"bound":["ok"]}"""))
    }

    @Test
    fun allServicesModePassesEveryGrantToGo() {
        val grants = listOf(grant("vk"), grant("max"), grant("ok"))
        val saved = ProfileTurnBindings.parse(ProfileTurnBindings("all", grants).encode())
        assertEquals("all", saved.selected)
        assertEquals("vk", saved.active.provider)
        assertTrue(saved.supportsProvider("both"))

        val env = mutableMapOf<String, String>()
        saved.active.applyTo(env, "/lib", saved.grants, mode = "all")
        assertEquals("max", env["MRTT_BINDING_ALT_PROVIDER"])
        assertEquals("ok", env["MRTT_BINDING_ALT2_PROVIDER"])
        assertEquals("1", env["MRTT_BINDING_ALL"])
        assertNull(env["MRTT_BINDING_BOTH"])

        val single = mutableMapOf<String, String>()
        saved.active.applyTo(single, "/lib", saved.grants)
        assertNull(single["MRTT_BINDING_ALL"])
        assertNull(single["MRTT_BINDING_BOTH"])
        assertThrows(IllegalArgumentException::class.java) { ProfileTurnBindings("all", grants.take(2)) }
    }

    @Test
    fun wbWorksOnlyAloneAndNeverJoinsSharedModes() {
        val all = listOf("vk", "max", "ok", "wb")
        assertTrue(providerFits("wb", all))
        assertFalse(providerFits("both", listOf("vk", "wb")))
        assertFalse(providerFits("all", listOf("vk", "max", "wb")))
        assertEquals(listOf("vk", "max", "ok"), providerServices("all"))
        assertEquals(listOf("max", "ok"), providerServices("both", listOf("ok", "max", "wb")))
        assertEquals(listOf("wb"), providerServices("wb", all))
        assertEquals(listOf("all", "vk", "wb"), listOf(all, listOf("vk", "wb"), listOf("wb")).map(::widestProvider))
        assertEquals("WB не работает", transportProviderTitle("wb"))
        assertEquals(mapOf("wb" to 5), parseServiceWorkers("wb:5"))

        val access = """{"prov":"wb","bound":["vk","wb"]}"""
        assertEquals("wb", resolveBoundProvider("wb", access))
        assertEquals("wb", resolveBoundProvider("max", access))
        assertEquals(setOf("vk", "wb"), serverAccessBoundProviders(access))
    }

    @Test
    fun fourGrantsAreSavedAndPassedToGo() {
        val grants = listOf(grant("vk"), grant("max"), grant("ok"), grant("wb"))
        val saved = ProfileTurnBindings.parse(ProfileTurnBindings("wb", grants).encode())
        assertEquals("wb", saved.active.provider)
        val env = mutableMapOf<String, String>()
        saved.active.applyTo(env, "/lib", saved.grants, mode = "wb")
        assertEquals("wb", env["MRTT_BINDING_PROVIDER"])
        assertEquals(listOf("vk", "max", "ok"),
            listOf("ALT", "ALT2", "ALT3").map { env["MRTT_BINDING_${it}_PROVIDER"] })
        assertEquals(grants[2].grant, env["MRTT_BINDING_ALT3_GRANT"])
        assertNull(env["MRTT_BINDING_ALL"])
        assertNull(env["MRTT_BINDING_BOTH"])
    }

    @Test
    fun phoneChoiceIsPinnedOnlyWhenItDiffersFromServer() {
        assertTrue(serviceChosenOnPhone("vk", """{"prov":"ok","bound":["vk","ok"]}"""))
        assertTrue(serviceChosenOnPhone("vk", """{"prov":"both"}"""))
        assertFalse(serviceChosenOnPhone("ok", """{"prov":"ok"}"""))
        assertFalse(serviceChosenOnPhone("ok", """{"bound":["vk","ok"]}"""))
        assertFalse(serviceChosenOnPhone("ok", ""))
    }
}
