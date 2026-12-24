package com.mrtt.client.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppWindowLayoutTest {
    @Test
    fun phonesKeepTheBottomMenu() {
        for ((w, h) in listOf(320 to 568, 360 to 800, 412 to 915)) with(AppWindowLayout(w, h)) {
            assertFalse(rail); assertFalse(twoPanes); assertFalse(tiny)
        }
    }

    @Test
    fun lowAndWideWindowsGetTheSideMenu() {
        assertTrue(AppWindowLayout(915, 412).rail)
        assertFalse("на низком экране одна колонка", AppWindowLayout(915, 412).twoPanes)
        assertTrue(AppWindowLayout(673, 841).rail)
        assertFalse(AppWindowLayout(673, 841).twoPanes)
        assertTrue(AppWindowLayout(900, 1280).twoPanes)
        assertTrue(AppWindowLayout(1200, 900).threePanes)
    }

    @Test
    fun coverScreenShowsOnlyTheButton() {
        assertTrue(AppWindowLayout(360, 380).tiny)
        assertFalse(AppWindowLayout(360, 380).rail)
    }
}
