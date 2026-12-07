package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class CallProvidersTest {
    @Test
    fun parsesTelemostInviteLink() {
        assertEquals(
            listOf("tm:12345678901234"),
            CallProviders.parseLinks(CallProviders.TELEMOST, "https://telemost.yandex.ru/j/12345678901234"),
        )
    }

    @Test
    fun parsesOkMessagesJoinInviteToken() {
        val token = "AbCdEf0123_ghIJKLmnoPQRstuVWxyz-4567abcdefghijklmno"
        assertEquals(
            listOf("ok:$token"),
            CallProviders.parseLinks(CallProviders.OK, "https://ok.ru/messages/join/$token"),
        )
    }

    @Test
    fun continuesToAcceptLegacyOkCallUrlsAndIgnoresUnknownHosts() {
        assertEquals(
            listOf("ok:QWERTY12"),
            CallProviders.parseLinks(CallProviders.OK, "https://www.ok.ru/call/join/QWERTY12?from=share"),
        )
        assertEquals(
            emptyList<String>(),
            CallProviders.parseLinks(CallProviders.OK, "https://example.invalid/messages/join/QWERTY12"),
        )
    }
}
