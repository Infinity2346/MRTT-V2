package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

class HolidayTest {
    private fun day(text: String) = LocalDate.parse(text)

    @Test
    fun easterAndMaslenitsaAreCalculated() {
        assertEquals(day("2027-05-02"), orthodoxEaster(2027))
        assertEquals(day("2028-04-16"), orthodoxEaster(2028))
        assertEquals(day("2029-04-08"), orthodoxEaster(2029))
        assertEquals(Holiday.MASLENITSA, Holiday.at(day("2027-03-14")))
        assertNull(Holiday.at(day("2027-03-15")))
        assertEquals(Holiday.MASLENITSA, Holiday.at(day("2028-02-21")))
        assertEquals(Holiday.MASLENITSA, Holiday.at(day("2028-02-27")))
    }

    @Test
    fun coincidingHolidaysFollowThePlan() {
        assertEquals(Holiday.MARCH8, Holiday.at(day("2027-03-08")))
        assertEquals(Holiday.MASLENITSA, Holiday.at(day("2027-03-09")))
        assertEquals(Holiday.BIRTHDAY, Holiday.at(day("2027-03-08"), birthday = "03-08"))
        assertEquals(Holiday.MASLENITSA, Holiday.at(day("2027-03-08"), off = setOf("march8")))
        assertEquals(Holiday.BIRTHDAY, Holiday.at(day("2027-02-28"), birthday = "02-29"))
        assertNull(Holiday.at(day("2027-07-20"), birthday = "wrong"))
    }

    @Test
    fun newYearCrossesTheYear() {
        assertNull(Holiday.at(day("2026-12-19")))
        assertEquals(Holiday.NEW_YEAR, Holiday.at(day("2026-12-31")))
        assertEquals(Holiday.NEW_YEAR, Holiday.at(day("2027-01-06")))
        assertEquals(Holiday.CHRISTMAS, Holiday.at(day("2027-01-07")))
        assertNull(Holiday.at(day("2027-01-08")))
        assertEquals(10, newYearCountdown(LocalDateTime.parse("2026-12-31T23:59:50")))
        assertEquals(1, newYearCountdown(LocalDateTime.parse("2026-12-31T23:59:59")))
        assertNull(newYearCountdown(LocalDateTime.parse("2027-01-01T00:00:00")))
    }

    @Test
    fun midnightIsLocal() {
        val now = ZonedDateTime.of(2026, 12, 31, 23, 0, 0, 0, ZoneId.of("Asia/Vladivostok"))
        assertEquals(3_600_000L, millisToMidnight(now))
        assertEquals(3_600_000L, millisToMidnight(now.withZoneSameLocal(ZoneId.of("Europe/Amsterdam"))))
    }

    @Test
    fun everyHolidayHasItsOwnIcon() {
        assertEquals(16, Holiday.entries.size)
        assertEquals(16, Holiday.entries.map { it.alias }.toSet().size)
        assertEquals(16, Holiday.entries.map { it.id }.toSet().size)
    }
}
