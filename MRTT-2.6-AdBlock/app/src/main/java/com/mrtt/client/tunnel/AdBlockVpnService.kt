package com.mrtt.client

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Локальный AdBlock без VPN-туннеля: в TUN направляется только виртуальный DNS-адрес,
 * весь остальной трафик идёт напрямую. Запросы из списков блокируются ответом NXDOMAIN,
 * остальные пересылаются системному DNS через защищённый сокет.
 * Одновременно с основным туннелем не работает — Android допускает один VPN.
 */
class AdBlockVpnService : VpnService() {
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var stopping = false

    /**
     * Поколение TUN: смена при перезапуске (новый establish) и в shutdown().
     * Воркер прежнего поколения не гасит новый фильтр в finally — иначе гонка
     * «stop → start» убивала только что поднятый фильтр.
     */
    @Volatile private var generation = 0
    private val stateLock = Any()
    private var worker: Thread? = null
    private val pool = Executors.newFixedThreadPool(8)
    private val upstreamLock = Any()
    private var cachedUpstreams: List<InetAddress> = emptyList()
    private var cachedUpstreamsAtMs: Long = 0L
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (!AdBlock(filesDir).syncAndCheckEnabled()) {
            shutdown()
            return START_NOT_STICKY
        }
        // Повторный start() (смена режимов приложений) пересоздаёт TUN с новым планом:
        // allowed/disallowed применяются только в момент establish().
        startFilter()
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Запущен основной туннель или другой VPN — локальный фильтр уступает
        // и вернётся автоматически после отключения туннеля.
        markResumeAfterTunnel()
        shutdown()
    }

    override fun onDestroy() {
        shutdown()
        pool.shutdownNow()
        super.onDestroy()
    }

    private fun startFilter() {
        if (!AdBlock(filesDir).syncAndCheckEnabled()) {
            shutdown()
            return
        }
        // Android разрешает только один VPN: не поднимаем локальный фильтр поверх
        // работающего (или подключающегося) основного туннеля — он вернётся после отключения.
        if (TunnelManager.running.value || TunnelManager.isConnecting.value) {
            markResumeAfterTunnel()
            shutdown()
            return
        }
        val plan = runCatching { runBlocking(Dispatchers.IO) { AppRouting.localPlan(applicationContext) } }
            .getOrNull()
        if (plan == null) {
            Log.w(TAG, "Не удалось построить план маршрутизации локального AdBlock")
            shutdown()
            return
        }
        val builder = Builder()
            .setSession("MRTT AdBlock")
            .setMtu(MTU)
            .addAddress(CLIENT_IP, 32)
            .addDnsServer(DNS_IP)
            .addRoute(DNS_IP, 32)
            .setBlocking(true)
        val allowed = plan.allowed
        if (allowed != null) {
            val targets = allowed.filter { it != packageName }
            if (targets.isEmpty()) {
                Log.w(TAG, "В белом списке нет приложений с AdBlock — локальный фильтр не запущен")
                shutdown()
                return
            }
            for (pkg in targets) {
                runCatching { builder.addAllowedApplication(pkg) }
            }
        } else {
            for (pkg in plan.disallowed + packageName) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }
        val fd = runCatching { builder.establish() }.getOrNull()
        if (fd == null) {
            if (tun == null) {
                Log.w(TAG, "establish() вернул null — нет разрешения VPN")
                running.value = false
                stopSelf()
            } else {
                // Повторный establish не удался — оставляем работать прежний фильтр.
                Log.w(TAG, "establish() вернул null — оставляю прежний фильтр")
            }
            return
        }
        val (previous, gen) = synchronized(stateLock) {
            val old = tun
            tun = fd
            val nextGeneration = ++generation
            stopping = false
            old to nextGeneration
        }
        invalidateUpstreams()
        blocked.value = 0
        running.value = true
        worker = Thread({ loop(fd, gen) }, "mrtt-adblock-dns").also { it.isDaemon = true; it.start() }
        // Воркер прежнего TUN читает закрытый дескриптор, выходит и не трогает новый
        // фильтр: его поколение уже устарело.
        runCatching { previous?.close() }
    }

    private fun invalidateUpstreams() {
        synchronized(upstreamLock) {
            cachedUpstreams = emptyList()
            cachedUpstreamsAtMs = 0L
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveUpstreams(): List<InetAddress> {
        val now = SystemClock.elapsedRealtime()
        synchronized(upstreamLock) {
            if (cachedUpstreams.isNotEmpty() && now - cachedUpstreamsAtMs < UPSTREAM_CACHE_MS) {
                return cachedUpstreams
            }
        }
        val result = LinkedHashSet<InetAddress>()
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val networks = buildList {
                cm.activeNetwork?.let { add(it) }
                cm.allNetworks.forEach { if (it !in this) add(it) }
            }
            for (network in networks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                cm.getLinkProperties(network)?.dnsServers.orEmpty().forEach { addr ->
                    if (addr.address.size == 4 &&
                        !addr.address.contentEquals(DNS_BYTES) &&
                        !addr.isLoopbackAddress
                    ) {
                        result.add(addr)
                    }
                }
            }
        }
        result.addAll(FALLBACK_DNS)
        val list = result.take(4)
        synchronized(upstreamLock) {
            cachedUpstreams = list
            cachedUpstreamsAtMs = now
        }
        return list
    }

    private fun loop(fd: ParcelFileDescriptor, loopGeneration: Int) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val adBlock = AdBlock(filesDir)
        val activeFile = adBlock.active
        var rules = DnsRules.EMPTY
        var stamp = -1L
        val buf = ByteArray(32_767)
        try {
            while (!stopping) {
                val n = input.read(buf)
                if (n <= 0) continue
                val exists = activeFile.isFile
                val modified = if (exists) activeFile.lastModified() xor activeFile.length() else 0L
                if (modified != stamp) {
                    if (!exists && !adBlock.syncAndCheckEnabled()) {
                        shutdown()
                        break
                    }
                    rules = if (exists) DnsRules.load(activeFile) else DnsRules.EMPTY
                    stamp = modified
                }
                val query = parseQuery(buf, n) ?: continue
                val domain = questionDomain(query.dns)
                val blockedByRules = domain != null && rules.matches(domain)
                if (domain != null) {
                    SmartAiEngine.observeLiveDomain(applicationContext, domain, blockedByRules)
                }
                if (blockedByRules) {
                    blocked.value = blocked.value + 1
                    val reply = nxdomain(query.dns)
                    synchronized(output) { output.write(buildPacket(query, reply)) }
                } else if (!stopping) {
                    runCatching { pool.execute { forward(query, output) } }
                }
            }
        } catch (e: Exception) {
            // Воркер устаревшего поколения молча выходит: новый фильтр он не трогает.
            if (!stopping && loopGeneration == generation) Log.w(TAG, "DNS loop stopped: $e")
        } finally {
            if (!stopping) shutdown(loopGeneration)
        }
    }

    private fun forward(query: Query, output: FileOutputStream) {
        val upstreams = resolveUpstreams()
        for (upstream in upstreams) {
            if (stopping) return
            val delivered = runCatching {
                val data = udpExchange(upstream.hostAddress ?: return@runCatching false, 53, query.dns)
                    ?: return@runCatching false
                writeReply(query, data, output)
                true
            }.getOrDefault(false)
            if (delivered) return
            invalidateUpstreams()
        }
    }

    private fun udpExchange(host: String, port: Int, dns: ByteArray): ByteArray? {
        val reply = DatagramSocket().use { socket ->
            if (!protect(socket)) return null
            socket.soTimeout = UPSTREAM_TIMEOUT_MS
            socket.connect(InetAddress.getByName(host), port)
            socket.send(DatagramPacket(dns, dns.size))
            val response = ByteArray(4096)
            val packet = DatagramPacket(response, response.size)
            while (!stopping) {
                socket.receive(packet)
                if (packet.length >= 12 && response[0] == dns[0] && response[1] == dns[1]) {
                    return@use response.copyOf(packet.length)
                }
            }
            null
        } ?: return null
        if ((reply[2].toInt() and 0x02) != 0 && isValidDnsResponse(dns, reply)) {
            return runCatching { streamExchange(host, port, dns) }.getOrNull() ?: reply
        }
        return reply
    }

    private fun streamExchange(host: String, port: Int, dns: ByteArray): ByteArray? {
        val raw = Socket()
        try {
            if (!protect(raw)) {
                raw.close()
                return null
            }
            raw.soTimeout = UPSTREAM_TIMEOUT_MS
            raw.connect(InetSocketAddress(host, port), UPSTREAM_TIMEOUT_MS)
            raw.use { s ->
                val out = DataOutputStream(s.getOutputStream())
                out.writeShort(dns.size)
                out.write(dns)
                out.flush()
                val input = DataInputStream(s.getInputStream())
                val len = input.readUnsignedShort()
                if (len < 12) return null
                val data = ByteArray(len)
                input.readFully(data)
                return data
            }
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
    }

    private fun isValidDnsResponse(query: ByteArray, resp: ByteArray): Boolean {
        if (resp.size < 12 || query.size < 12) return false
        if (resp[0] != query[0] || resp[1] != query[1]) return false
        if ((resp[2].toInt() and 0x80) == 0) return false
        val rcode = resp[3].toInt() and 0x0f
        return rcode != 2 && rcode != 5
    }

    private fun writeReply(query: Query, raw: ByteArray, output: FileOutputStream) {
        if (stopping || raw.size < 12) return
        val maxPayload = MTU - 28
        val data = if (raw.size <= maxPayload) {
            raw
        } else {
            val qEnd = questionEnd(query.dns).coerceAtMost(maxPayload)
            val truncated = ByteArray(qEnd.coerceAtLeast(12))
            System.arraycopy(raw, 0, truncated, 0, 12)
            truncated[2] = (truncated[2].toInt() or 0x02).toByte() // TC: ответ усечён
            if (truncated.size > 12) {
                truncated[4] = 0; truncated[5] = 1
                System.arraycopy(query.dns, 12, truncated, 12, truncated.size - 12)
            } else {
                truncated[4] = 0; truncated[5] = 0
            }
            for (i in 6..11) truncated[i] = 0
            truncated
        }
        synchronized(output) { output.write(buildPacket(query, data)) }
    }

    private fun skipDnsName(msg: ByteArray, start: Int): Int {
        var off = start
        repeat(128) {
            if (off >= msg.size) return -1
            val b = msg[off].toInt() and 0xff
            if (b == 0) return off + 1
            if ((b and 0xc0) == 0xc0) return if (off + 1 < msg.size) off + 2 else -1
            if ((b and 0xc0) != 0) return -1
            off += 1 + b
        }
        return -1
    }

    private class Query(val src: ByteArray, val srcPort: Int, val dns: ByteArray)

    private fun parseQuery(p: ByteArray, n: Int): Query? {
        if (n < 28 || (p[0].toInt() shr 4) != 4 || p[9].toInt() != 17) return null
        val ihl = (p[0].toInt() and 0x0f) * 4
        if (ihl < 20 || n < ihl + 8 + 12) return null
        val dst = p.copyOfRange(16, 20)
        if (!dst.contentEquals(DNS_BYTES)) return null
        val dstPort = ((p[ihl + 2].toInt() and 0xff) shl 8) or (p[ihl + 3].toInt() and 0xff)
        if (dstPort != 53) return null
        val srcPort = ((p[ihl].toInt() and 0xff) shl 8) or (p[ihl + 1].toInt() and 0xff)
        return Query(p.copyOfRange(12, 16), srcPort, p.copyOfRange(ihl + 8, n))
    }

    /** Имя из первого вопроса DNS; null — запрос нестандартный, его просто пересылаем. */
    private fun questionDomain(dns: ByteArray): String? {
        if (dns.size < 17 || ((dns[4].toInt() and 0xff) shl 8 or (dns[5].toInt() and 0xff)) < 1) return null
        var pos = 12
        val sb = StringBuilder()
        while (pos < dns.size) {
            val len = dns[pos].toInt() and 0xff
            pos++
            if (len == 0) return sb.toString().takeIf { it.isNotEmpty() }
            if (len > 63 || pos + len > dns.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(dns, pos, len, Charsets.US_ASCII))
            pos += len
        }
        return null
    }

    private fun questionEnd(dns: ByteArray): Int {
        var pos = 12
        while (pos < dns.size && dns[pos].toInt() != 0) {
            val len = dns[pos].toInt() and 0xff
            if (len > 63) return 12
            pos += len + 1
        }
        val end = pos + 5 // нулевая метка + QTYPE + QCLASS
        return if (pos < dns.size && end <= dns.size) end else 12
    }

    private fun nxdomain(dns: ByteArray): ByteArray = rcodeReply(dns, 3)

    private fun rcodeReply(dns: ByteArray, rcode: Int): ByteArray {
        val end = questionEnd(dns)
        val reply = dns.copyOf(end)
        reply[2] = (0x80 or (dns[2].toInt() and 0x01)).toByte() // QR, RD из запроса
        reply[3] = (0x80 or (rcode and 0x0f)).toByte() // RA + RCODE
        reply[4] = 0; reply[5] = if (end > 12) 1 else 0 // QDCOUNT
        for (i in 6..11) reply[i] = 0
        return reply
    }

    private fun buildPacket(query: Query, dns: ByteArray): ByteArray {
        val total = 28 + dns.size
        val out = ByteArray(total)
        out[0] = 0x45
        out[2] = (total shr 8).toByte(); out[3] = total.toByte()
        out[6] = 0x40 // DF
        out[8] = 64
        out[9] = 17
        DNS_BYTES.copyInto(out, 12)
        query.src.copyInto(out, 16)
        var sum = 0
        for (i in 0 until 20 step 2) sum += ((out[i].toInt() and 0xff) shl 8) or (out[i + 1].toInt() and 0xff)
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum shr 16)
        val checksum = sum.inv() and 0xffff
        out[10] = (checksum shr 8).toByte(); out[11] = checksum.toByte()
        out[20] = 0; out[21] = 53
        out[22] = (query.srcPort shr 8).toByte(); out[23] = query.srcPort.toByte()
        val udp = 8 + dns.size
        out[24] = (udp shr 8).toByte(); out[25] = udp.toByte()
        dns.copyInto(out, 28)
        return out
    }

    private fun shutdown(expectedGeneration: Int? = null) {
        synchronized(stateLock) {
            // Воркер устаревшего поколения не гасит уже перезапущенный фильтр.
            if (expectedGeneration != null && expectedGeneration != generation) return
            generation++
            stopping = true
            running.value = false
            runCatching { tun?.close() }
            tun = null
        }
        runCatching { stopSelf() }
    }

    companion object {
        private const val TAG = "AdBlockVpn"
        const val ACTION_STOP = "com.mrtt.client.ADBLOCK_STOP"
        private const val CLIENT_IP = "10.111.222.1"
        private const val DNS_IP = "10.111.222.2"
        private val DNS_BYTES = byteArrayOf(10, 111, 222.toByte(), 2)
        private val FALLBACK_DNS = listOf(
            InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
            InetAddress.getByAddress(byteArrayOf(1, 0, 0, 1)),
        )
        private const val UPSTREAM_CACHE_MS = 3_000L
        private const val UPSTREAM_TIMEOUT_MS = 2_500
        private const val MTU = 1500

        val running = MutableStateFlow(false)
        val blocked = MutableStateFlow(0L)

        @Volatile
        private var resumeAfterTunnel = false

        /**
         * Запомнить, что локальный фильтр нужно вернуть после остановки VPN-туннеля:
         * срабатывает при уступке основному туннелю (onRevoke) и когда режим «Только AdBlock»
         * выбрают, пока туннель поднят (Android разрешает только один VPN).
         */
        fun markResumeAfterTunnel() {
            resumeAfterTunnel = true
        }

        /** Возвращает и сбрасывает флаг возобновления локального фильтра после туннеля. */
        fun consumeResumeAfterTunnel(): Boolean {
            val value = resumeAfterTunnel
            resumeAfterTunnel = false
            return value
        }

        /** Intent разрешения VPN или null, если оно уже выдано. */
        fun permissionIntent(context: Context): Intent? = prepare(context)

        fun start(context: Context) {
            context.startService(Intent(context, AdBlockVpnService::class.java))
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            val base = Intent(app, AdBlockVpnService::class.java)
            if (running.value) {
                runCatching { app.startService(Intent(base).setAction(ACTION_STOP)) }
                    .onFailure { runCatching { app.stopService(base) } }
            } else {
                runCatching { app.stopService(base) }
            }
        }
    }
}
