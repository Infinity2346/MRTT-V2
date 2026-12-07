package com.mrtt.client.settings

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object RuleListUpdater {
    private val ADBLOCK_URLS = listOf(
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ads-and-telemetry.list",
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ru@ads.list",
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ru@telemetry.list",
    )

    private val RU_DOMAIN_URLS = listOf(
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ru.list",
        "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/tld-ru.list",
    )

    fun adblockFile(context: Context): File = File(context.filesDir, "adblock_domains.txt")
    fun ruDomainsFile(context: Context): File = File(context.filesDir, "ru_domains.txt")

    data class UpdateResult(
        val adblockCount: Int,
        val ruDomainsCount: Int,
    )

    suspend fun updateAll(context: Context): Result<UpdateResult> = withContext(Dispatchers.IO) {
        runCatching {
            val adDomains = linkedSetOf<String>()
            for (url in ADBLOCK_URLS) {
                fetchLines(url).forEach { adDomains.add(it) }
            }
            // Extra YouTube & video ad/telemetry domains
            adDomains.addAll(
                listOf(
                    "adservice.google.com",
                    "pagead2.googlesyndication.com",
                    "doubleclick.net",
                    "+.doubleclick.net",
                    "googleads.g.doubleclick.net",
                    "ads.youtube.com",
                    "s0.2mdn.net",
                    "static.doubleclick.net",
                    "ad.doubleclick.net",
                )
            )
            adblockFile(context).writeText(adDomains.joinToString("\n"))

            val ruDomains = linkedSetOf<String>()
            for (url in RU_DOMAIN_URLS) {
                fetchLines(url).forEach { ruDomains.add(it) }
            }
            ruDomainsFile(context).writeText(ruDomains.joinToString("\n"))

            UpdateResult(adDomains.size, ruDomains.size)
        }
    }

    private fun fetchLines(urlStr: String): List<String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            requestMethod = "GET"
        }
        return try {
            if (conn.responseCode !in 200..299) {
                error("HTTP ${conn.responseCode} for $urlStr")
            }
            conn.inputStream.bufferedReader().useLines { seq ->
                seq.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
            }
        } finally {
            conn.disconnect()
        }
    }
}
