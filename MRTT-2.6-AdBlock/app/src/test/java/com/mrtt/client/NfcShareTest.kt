package com.mrtt.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NfcShareTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private val ok = bytes(0x90, 0)

    @Test
    fun smallestFittingTagIsSuggested() {
        assertEquals("NTAG213", NfcShare.smallestTag(137))
        assertEquals("NTAG215", NfcShare.smallestTag(138))
        assertEquals("NTAG216", NfcShare.smallestTag(850))
        assertNull(NfcShare.smallestTag(851))
    }

    @Test
    fun phoneAnswersLikeAType4Tag() {
        val message = ByteArray(700) { (it * 7).toByte() }
        val tag = Type4Tag(message)
        assertArrayEquals(Type4Tag.NOT_FOUND, tag.answer(bytes(0, 0xB0, 0, 0, 2)))
        assertArrayEquals(ok, tag.answer(bytes(0, 0xA4, 4, 0, 7, 0xD2, 0x76, 0, 0, 0x85, 1, 1, 0)))
        assertArrayEquals(ok, tag.answer(bytes(0, 0xA4, 0, 0x0C, 2, 0xE1, 3)))
        val about = tag.answer(bytes(0, 0xB0, 0, 0, 15))
        assertEquals(17, about.size)
        assertEquals(15, about[1].toInt())
        assertArrayEquals(ok, tag.answer(bytes(0, 0xA4, 0, 0x0C, 2, 0xE1, 4)))
        val head = tag.answer(bytes(0, 0xB0, 0, 0, 2))
        val size = ((head[0].toInt() and 0xFF) shl 8) or (head[1].toInt() and 0xFF)
        assertEquals(message.size, size)
        var got = ByteArray(0)
        while (got.size < size) {
            val offset = got.size + 2
            val part = tag.answer(bytes(0, 0xB0, offset shr 8, offset and 0xFF, minOf(200, size - got.size)))
            got += part.copyOf(part.size - 2)
        }
        assertArrayEquals(message, got)
    }
}
