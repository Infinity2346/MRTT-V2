package com.mrtt.client

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * A-резолв для обхода VPN.
 *
 * Особенности производительности:
 * - один общий [OkHttpClient] с HTTP/2-мультиплексированием и пулом соединений;
 * - кэш доступности и однократный параллельный probe для UDP и DoH (без гонки);
 * - circuit breaker на серию ошибок одного сервера;
 * - для массового резолва (десятки/сотни доменов) используется [stopOnFirstAnswer],
 *   чтобы не дублировать запрос по 3–4 серверам подряд.
 */
object AppDnsResolver {
    private const val TAG = "AppDnsResolver"
    private const val DNS_PORT = 53
    private val dnsMessageType = "application/dns-message".toMediaType()
    private val ipv4LiteralRegex = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

    private const val PROBE_HOST = "ya.ru"
    private const val UDP_PROBE_TIMEOUT_MS = 500
    private const val DOH_PROBE_TIMEOUT_MS = 1_100
    private const val REACHABILITY_TTL_MS = 60_000L
    private const val UNREACHABLE_TTL_MS = 30_000L
    private const val FAILURE_TRIP_THRESHOLD = 3

    private val sharedDohClient: OkHttpClient by lazy {
        val dispatcher = Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 32
        }
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .build()
    }

    private data class ReachabilityEntry(val checkedAtMs: Long, val reachable: Boolean)

    private val reachabilityCache = ConcurrentHashMap<String, ReachabilityEntry>()
    private val probeLocks = ConcurrentHashMap<String, Any>()
    private val consecutiveFailures = ConcurrentHashMap<String, AtomicInteger>()

    /** Резервные публичные UDP DNS (проверяются, только если основной не ответил или нужен второй). */
    private val fallbackUdpServers = listOf("77.88.8.8", "1.1.1.1", "8.8.8.8")

    private sealed class DnsOutcome {
        data class Answered(val cidrs: Set<Ipv4Cidr>) : DnsOutcome()
        data object Failed : DnsOutcome()
    }

    internal data class LookupOutcome(
        val cidrs: Set<Ipv4Cidr>,
        val authoritative: Boolean,
    )

    internal data class PreparedResolvers(
        val dohEndpoints: List<String>,
        val udpServers: List<String>,
    ) {
        val isEmpty: Boolean get() = dohEndpoints.isEmpty() && udpServers.isEmpty()
    }

    private fun safeLogW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun safeLogD(msg: String) {
        runCatching { Log.d(TAG, msg) }
    }

    private fun isIpv4Literal(host: String): Boolean {
        if (!ipv4LiteralRegex.matches(host)) return false
        return host.split('.').all { it.toIntOrNull() in 0..255 }
    }

    private fun cachedReachability(key: String, now: Long): Boolean? {
        val entry = reachabilityCache[key] ?: return null
        val ttl = if (entry.reachable) REACHABILITY_TTL_MS else UNREACHABLE_TTL_MS
        return if (now - entry.checkedAtMs < ttl) entry.reachable else null
    }

    private fun recordSuccess(key: String) {
        consecutiveFailures.remove(key)
        reachabilityCache[key] = ReachabilityEntry(System.currentTimeMillis(), true)
    }

    private fun recordFailure(key: String) {
        val count = consecutiveFailures.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
        if (count >= FAILURE_TRIP_THRESHOLD) {
            reachabilityCache[key] = ReachabilityEntry(System.currentTimeMillis(), false)
        }
    }

    private fun isMarkedUnreachable(key: String): Boolean =
        cachedReachability(key, System.currentTimeMillis()) == false

    private fun probeUdpReachable(serverIp: String): Boolean {
        val key = "udp:$serverIp"
        val now = System.currentTimeMillis()
        cachedReachability(key, now)?.let { return it }

        val lock = probeLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            cachedReachability(key, System.currentTimeMillis())?.let { return it }
            val outcome = runCatching { queryUdpA(serverIp, PROBE_HOST, UDP_PROBE_TIMEOUT_MS) }
                .getOrDefault(DnsOutcome.Failed)
            val reachable = outcome is DnsOutcome.Answered
            reachabilityCache[key] = ReachabilityEntry(System.currentTimeMillis(), reachable)
            if (reachable) consecutiveFailures.remove(key)
            return reachable
        }
    }

    private fun probeDohReachable(endpoint: String): Boolean {
        val key = "doh:$endpoint"
        val now = System.currentTimeMillis()
        cachedReachability(key, now)?.let { return it }

        val lock = probeLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            cachedReachability(key, System.currentTimeMillis())?.let { return it }
            val outcome = runCatching { queryDohA(endpoint, PROBE_HOST, DOH_PROBE_TIMEOUT_MS) }
                .getOrDefault(DnsOutcome.Failed)
            val reachable = outcome is DnsOutcome.Answered
            reachabilityCache[key] = ReachabilityEntry(System.currentTimeMillis(), reachable)
            if (reachable) consecutiveFailures.remove(key)
            return reachable
        }
    }

    private fun candidateResolvers(
        goDnsArg: String,
        operatorDns: List<String>,
    ): Pair<List<String>, List<String>> {
        val display = SettingsStore.goDnsDisplayFromArg(goDnsArg)
        val isDoh = SettingsStore.isDohGoDnsPreset(display.preset) ||
            goDnsArg.trim().startsWith("doh:", ignoreCase = true)

        val doh = if (isDoh) dohEndpoints(display.preset, display.servers).distinct() else emptyList()
        val udp = linkedSetOf<String>()
        if (!isDoh) {
            if (display.preset == "operator") {
                operatorDns.map(String::trim).filter(::isIpv4Literal).forEach(udp::add)
            } else {
                display.servers.map(String::trim).filter(::isIpv4Literal).forEach(udp::add)
            }
            if (udp.isEmpty()) {
                SettingsStore.goDnsDisplay("yandex").servers
                    .map(String::trim).filter(::isIpv4Literal).forEach(udp::add)
            }
        } else {
            operatorDns.map(String::trim).filter(::isIpv4Literal).forEach(udp::add)
        }
        fallbackUdpServers.forEach(udp::add)
        return doh to udp.toList()
    }

    /**
     * Однократно и параллельно проверяет кандидаты DNS перед массовым резолвом.
     * Живые возвращаются в исходном порядке приоритета; если все пробы не успели,
     * оставляем первые кандидаты, чтобы не потерять сеть при кратковременном пробуждении.
     */
    internal suspend fun prepareBypassResolvers(
        goDnsArg: String,
        operatorDns: List<String> = emptyList(),
        probeBudgetMs: Long = 1_400L,
    ): PreparedResolvers = withContext(Dispatchers.IO) {
        val (dohCandidates, udpCandidates) = candidateResolvers(goDnsArg, operatorDns)
        val liveDoh = ConcurrentHashMap<String, Boolean>()
        val liveUdp = ConcurrentHashMap<String, Boolean>()

        withTimeoutOrNull(probeBudgetMs.coerceAtLeast(300L)) {
            coroutineScope {
                val jobs = buildList {
                    for (ep in dohCandidates) {
                        add(async { liveDoh[ep] = probeDohReachable(ep) })
                    }
                    for (ip in udpCandidates) {
                        add(async { liveUdp[ip] = probeUdpReachable(ip) })
                    }
                }
                jobs.awaitAll()
            }
        }

        val reachableDoh = dohCandidates.filter { liveDoh[it] == true }
        val reachableUdp = udpCandidates.filter { liveUdp[it] == true }
        if (reachableDoh.isEmpty() && reachableUdp.isEmpty()) {
            PreparedResolvers(
                dohEndpoints = dohCandidates.take(1),
                udpServers = udpCandidates.take(2),
            )
        } else {
            PreparedResolvers(reachableDoh, reachableUdp)
        }
    }

    fun lookupAForBypass(
        goDnsArg: String,
        hostname: String,
        timeoutMs: Int = 1_500,
    ): Set<Ipv4Cidr> = lookupAForBypassDetailed(
        goDnsArg = goDnsArg,
        hostname = hostname,
        timeoutMs = timeoutMs,
        operatorDns = emptyList(),
        prepared = null,
        stopOnFirstAnswer = false,
    ).cidrs

    internal fun lookupAForBypassDetailed(
        goDnsArg: String,
        hostname: String,
        timeoutMs: Int = 1_200,
        operatorDns: List<String> = emptyList(),
        prepared: PreparedResolvers? = null,
        stopOnFirstAnswer: Boolean = false,
    ): LookupOutcome {
        val host = hostname.trim().trimEnd('.').lowercase()
        if (host.isEmpty()) return LookupOutcome(emptySet(), authoritative = true)

        val (dohList, udpList) = if (prepared != null) {
            prepared.dohEndpoints to prepared.udpServers
        } else {
            val (d, u) = candidateResolvers(goDnsArg, operatorDns)
            d.filter { probeDohReachable(it) }.ifEmpty { d.take(1) } to
                u.filter { probeUdpReachable(it) }.ifEmpty { u.take(1) }
        }

        val out = linkedSetOf<Ipv4Cidr>()
        var answers = 0
        val targetAnswers = if (stopOnFirstAnswer) 1 else 2

        for (endpoint in dohList) {
            if (answers >= targetAnswers) break
            val key = "doh:$endpoint"
            if (isMarkedUnreachable(key)) continue
            when (val res = runCatching { queryDohA(endpoint, host, timeoutMs) }.getOrDefault(DnsOutcome.Failed)) {
                is DnsOutcome.Answered -> {
                    recordSuccess(key)
                    out.addAll(res.cidrs)
                    answers++
                }
                DnsOutcome.Failed -> {
                    recordFailure(key)
                    safeLogW("DoH $endpoint failed for $host")
                }
            }
        }

        for (server in udpList) {
            if (answers >= targetAnswers) break
            val key = "udp:$server"
            if (isMarkedUnreachable(key)) continue
            when (val res = runCatching { queryUdpA(server, host, timeoutMs) }.getOrDefault(DnsOutcome.Failed)) {
                is DnsOutcome.Answered -> {
                    recordSuccess(key)
                    out.addAll(res.cidrs)
                    answers++
                }
                DnsOutcome.Failed -> {
                    recordFailure(key)
                    safeLogW("UDP DNS $server failed for $host")
                }
            }
        }

        if (out.isNotEmpty()) {
            safeLogD("bypass $host → ${out.joinToString { it.toString() }}")
        }
        return LookupOutcome(out, authoritative = answers > 0)
    }

    private fun dohEndpoints(presetId: String, servers: List<String>): List<String> {
        return when (presetId) {
            "doh-cloudflare" -> listOf(
                "https://1.1.1.1/dns-query",
                "https://cloudflare-dns.com/dns-query",
            )
            "doh-google" -> listOf(
                "https://8.8.8.8/dns-query",
                "https://dns.google/dns-query",
            )
            "doh-yandex" -> listOf(
                "https://77.88.8.8/dns-query",
                "https://common.dot.dns.yandex.net/dns-query",
            )
            "doh-custom" -> servers.map(::resolveDohEndpoint).filter { it.isNotBlank() }
            else -> {
                val preset = SettingsStore.dnsPresetById(presetId)
                val urls = preset?.addresses?.takeIf { preset.isDoh }.orEmpty()
                    .map(::resolveDohEndpoint)
                    .filter { it.isNotBlank() }
                urls.ifEmpty {
                    listOf(
                        "https://77.88.8.8/dns-query",
                        "https://common.dot.dns.yandex.net/dns-query",
                    )
                }
            }
        }
    }

    private fun resolveDohEndpoint(target: String): String {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("https://", ignoreCase = true)) trimmed
        else "https://$trimmed/dns-query"
    }

    private fun queryUdpA(serverIp: String, hostname: String, timeoutMs: Int): DnsOutcome {
        val txId = Random.nextInt(0, 0x10000)
        val query = buildDnsQuery(txId, hostname)
        val timeout = timeoutMs.coerceIn(200, 8_000)
        DatagramSocket().use { socket ->
            socket.soTimeout = timeout
            val addr = InetAddress.getByName(serverIp)
            socket.send(DatagramPacket(query, query.size, addr, DNS_PORT))
            val buf = ByteArray(2048)
            val response = DatagramPacket(buf, buf.size)
            socket.receive(response)
            return parseDnsARecords(response.data, response.length, txId)
        }
    }

    private fun queryDohA(endpoint: String, hostname: String, timeoutMs: Int): DnsOutcome {
        val txId = Random.nextInt(0, 0x10000)
        val query = buildDnsQuery(txId, hostname)
        val timeout = timeoutMs.coerceIn(200, 8_000).toLong()
        val client = sharedDohClient.newBuilder()
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS)
            .callTimeout(timeout + 150L, TimeUnit.MILLISECONDS)
            .build()

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .addHeader("Accept", "application/dns-message")
            .post(query.toRequestBody(dnsMessageType))
        dohHostHeader(endpoint)?.let { requestBuilder.header("Host", it) }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return DnsOutcome.Failed
            val data = response.body?.bytes() ?: return DnsOutcome.Failed
            return parseDnsARecords(data, data.size, txId)
        }
    }

    private fun dohHostHeader(endpoint: String): String? {
        val host = try {
            URL(endpoint).host
        } catch (_: Exception) {
            return null
        }
        if (!ipv4LiteralRegex.matches(host)) return null
        return when (host) {
            "1.1.1.1", "1.0.0.1" -> "cloudflare-dns.com"
            "8.8.8.8", "8.8.4.4" -> "dns.google"
            "77.88.8.8", "77.88.8.1" -> "common.dot.dns.yandex.net"
            "9.9.9.9", "149.112.112.112" -> "dns.quad9.net"
            "94.140.14.14", "94.140.15.15" -> "dns.adguard-dns.com"
            "185.222.222.222", "45.11.45.11" -> "doh.dns.sb"
            "223.5.5.5", "223.6.6.6" -> "dns.alidns.com"
            else -> null
        }
    }

    private fun buildDnsQuery(txId: Int, hostname: String): ByteArray {
        val labels = hostname.trimEnd('.').split('.')
        val qnameSize = labels.sumOf { 1 + it.length } + 1
        val packet = ByteArray(12 + qnameSize + 4)
        packet[0] = ((txId shr 8) and 0xff).toByte()
        packet[1] = (txId and 0xff).toByte()
        packet[2] = 0x01 // RD
        packet[3] = 0x00
        packet[4] = 0x00
        packet[5] = 0x01 // QDCOUNT=1

        var offset = 12
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            packet[offset++] = bytes.size.toByte()
            System.arraycopy(bytes, 0, packet, offset, bytes.size)
            offset += bytes.size
        }
        packet[offset++] = 0x00
        packet[offset++] = 0x00 // QTYPE A
        packet[offset++] = 0x01
        packet[offset++] = 0x00 // QCLASS IN
        packet[offset] = 0x01
        return packet
    }

    /** Разбор DNS-ответа: только A (type=1). NOERROR/NXDOMAIN — валидный ответ сервера. */
    private fun parseDnsARecords(data: ByteArray, length: Int, txId: Int): DnsOutcome {
        if (length < 12) return DnsOutcome.Failed
        val respId = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
        if (respId != txId) return DnsOutcome.Failed

        val flags = ((data[2].toInt() and 0xff) shl 8) or (data[3].toInt() and 0xff)
        if ((flags and 0x8000) == 0) return DnsOutcome.Failed
        val rcode = flags and 0x000F
        if (rcode == 3) return DnsOutcome.Answered(emptySet()) // NXDOMAIN
        if (rcode != 0) return DnsOutcome.Failed

        val qdCount = ((data[4].toInt() and 0xff) shl 8) or (data[5].toInt() and 0xff)
        val anCount = ((data[6].toInt() and 0xff) shl 8) or (data[7].toInt() and 0xff)

        var offset = 12
        repeat(qdCount) {
            offset = skipName(data, length, offset) ?: return DnsOutcome.Failed
            offset += 4 // QTYPE + QCLASS
            if (offset > length) return DnsOutcome.Failed
        }

        val out = linkedSetOf<Ipv4Cidr>()
        repeat(anCount) {
            offset = skipName(data, length, offset) ?: return DnsOutcome.Answered(out)
            if (offset + 10 > length) return DnsOutcome.Answered(out)
            val type = ((data[offset].toInt() and 0xff) shl 8) or (data[offset + 1].toInt() and 0xff)
            val rdLength = ((data[offset + 8].toInt() and 0xff) shl 8) or (data[offset + 9].toInt() and 0xff)
            offset += 10
            if (offset + rdLength > length) return DnsOutcome.Answered(out)
            if (type == 1 && rdLength == 4) {
                val bytes = byteArrayOf(
                    data[offset],
                    data[offset + 1],
                    data[offset + 2],
                    data[offset + 3],
                )
                out.add(Ipv4Cidr.fromAddress(bytes))
            }
            offset += rdLength
        }
        return DnsOutcome.Answered(out)
    }

    private fun skipName(data: ByteArray, length: Int, start: Int): Int? {
        var offset = start
        var jumped = false
        var guard = 0
        while (guard++ < 128) {
            if (offset >= length) return null
            val label = data[offset].toInt() and 0xff
            when {
                label == 0 -> return if (jumped) start + 2 else offset + 1
                (label and 0xC0) == 0xC0 -> {
                    if (offset + 1 >= length) return null
                    return if (jumped) start + 2 else offset + 2
                }
                else -> {
                    offset += 1 + label
                    if (offset > length) return null
                }
            }
        }
        return null
    }
}
