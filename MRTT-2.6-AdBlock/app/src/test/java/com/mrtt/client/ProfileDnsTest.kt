package com.mrtt.client

import com.mrtt.client.ui.profileDnsChoice
import com.mrtt.client.ui.profileDnsValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A profile chooses its own VK DNS and MDTT resolvers; empty keeps the settings. */
class ProfileDnsTest {
    @Test
    fun profileGoDnsBecomesTheGoDnsArgument() {
        assertNull(SettingsStore.profileGoDnsArg(""))
        assertEquals("operator", SettingsStore.profileGoDnsArg("operator"))
        assertEquals("custom:9.9.9.9,1.1.1.1", SettingsStore.profileGoDnsArg("custom:9.9.9.9, 1.1.1.1"))
        assertNull(SettingsStore.profileGoDnsArg("custom:not-an-ip"))
        assertNull(SettingsStore.profileGoDnsArg("evil"))
    }

    @Test
    fun profileMdttDnsBecomesResolvers() {
        assertEquals("", SettingsStore.profileMdttResolvers("operator"))
        assertEquals("77.88.8.8,77.88.8.1", SettingsStore.profileMdttResolvers("yandex"))
        assertEquals("8.8.8.8", SettingsStore.profileMdttResolvers("custom:8.8.8.8"))
        assertEquals("1.1.1.1,1.0.0.1", SettingsStore.mdttResolversFor("cloudflare"))
    }

    @Test
    fun editorRoundTrip() {
        assertEquals("custom" to "9.9.9.9", profileDnsChoice("custom:9.9.9.9"))
        assertEquals("yandex" to "", profileDnsChoice("yandex"))
        assertEquals("custom:9.9.9.9", profileDnsValue("custom", " 9.9.9.9 "))
        assertEquals("", profileDnsValue("custom", "nope"))
        assertEquals("", profileDnsValue("", ""))
    }

    @Test
    fun newDefaultsAndCustomResolverTransports() {
        assertEquals("operator", SettingsStore.normalizeGoDnsPreset(null))
        assertEquals("unified", SettingsStore.normalizeObfsMode(null))
        assertEquals("audio", SettingsStore.normalizeObfsMode("audio"))
        val addresses = "udp://9.9.9.9:53,tls://dns.google,https://dns.google/dns-query"
        val profile = profileDnsValue("custom", addresses)
        assertEquals("custom:$addresses", SettingsStore.profileGoDnsArg(profile))
        assertEquals(addresses, SettingsStore.profileMdttResolvers(profile))
        assertEquals("custom" to "https://dns.google/dns-query", profileDnsChoice("doh:https://dns.google/dns-query"))
    }

    @Test
    fun expandedDnsPresetsNormalizeAndExposeResolvers() {
        val ids = SettingsStore.DNS_PRESETS.map { it.id }
        assertEquals(ids.distinct(), ids)
        assertEquals("nsdi", SettingsStore.normalizeGoDnsPreset("NSDI"))
        assertEquals("195.208.4.1,195.208.5.1", SettingsStore.mdttResolversFor("nsdi"))
        assertEquals("xbox", SettingsStore.normalizeGoDnsPreset("XBOX"))
        assertEquals("xbox", SettingsStore.profileGoDnsArg("xbox"))
        assertEquals("111.88.96.54,111.88.96.55", SettingsStore.mdttResolversFor("xbox"))
        assertEquals("doh-xbox", SettingsStore.normalizeGoDnsPreset("doh-xbox"))
        assertEquals(
            listOf("https://xbox-dns.ru/dns-query"),
            SettingsStore.goDnsDisplay("doh-xbox").servers,
        )
        assertEquals("https://xbox-dns.ru/dns-query", SettingsStore.mdttResolversFor("doh-xbox"))
        assertEquals("adguard", SettingsStore.profileGoDnsArg("adguard"))
        assertEquals("94.140.14.14,94.140.15.15", SettingsStore.profileMdttResolvers("adguard"))
        assertEquals("doh-controld-p2", SettingsStore.normalizeGoDnsPreset("doh-controld-p2"))
        assertEquals(
            listOf("https://freedns.controld.com/p2"),
            SettingsStore.goDnsDisplay("doh-controld-p2").servers,
        )
        assertEquals(
            "https://adblock.dns.mullvad.net/dns-query",
            SettingsStore.mdttResolversFor("doh-mullvad-adblock"),
        )
        // Сохраняем прежний формат отображения для трёх исходных DoH-пресетов.
        assertEquals(listOf("common.dot.dns.yandex.net"), SettingsStore.goDnsDisplay("doh-yandex").servers)
        assertEquals(listOf("cloudflare-dns.com"), SettingsStore.goDnsDisplay("doh-cloudflare").servers)
        assertEquals(listOf("dns.google"), SettingsStore.goDnsDisplay("doh-google").servers)
        // Все встроенные пресеты присутствуют в dnsOptions.
        val optionIds = com.mrtt.client.ui.dnsOptions.map { it.first }.toSet()
        for (preset in SettingsStore.DNS_PRESETS) {
            assertEquals(true, preset.id in optionIds)
            assertEquals(preset.id, SettingsStore.normalizeGoDnsPreset(preset.id))
            assertEquals(preset.isDoh, SettingsStore.isDohGoDnsPreset(preset.id))
            assertEquals(preset.id, SettingsStore.profileGoDnsArg(preset.id))
            assertEquals(preset.addresses.joinToString(","), SettingsStore.mdttResolversFor(preset.id))
        }
    }
}
