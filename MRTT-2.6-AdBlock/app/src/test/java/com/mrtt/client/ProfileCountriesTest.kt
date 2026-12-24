package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileCountriesTest {
    @Test
    fun onlyRealCountriesAreAccepted() {
        assertEquals("NL", countryCode(" nl "))
        assertEquals("", countryCode("ZZ"))
        assertEquals("", countryCode("Undefined"))
        assertEquals("", countryCode(""))
    }

    @Test
    fun linkCarriesEntryAndExit() {
        assertEquals(listOf("RU", "NL"), linkCountries("""{"cc":"ru","xcc":"nl"}"""))
        assertEquals(listOf("NL"), linkCountries("""{"cc":"NL","xcc":"NL"}"""))
        assertEquals(emptyList<String>(), linkCountries("""{"id":"x"}"""))
        assertEquals(emptyList<String>(), linkCountries(""))
        assertEquals("NL", linkExitCountry("""{"cc":"RU","xcc":"NL"}"""))
        assertEquals("", linkExitCountry("""{"cc":"RU"}"""))
    }
}
