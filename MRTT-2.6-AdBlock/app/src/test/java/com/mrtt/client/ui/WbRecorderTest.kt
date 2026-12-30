package com.mrtt.client.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WbRecorderTest {
    @Test
    fun keepsNamesAndHidesSecrets() {
        WbRecorder.clear()
        WbRecorder.add("запрос", "POST /api/vcs/v1/p2p/calls:initiateCall [Bearer куки]")
        WbRecorder.add("токен", "Bearer eyJhbGciOiJIUzI1NiJ9.abcdefghijklmnopqrstuvwxyz0123456789")
        WbRecorder.add("консоль ERROR", "bad request 987654321")
        val text = WbRecorder.text()
        assertTrue(text.contains("calls:initiateCall"))
        assertTrue(text.contains("[Bearer куки]"))
        assertFalse(text.contains("abcdefghijklmnopqrstuvwxyz"))
        assertFalse(text.contains("987654321"))
    }

    @Test
    fun fileHasAHeader() {
        WbRecorder.clear()
        val text = WbRecorder.text()
        assertTrue(text.contains("Запись страницы входа WB Chat"))
        assertTrue(text.contains("<…>"))
    }
}
