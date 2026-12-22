package com.mrtt.client

import com.mrtt.client.ui.adminProfileProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdminSyncTest {
    @Test
    fun missingLimitsKeepExistingProviderInsteadOfGuessing() {
        val current = """{"pin":"sha256/test","prov":"max","bound":["max","vk"]}"""

        assertEquals("max", adminProfileProvider(current, emptyMap(), "password"))
        assertEquals("ok", adminProfileProvider("""{"prov":"ok","bound":["ok"]}""", emptyMap(), "password"))
        assertEquals("vk", adminProfileProvider(current, mapOf("password" to "vk"), "password"))
        assertEquals("", adminProfileProvider(current, mapOf("password" to ""), "password"))
        assertNull(adminProfileProvider("not-json", emptyMap(), "password"))
    }
}
