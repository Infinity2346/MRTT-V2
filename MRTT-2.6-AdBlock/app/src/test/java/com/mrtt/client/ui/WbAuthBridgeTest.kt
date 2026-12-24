package com.mrtt.client.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
