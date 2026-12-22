package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class GeoDatTest {
    @Test
    fun distinguishesMissingAndOversizedCategories() {
        val db = byteArrayOf(10, 14, 10, 2, 82, 85, 18, 8, 10, 4, 10, 8, 0, 0, 16, 16)
        assertEquals(null, GeoDat.entries(db, GeoKind.IP, "absent", 1))
        val failure = runCatching { GeoDat.entries(db, GeoKind.IP, "ru", 0) }.exceptionOrNull()
        assertEquals("Категория ru содержит больше 0 записей", failure?.message)
    }

    @Test
    fun readsIpv4CategoryAndNetwork() {
        val db = byteArrayOf(10, 14, 10, 2, 82, 85, 18, 8, 10, 4, 10, 8, 0, 0, 16, 16)
        assertEquals(setOf("ru"), GeoDat.tags(db))
        assertEquals(listOf("10.8.0.0/16"), GeoDat.entries(db, GeoKind.IP, "ru", 10))
    }

    @Test
    fun distinguishesDomainSuffixAndExact() {
        val host = "example.org".toByteArray()
        val entry = byteArrayOf(8, 2, 18, host.size.toByte()) + host
        val list = byteArrayOf(10, 2, 82, 85, 18, entry.size.toByte()) + entry
        val db = byteArrayOf(10, list.size.toByte()) + list
        assertEquals(listOf("*.example.org"), GeoDat.entries(db, GeoKind.SITE, "ru", 10))
    }

    @Test
    fun geoDatTruncateCapsWithoutThrowing() {
        val cidr1 = byteArrayOf(18, 8, 10, 4, 10, 8, 0, 0, 16, 16)
        val cidr2 = byteArrayOf(18, 8, 10, 4, 77, 88, 0, 0, 16, 16)
        val body = byteArrayOf(10, 2, 82, 85) + cidr1 + cidr2
        val db = byteArrayOf(10, body.size.toByte()) + body
        assertEquals(listOf("10.8.0.0/16"), GeoDat.entries(db, GeoKind.IP, "ru", 1, truncate = true))
        assertEquals(listOf("10.8.0.0/16", "77.88.0.0/16"), GeoDat.entries(db, GeoKind.IP, "ru", 10, truncate = true))
        assertEquals(emptyList<String>(), GeoDat.entries(db, GeoKind.IP, "ru", 0, truncate = true))
    }

    @Test
    fun geoListParsesMetaCubeXIpAndSiteLists() {
        assertEquals("ru", GeoList.deriveTag("/MetaCubeX/meta-rules-dat/meta/geo/geoip/ru.list"))
        assertEquals("category-ru", GeoList.deriveTag("/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ru.list"))

        val ipLines = sequenceOf(
            "# comment",
            "",
            "77.88.32.0/19",
            "87.240.128.0/18 # inline",
            "77.88.55.242",
            "IP-CIDR,109.207.0.0/20,no-resolve",
            "IP-CIDR6,2a02:6b8::/32,no-resolve",
            "2a02:6b8::/32",
            "999.0.0.1/24",
            "77.88.32.0/19",
        )
        assertEquals(
            listOf("77.88.32.0/19", "87.240.128.0/18", "77.88.55.242/32", "109.207.0.0/20"),
            GeoList.entries(ipLines, GeoKind.IP, "ru", 10),
        )
        val over = runCatching { GeoList.entries(ipLines, GeoKind.IP, "ru", 1) }.exceptionOrNull()
        assertEquals("Категория ru содержит больше 1 записей", over?.message)
        assertEquals(
            listOf("77.88.32.0/19", "87.240.128.0/18"),
            GeoList.entries(ipLines, GeoKind.IP, "ru", 2, truncate = true),
        )

        val siteLines = sequenceOf(
            "# MetaCubeX category-ru",
            "+.ru",
            "+.vk.com",
            ".yandex.ru",
            "*.ozon.ru",
            "bilet.nspk.ru",
            "DOMAIN-SUFFIX,sberbank.ru",
            "DOMAIN,online.sberbank.ru",
            "domain:gosuslugi.ru",
            "full:esia.gosuslugi.ru",
            "DOMAIN-KEYWORD,ignore-me",
            "regexp:^foo$",
            "bilet.nspk.ru",
        )
        assertEquals(
            listOf(
                "*.ru",
                "*.vk.com",
                "*.yandex.ru",
                "*.ozon.ru",
                "bilet.nspk.ru",
                "*.sberbank.ru",
                "online.sberbank.ru",
                "*.gosuslugi.ru",
                "esia.gosuslugi.ru",
            ),
            GeoList.entries(siteLines, GeoKind.SITE, "category-ru", 50),
        )
    }
}
