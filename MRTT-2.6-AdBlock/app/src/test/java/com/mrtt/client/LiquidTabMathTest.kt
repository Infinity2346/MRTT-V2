package com.mrtt.client

import com.mrtt.client.ui.liquidRubberBandOffset
import com.mrtt.client.ui.liquidTabIndexAtX
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidTabMathTest {

    @Test
    fun ltrMapsSevenTabsAndClampsEdges() {
        val total = 708f
        val pad = 4f
        assertEquals(0, liquidTabIndexAtX(-50f, total, pad, 7, isLtr = true))
        assertEquals(0, liquidTabIndexAtX(0f, total, pad, 7, isLtr = true))
        assertEquals(0, liquidTabIndexAtX(54f, total, pad, 7, isLtr = true))
        assertEquals(1, liquidTabIndexAtX(105f, total, pad, 7, isLtr = true))
        assertEquals(3, liquidTabIndexAtX(354f, total, pad, 7, isLtr = true))
        assertEquals(6, liquidTabIndexAtX(690f, total, pad, 7, isLtr = true))
        assertEquals(6, liquidTabIndexAtX(999f, total, pad, 7, isLtr = true))
    }

    @Test
    fun rtlMirrorsSixAndSevenTabs() {
        val total = 608f
        val pad = 4f
        assertEquals(0, liquidTabIndexAtX(600f, total, pad, 6, isLtr = false))
        assertEquals(0, liquidTabIndexAtX(550f, total, pad, 6, isLtr = false))
        assertEquals(2, liquidTabIndexAtX(350f, total, pad, 6, isLtr = false))
        assertEquals(5, liquidTabIndexAtX(20f, total, pad, 6, isLtr = false))
        assertEquals(5, liquidTabIndexAtX(-40f, total, pad, 6, isLtr = false))
    }

    @Test
    fun zeroWidthAndSingleTabReturnZero() {
        assertEquals(0, liquidTabIndexAtX(100f, 0f, 4f, 7, isLtr = true))
        assertEquals(0, liquidTabIndexAtX(100f, 6f, 4f, 7, isLtr = true))
        assertEquals(0, liquidTabIndexAtX(100f, 500f, 4f, 1, isLtr = true))
        assertEquals(0, liquidTabIndexAtX(100f, 500f, 4f, 0, isLtr = true))
    }

    @Test
    fun rubberBandOffsetIsSymmetricAndBounded() {
        assertEquals(0f, liquidRubberBandOffset(0f, 400f, 12f), 1e-4f)
        assertEquals(0f, liquidRubberBandOffset(100f, 0f, 12f), 1e-4f)
        val pos = liquidRubberBandOffset(100f, 400f, 12f)
        val neg = liquidRubberBandOffset(-100f, 400f, 12f)
        assertTrue(pos > 0f && pos < 12f)
        assertEquals(-pos, neg, 1e-4f)
        assertEquals(12f, liquidRubberBandOffset(1000f, 400f, 12f), 1e-4f)
        assertEquals(-12f, liquidRubberBandOffset(-1000f, 400f, 12f), 1e-4f)
    }
}
