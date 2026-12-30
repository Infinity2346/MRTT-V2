package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DnsRulesTest {
    private fun load(text: String): DnsRules {
        val file = File.createTempFile("rules", ".txt")
        try {
            file.writeText(text)
            return DnsRules.load(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun exactSuffixAndAllowRules() {
        val rules = load("ads.example.com\n+.Tracker.net\n@@good.tracker.net\n\n  +.tracker.net  \n")
        assertEquals(2, rules.size)
        assertEquals("ads.example.com", rules.explain("ADS.example.com."))
        assertNull(rules.explain("x.ads.example.com"))
        assertNull(rules.explain("example.com"))
        assertEquals("+.tracker.net", rules.explain("tracker.net"))
        assertEquals("+.tracker.net", rules.explain("a.b.tracker.net"))
        assertNull(rules.explain("nottracker.net"))
        assertNull(rules.explain("img.good.tracker.net"))
        assertTrue(rules.isAllowed("good.tracker.net"))
        assertFalse(DnsRules.EMPTY.matches("example.com"))
    }

    @Test
    fun bigListFindsEveryRuleAndNothingElse() {
        val rules = load((0 until 100_000).joinToString("\n") { if (it % 2 == 0) "+.s$it.com" else "e$it.com" })
        assertEquals(100_000, rules.size)
        for (i in 0 until 100_000) {
            val name = if (i % 2 == 0) "www.s$i.com" else "e$i.com"
            assertTrue(name, rules.matches(name))
            assertFalse(rules.matches("free$i.org"))
        }
    }
}
