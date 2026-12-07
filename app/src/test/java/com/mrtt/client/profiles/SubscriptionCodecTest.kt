package com.mrtt.client.profiles

import com.mrtt.client.ui.utils.formatMrttLink
import com.mrtt.client.ui.utils.parseMrttLink
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionCodecTest {
    @Test
    fun subscriptionRoundTripKeepsNamesAndLinks() {
        val first = formatMrttLink("203.0.113.7", 46000, "pass1234567890ab")
        val second = formatMrttLink("198.51.100.9", 46001, "pass2234567890ab")
        val encoded = encodeSubscription(Subscription("Семья", listOf("Дом" to first, "Дача" to second)))

        val decoded = decodeSubscription(encoded)!!
        assertEquals("Семья", decoded.name)
        assertEquals(listOf("Дом" to first, "Дача" to second), decoded.links)
    }

    @Test
    fun invalidLinksInsideSubscriptionAreDropped() {
        val good = formatMrttLink("203.0.113.7", 46000, "pass1234567890ab")
        val decoded = decodeSubscription(
            encodeSubscription(Subscription("Смесь", listOf("ok" to good, "bad" to "https://example.com"))),
        )!!
        assertEquals(listOf("ok" to good), decoded.links)
    }

    @Test
    fun plainLinksAndGarbageAreNotSubscriptions() {
        assertNull(decodeSubscription(formatMrttLink("203.0.113.7", 46000, "pass1234567890ab")))
        assertNull(decodeSubscription("mrttsub://not-base64"))
    }

    @Test
    fun mixedBase64AndPlainSubscriptionsKeepOnlyValidMrttProfiles() {
        val first = formatMrttLink("203.0.113.7", 46000, "pass1234567890ab")
        val second = formatMrttLink("198.51.100.9", 46001, "pass2234567890ab")
        val mixedPlain = """
            vless://11111111-2222-3333-4444-555555555555@example.com:443?security=reality#Germany
            $first#NL%20Fast
            trojan://secret@example.org:443#Trojan
            hy2://secret@example.net:443#Hysteria2
            ss://YWVzLTI1Ni1nY206cGFzcw==@192.0.2.1:8388#Shadowsocks
            $second
        """.trimIndent()

        val fromPlain = extractMrttProfiles(
            payload = mixedPlain,
            defaultGroup = "Панель",
            subscriptionUrl = "https://sub.example.com/api/v1/sub",
        )
        assertEquals(2, fromPlain.size)
        assertEquals("NL Fast", fromPlain[0].name)
        assertEquals(first, fromPlain[0].link)
        assertEquals("Панель", fromPlain[0].group)
        assertEquals("https://sub.example.com/api/v1/sub", fromPlain[0].subscriptionUrl)
        assertEquals("198.51.100.9", fromPlain[1].name)
        assertEquals(second, fromPlain[1].link)
        assertNotNull(parseMrttLink("$first#NL%20Fast"))

        val base64Body = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mixedPlain.toByteArray(Charsets.UTF_8))
        val fromBase64 = extractMrttProfiles(payload = base64Body, defaultGroup = "Base64Sub")
        assertEquals(listOf(first, second), fromBase64.map { it.link })
        assertEquals(listOf("NL Fast", "198.51.100.9"), fromBase64.map { it.name })
    }

    @Test
    fun subscriptionWithoutMrttLinksReturnsEmptyAndHeaderTitleDecodes() {
        val foreignOnly = Base64.getEncoder().encodeToString(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443#Foreign\ntrojan://pw@host:443".toByteArray(),
        )
        assertEquals(emptyList<ConnectionProfile>(), extractMrttProfiles(foreignOnly))

        val encodedTitle = "base64:" + Base64.getEncoder().encodeToString("Моя подписка".toByteArray(Charsets.UTF_8))
        assertEquals("Моя подписка", decodeSubscriptionHeaderTitle(encodedTitle))
        assertEquals("Plain Title", decodeSubscriptionHeaderTitle("  Plain Title  "))
    }
}
