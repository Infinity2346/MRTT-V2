package com.mrtt.client.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WbAuthBridgeTest {

    @Test
    fun acceptsOnlyCompleteSession() {
        assertEquals(WbSession("a.b.c", "key", "100"), parseWbSession("""{"token":"a.b.c","key":"key","user":"100"}"""))
        assertEquals("", parseWbSession("""{"token":"a.b.c","key":"x;y","user":"100"}""")?.validationKey)
        for (bad in listOf(
            "", "[]", """{"token":"","user":"100"}""", """{"token":"a.b.c","user":""}""",
            """{"token":"a b","user":"100"}""", """{"token":"a.b.c","user":"../1"}""", """{"token":"a.b.c","user":".."}""",
        )) assertNull(bad, parseWbSession(bad))
    }

    @Test
    fun calleeByIdNameOrLink() {
        for (link in listOf("https://chat.wb.ru/denisvc", "chat.wb.ru/DenisVC/", " @denisvc ", "denisvc", "http://chat.wb.ru/denisvc?x=1", "https://chat.wb.ru/web/@denisvc")) {
            assertEquals(link, WbCallee(name = "denisvc"), parseWbCallee(link))
        }
        val uuid = "0a1b2c3d-0000-4000-8000-0123456789ab"
        for (id in listOf("123456", uuid)) assertEquals(WbCallee(id = id), parseWbCallee(id))
        assertEquals(WbCallee(id = "123456"), parseWbCallee("https://chat.wb.ru/123456"))
        assertEquals(WbCallee(), parseWbCallee("  "))
        for (bad in listOf("https://chat.wb.ru/", "https://chat.wb.ru/web/", "https://chat.wb.ru/join/abcdefghijklmnop", "https://t.me/denisvc", "денис", "+7 900 000-00-00", "a b")) {
            assertNull(bad, parseWbCallee(bad))
        }
    }

    @Test
    fun readsPageEvents() {
        assertEquals(WbPageEvent.Login(WbSession("a.b.c", "", "100")), parseWbEvent("""{"type":"session","token":"a.b.c","key":"","user":"100"}"""))
        assertEquals(WbPageEvent.Found("denisvc", "200"), parseWbEvent("""{"type":"callee","name":"denisvc","user":"200"}"""))
        assertFalse((parseWbEvent("""{"type":"session","token":"a.b.c","key":"","user":"5","sure":false}""") as WbPageEvent.Login).session.sure)
        assertTrue((parseWbEvent("""{"type":"session","token":"a.b.c","key":"","user":"5"}""") as WbPageEvent.Login).session.sure)
        assertEquals("Токен (cookie): bad", wbAnswers(listOf("Страница: /web/", "Токен (cookie): bad", "Связь: x")))
        assertEquals(WbPageEvent.Report("no-token", listOf("a", "b")), parseWbEvent("""{"type":"report","reason":"no-token","lines":["a","b"]}"""))
        for (bad in listOf("", "{}", """{"type":"callee","user":"../1"}""", """{"type":"session","token":""}""")) assertNull(bad, parseWbEvent(bad))
    }

    @Test
    fun recognisesDownloadPage() {
        assertEquals(true, isWbDownloadPage("https://chat.wb.ru/landing/apps/?from=/profile/privacySettings"))
        assertFalse(isWbDownloadPage(WB_WEB_HOME))
        assertFalse(isWbDownloadPage(wbProfileUrl("denisvc")))
    }

    @Test
    fun payloadMatchesServerRecord() {
        val session = WbSession("a.b.c", "", "100")
        val full = wbAccountPayload(session, "s=1; wbid-sdk-validation-key=from-cookie; s=1; мусор", "200", "dev")
        assertEquals("wb", full.getString("transport"))
        assertEquals("a.b.c", full.getString("token"))
        assertEquals("100", full.getString("user_id"))
        assertEquals("200", full.getString("callee_id"))
        assertEquals("from-cookie", full.getString("validation_key"))
        assertEquals("s=1; wbid-sdk-validation-key=from-cookie", full.getString("cookies"))

        val bare = wbAccountPayload(session.copy(validationKey = "own"), "", "", "dev")
        assertEquals("own", bare.getString("validation_key"))
        assertFalse(bare.has("callee_id"))
        assertFalse(bare.has("cookies"))
    }
}
