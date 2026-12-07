package com.mrtt.client

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsProfileNameTest {
    @Test
    fun `known server dns profiles have stable display names`() {
        assertEquals("Yandex DNS", dnsProfileName("77.88.8.8,77.88.8.1"))
        assertEquals("Cloudflare DNS", dnsProfileName("1.1.1.1,1.0.0.1"))
        assertEquals("Google DNS", dnsProfileName("8.8.8.8,8.8.4.4"))
        assertEquals("Quad9 DNS", dnsProfileName("9.9.9.9,149.112.112.112"))
        assertEquals("Control D DNS", dnsProfileName("76.76.2.0,76.76.10.0"))
        assertEquals("DNS.SB", dnsProfileName("185.222.222.222,45.11.45.11"))
        assertEquals("Xbox DNS", dnsProfileName("111.88.96.54,111.88.96.55"))
        assertEquals("Xbox DNS", dnsProfileName("111.88.96.50,111.88.96.51"))
        assertEquals("Geohide DNS", dnsProfileName("193.233.112.67,193.233.112.88"))
        assertEquals("Geohide DNS", dnsProfileName("95.182.120.241,37.230.192.51"))
        assertEquals("BI.ZONE DNS", dnsProfileName("195.208.6.1,195.208.7.1"))
        assertEquals("НСДИ DNS", dnsProfileName("195.208.4.1,195.208.5.1"))
    }

    @Test
    fun `unknown dns pair remains explicitly custom`() {
        assertEquals("Пользовательский DNS", dnsProfileName("203.0.113.1,203.0.113.2"))
    }
}
