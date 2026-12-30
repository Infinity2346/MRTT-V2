package com.mrtt.client

import com.mrtt.client.ui.sortedPhones
import com.mrtt.client.ui.transportAfterSelection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhoneIdentityTest {
    private fun official(model: String, device: String) =
        File("src/main/assets/device_names.tsv").useLines { findPhoneName(it, model, device) }

    @Test
    fun exactPhoneNames() {
        assertEquals("OnePlus 13R", phoneName("OnePlus", "CPH2645", "", official("CPH2645", "OP5D3BL1")))
        assertEquals("Samsung Galaxy S24 Ultra", phoneName("Samsung", "SM-S928B", "", official("SM-S928B", "e3q")))
        assertEquals("Google Pixel 9", phoneName("Google", "Pixel 9", "", official("Pixel 9", "tokay")))
        assertEquals("realme 11 Pro", phoneName("realme", "RMX3771", "realme 11 Pro", official("RMX3771", "RE58B8L1")))
        assertEquals("Acme X1", phoneName("Acme", "X1", "", ""))
    }

    @Test
    fun ambiguousModelKeepsItsCode() {
        val lines = listOf("A1\tdev1\tFoo\tFoo One", "A1\tdev2\tBar\tBar One", "A12\tdev3\tBar\tBar Two")
        assertEquals("Bar One", findPhoneName(lines.asSequence(), "A1", "dev2"))
        assertEquals("", findPhoneName(lines.asSequence(), "A1", "other"))
        assertEquals("Bar Two", findPhoneName(lines.asSequence(), "a12", "other"))
    }

    @Test
    fun brandsAreRecognised() {
        assertEquals("OnePlus", phoneBrand("OnePlus", "OnePlus"))
        assertEquals("Redmi", phoneBrand("Redmi", "Xiaomi"))
        assertEquals("POCO", phoneBrand("POCO", "Xiaomi"))
        assertEquals("Samsung", phoneBrand("docomo", "samsung"))
        assertEquals("LG", phoneBrand("lge", "LGE"))
        assertEquals("TECNO", phoneBrand("TECNO", "TECNO MOBILE LIMITED"))
        assertEquals("Doogee", phoneBrand("doogee", "doogee"))
        assertEquals("Acme", phoneBrand("generic", "Acme"))
        for (brand in listOf("samsung", "Xiaomi", "HUAWEI", "HONOR", "realme", "vivo", "motorola", "Nothing", "Infinix", "itel", "ZTE")) {
            assertNotNull(brand, phoneBrandStyle(brand))
        }
        assertNull(phoneBrandStyle("Doogee"))
        assertEquals("Blackview", phoneBrandMark("Blackview"))
        assertEquals("Cherry", phoneBrandMark("Cherry Mobile"))
        assertTrue(phoneBrandMark("General Mobile Corp").length <= 9)
    }

    @Test
    fun serverDevicesHaveNames() {
        val entry = AdminApiClient.parsePassword(JSONObject("""{"password":"p","device_ids":["raw:a","raw:b","raw:c"],
            "devices":[{"id":"raw:a","last_seen":5},{"id":"raw:b","name":"OnePlus 13R","brand":"OnePlus","model":"CPH2645","online":true}]}"""))
        val phones = sortedPhones(entry.devices)
        assertEquals(listOf("raw:b", "raw:a", "raw:c"), phones.map { it.id })
        assertEquals("OnePlus 13R", phones.first().name)
        assertEquals(3, AdminApiClient.parsePassword(JSONObject("""{"device_ids":["1","2","3"]}""")).devices.size)
    }

    @Test
    fun transportFollowsSelectedAccounts() {
        assertEquals("both", transportAfterSelection("vk", setOf("vk"), setOf("vk", "max")))
        assertEquals("all", transportAfterSelection("both", setOf("vk", "max"), setOf("vk", "max", "ok")))
        assertEquals("ok", transportAfterSelection("all", setOf("vk", "max", "ok"), setOf("ok")))
        assertEquals("max", transportAfterSelection("max", setOf("vk", "max"), setOf("vk", "max", "ok")))
        assertEquals("vk", transportAfterSelection("max", setOf("vk", "max"), setOf("vk")))
        assertEquals("ok", transportAfterSelection("vk", emptySet(), setOf("ok")))
        assertEquals("vk", transportAfterSelection("vk", setOf("vk"), emptySet()))
    }
}
