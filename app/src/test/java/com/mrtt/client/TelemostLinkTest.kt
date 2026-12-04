package com.mrtt.client

import com.mrtt.client.ui.utils.formatMrttLink
import com.mrtt.client.ui.utils.parseMrttLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemostLinkTest {
    @Test
    fun linkCarriesServersTelemostRoomAndTransport() {
        val link = formatMrttLink(
            host = "203.0.113.7",
            peer = 46000,
            password = "pass1234567890ab",
            telemostRoom = "https://telemost.yandex.ru/j/03607661833128",
            telemostSeats = 4,
            transport = MrttConstants.Transport.MODE_TELEMOST,
        )
        val parsed = parseMrttLink(link)!!
        assertEquals("03607661833128", parsed.telemostRoom)
        assertEquals(4, parsed.telemostSeats)
        assertEquals(MrttConstants.Transport.MODE_TELEMOST, parsed.transport)
    }

    @Test
    fun roomParsingHandlesUrlsAndBareIds() {
        assertEquals("03607661833128", TelemostApi.parseRoomId("https://telemost.yandex.ru/j/03607661833128"))
        assertEquals("03607661833128", TelemostApi.parseRoomId("https://telemost.360.yandex.ru/j/03607661833128?foo=1"))
        assertEquals("03607661833128", TelemostApi.parseRoomId("03607661833128"))
        assertNull(TelemostApi.parseRoomId("https://evil.example/j/03607661833128"))
        assertNull(TelemostApi.parseRoomId("abc"))
    }

    @Test
    fun yandexCookieMergeKeepsAuthCookiesOnly() {
        val merged = TelemostApi.mergeYandexCookies(
            "Session_id=3:1700000000.5.0.12345; random_cookie=dropme; yandex_login=testuser",
            "sessionid2=3:1700000000.5.0.67890; sessar=1.1234.abc",
        )
        assertTrue(TelemostApi.hasSessionCookie(merged))
        assertTrue(merged.contains("sessionid2="))
        assertTrue(merged.contains("sessar="))
        assertFalse(merged.contains("random_cookie"))
        assertFalse(TelemostApi.hasSessionCookie("yandex_login=testuser"))
    }
}
