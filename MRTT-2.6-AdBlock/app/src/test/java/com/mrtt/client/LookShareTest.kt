package com.mrtt.client

import com.mrtt.client.ui.parseBirthday
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class LookShareTest {
    private val theme = LookTheme("dark", "forest", false)

    @Test
    fun linkCarriesTheLookButNothingPersonal() {
        val mine = LookSettings(planet = false, liveSpeed = false, holidaysOff = setOf("halloween"), birthday = "09-05", holidayIcon = true, picture = true)
        val link = LookShare.link(mine, theme)
        assertFalse(LookShare.encode(mine, theme, withPicture = true).contains("09-05"))

        val friend = LookSettings(birthday = "03-01", holidayIcon = false)
        val shared = LookShare.parseLink(link, friend)
        assertEquals(theme, shared.theme)
        assertFalse(shared.look.planet)
        assertFalse(shared.look.liveSpeed)
        assertEquals(setOf("halloween"), shared.look.holidaysOff)
        assertFalse("картинка не помещается в ссылку", shared.look.picture)
        assertEquals("03-01", shared.look.birthday)
        assertEquals(false, shared.look.holidayIcon)
        assertFalse(shared.partial)
    }

    @Test
    fun newerLookIsAppliedPartly() {
        val shared = LookShare.parse("""{"v":2,"look":{"planet":false,"rainbow":true},"theme":{"mode":"neon","palette":"mrtt"}}""", null, LookSettings())
        assertFalse(shared.look.planet)
        assertEquals("system", shared.theme.mode)
        assertTrue(shared.partial)
    }

    @Test
    fun strangeLinksAreRejected() {
        for (link in listOf("mrtt://abc", "mrttlook://", "mrttlook://%%%", "mrttlook://AAAA"))
            assertThrows(Exception::class.java) { LookShare.parseLink(link, LookSettings()) }
    }

    @Test
    fun birthdayIsCheckedAsARealDate() {
        assertEquals("09-05", parseBirthday("05.09"))
        assertEquals("02-29", parseBirthday("29.02"))
        assertNull(parseBirthday("31.02"))
        assertNull(parseBirthday("5"))
        assertNull(parseBirthday("00.10"))
    }
}
