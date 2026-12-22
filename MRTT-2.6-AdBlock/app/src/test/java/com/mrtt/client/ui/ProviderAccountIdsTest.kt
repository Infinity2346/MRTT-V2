package com.mrtt.client.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderAccountIdsTest {

    @Test
    fun suggestNextAccountLabelCountsPerProviderAndSkipsDuplicates() {
        assertEquals("1 аккаунт", suggestNextAccountLabel("vk", emptyMap(), emptyMap()))
        assertEquals("1 аккаунт", suggestNextAccountLabel("max", emptyMap(), emptyMap()))

        val accounts = mapOf("vk-owner" to "vk", "max-1-akkaunt" to "max")
        val labels = mapOf("max-1-akkaunt" to "1 аккаунт")
        assertEquals("2 аккаунт", suggestNextAccountLabel("vk", accounts, labels))
        assertEquals("2 аккаунт", suggestNextAccountLabel("max", accounts, labels))

        val withGap = mapOf("vk-a" to "vk", "vk-b" to "vk")
        val gapLabels = mapOf("vk-a" to "3 аккаунт", "vk-b" to "Рабочий")
        assertEquals("4 аккаунт", suggestNextAccountLabel("vk", withGap, gapLabels))
    }

    @Test
    fun deriveServerAccountIdPreservesFreeAsciiAndTransliteratesCyrillic() {
        assertEquals("vk-main", deriveServerAccountId("vk", "vk-main", emptySet()))
        assertEquals("vk-1-akkaunt", deriveServerAccountId("vk", "1 аккаунт", emptySet()))
        assertEquals("max-1-akkaunt", deriveServerAccountId("max", "1 аккаунт", setOf("vk-1-akkaunt")))
        assertEquals("vk-vtoroy-akkaunt", deriveServerAccountId("vk", "Второй аккаунт", emptySet()))
        assertEquals("max-rabochiy", deriveServerAccountId("max", "Рабочий", emptySet()))
        assertEquals("ok-1-akkaunt", deriveServerAccountId("ok", "1 аккаунт", emptySet()))
        assertEquals("ok-account", deriveServerAccountId("ok", "🔥✨", emptySet()))
        assertEquals("vk-account", deriveServerAccountId("vk", "🔥✨", emptySet()))

        // Does not overwrite an already taken ID (same or other provider).
        val taken = setOf("vk-1-akkaunt", "vk-1-akkaunt-2")
        assertEquals("vk-1-akkaunt-3", deriveServerAccountId("vk", "1 аккаунт", taken))
        assertEquals("max-main-2", deriveServerAccountId("max", "max-main", setOf("max-main")))
        assertEquals("max-vk-shared", deriveServerAccountId("max", "vk-shared", setOf("vk-shared")))

        // Respects 64-char server ID limit even for long Cyrillic labels + collision suffix.
        val longName = "Очень длинное название серверного аккаунта для проверки обрезки длины идентификатора"
        val id1 = deriveServerAccountId("vk", longName, emptySet())
        val id2 = deriveServerAccountId("vk", longName, setOf(id1))
        assertTrue(PROVIDER_ACCOUNT_ID_REGEX.matches(id1))
        assertTrue(PROVIDER_ACCOUNT_ID_REGEX.matches(id2))
        assertTrue(id1.length <= 64 && id2.length <= 64)
        assertTrue(id1 != id2)
    }

    @Test
    fun duplicateLabelCheckIsCaseInsensitiveWithinSameProvider() {
        val accounts = mapOf("vk-1" to "vk", "max-1" to "max")
        val labels = mapOf("vk-1" to "1 аккаунт")

        assertTrue(hasDuplicateAccountLabel("vk", "1 АККАУНТ", accounts, labels))
        assertTrue(hasDuplicateAccountLabel("vk", "  1 аккаунт  ", accounts, labels))
        assertFalse(hasDuplicateAccountLabel("vk", "1 аккаунт", accounts, labels, excludeId = "vk-1"))
        // Same display label is allowed on a different provider (VK vs MAX).
        assertFalse(hasDuplicateAccountLabel("max", "1 аккаунт", accounts, labels))
        assertTrue(hasDuplicateAccountLabel("max", "max-1", accounts, labels))
    }

    @Test
    fun parseAndBuildAccountLabelsFilterInvalidAndIdentityEntries() {
        val raw = """
            {"vk-1":"vk","max-2":"max"}
            $ACCOUNT_LABELS_SEPARATOR
            {"vk-1":" 1 аккаунт\n","max-2":"max-2","bad id!":"nope","empty":"   ","num":123}
        """.trimIndent()
        val (providers, labels) = parseAccountListOutput(raw)
        assertEquals("""{"vk-1":"vk","max-2":"max"}""", providers)
        assertEquals(mapOf("vk-1" to "1 аккаунт"), labels)

        // Malformed labels JSON falls back safely to empty map.
        val (providers2, labels2) = parseAccountListOutput("{}\n$ACCOUNT_LABELS_SEPARATOR\n{not-json")
        assertEquals("{}", providers2)
        assertEquals(emptyMap<String, String>(), labels2)

        // Missing binary sentinel is preserved cleanly.
        val (sentinel, _) = parseAccountListOutput("MRTT_SERVER_BINARY_MISSING\n$ACCOUNT_LABELS_SEPARATOR\n")
        assertEquals("MRTT_SERVER_BINARY_MISSING", sentinel)

        val built = buildAccountLabelsJson(
            mapOf("vk-1" to "1 аккаунт", "vk-2" to "vk-2", "bad/key" to "x", "vk-3" to "Второй"),
            validIds = setOf("vk-1", "vk-2", "bad/key"),
        )
        assertEquals("""{"vk-1":"1 аккаунт"}""", built)
    }

    @Test
    fun formatBoundAccountsSummaryUsesFriendlyLabelsWhenPresent() {
        val bound = mapOf("max" to setOf("max-1-akkaunt"), "vk" to setOf("vk-owner", "vk-2-akkaunt"))
        val labels = mapOf("vk-2-akkaunt" to "Второй аккаунт", "max-1-akkaunt" to "1 аккаунт")
        assertEquals(
            "VK: Второй аккаунт, vk-owner · MAX: 1 аккаунт",
            formatBoundAccountsSummary(bound, labels),
        )
        assertEquals(
            "VK: vk-2-akkaunt, vk-owner · MAX: max-1-akkaunt",
            formatBoundAccountsSummary(bound),
        )
    }
}
