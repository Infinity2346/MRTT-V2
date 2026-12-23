package com.mrtt.client

import android.content.Intent
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetAddress

/**
 * VpnService для raw-IP режима (без WireGuard): TUN устанавливается сам и
 * отдаётся напрямую в go_client через [TunFdBridge].
 */
class RawTunVpnService : VpnService() {
    @Volatile
    private var tunFd: ParcelFileDescriptor? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Управляет TunnelManager; сервис — просто держатель VpnService.
        return START_STICKY
    }

    override fun onRevoke() {
        Log.w(TAG, "Raw VPN revoked")
        TunnelManager.onRawTunRevoked()
        stopSelf()
    }

    override fun onDestroy() {
        closeTun()
        instance = null
        super.onDestroy()
    }

    /** Поднимает TUN с параметрами из RAWCONF. */
    suspend fun establish(ip: String, dnsCsv: String, mtu: Int, routing: String): ParcelFileDescriptor {
        diag("establish() start: ip=$ip mtu=$mtu dnsCsv=$dnsCsv")
        diag("Android: SDK=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE} manufacturer=${Build.MANUFACTURER} model=${Build.MODEL}")

        val prepareResult = prepare(this)
        if (prepareResult != null) {
            diag("VpnService.prepare() returned non-null intent — VPN permission NOT granted: $prepareResult", isError = true)
            error("android: missing vpn permission")
        }
        diag("VpnService.prepare() OK — permission already granted")

        val dnsServers = dnsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() && ':' !in it }
            .ifEmpty { listOf("1.1.1.1", "1.0.0.1") }
        diag("DNS servers to add: $dnsServers")
        // allowBypass() НЕ вызывается — намеренно (полный туннель без обхода).
        diag("Builder.allowBypass() НЕ вызывается (полный туннель без обхода)")

        fun createBaseBuilder(verbose: Boolean): Builder {
            val b = Builder()
            runCatching {
                b.setSession("MRTT")
                if (verbose) diag("Builder.setSession OK")
            }.onFailure { diag("Builder.setSession FAILED: $it", isError = true) }
            runCatching {
                b.setMtu(mtu)
                if (verbose) diag("Builder.setMtu($mtu) OK")
            }.onFailure { diag("Builder.setMtu($mtu) FAILED: $it", isError = true) }
            runCatching {
                b.addAddress(ip, 32)
                if (verbose) diag("Builder.addAddress($ip/32) OK")
            }.onFailure { diag("Builder.addAddress($ip/32) FAILED: $it", isError = true) }
            for (dnsServer in dnsServers) {
                runCatching {
                    b.addDnsServer(dnsServer)
                    if (verbose) diag("Builder.addDnsServer($dnsServer) OK")
                }.onFailure { diag("Builder.addDnsServer($dnsServer) FAILED: $it", isError = true) }
            }
            return b
        }

        val previousTun = tunFd
        val pfd: ParcelFileDescriptor
        val appliedSignature: String
        if (routing.isEmpty()) {
            val initialBuilder = createBaseBuilder(verbose = true)
            applyAppFilters(initialBuilder)
            val built = localRoutePlan(dnsServers)
            val routes = built.allowedIps.ifBlank { "0.0.0.0/0" }
            if (built.useExcludeRoutes && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val allExcluded = built.excludedCidrs
                val caps = if (allExcluded.size > BypassRoutes.MAX_EXCLUDE_ROUTES) {
                    listOf(allExcluded.size, 2_048, BypassRoutes.MAX_EXCLUDE_ROUTES, 512, 0)
                        .filter { it <= allExcluded.size }
                        .distinct()
                } else {
                    listOf(allExcluded.size)
                }
                var established: ParcelFileDescriptor? = null
                var lastError: Exception? = null
                for ((attempt, cap) in caps.withIndex()) {
                    val builder = if (attempt == 0) {
                        initialBuilder
                    } else {
                        createBaseBuilder(verbose = false).also(::applyAppFilters)
                    }
                    try {
                        builder.addRoute("0.0.0.0", 0)
                    } catch (e: Exception) {
                        diag("Builder.addRoute(0.0.0.0/0) FAILED: $e", isError = true)
                        throw IllegalStateException("Android не применил основной маршрут VPN", e)
                    }
                    val subset = if (cap >= allExcluded.size) {
                        allExcluded
                    } else {
                        // При аварийном снижении лимита сохраняем сначала /32 (разрешённые домены),
                        // затем крупнейшие подсети geoip.
                        allExcluded.sortedWith(
                            compareBy<Ipv4Cidr> { if (it.prefixLen == 32) 0 else 1 }
                                .thenBy { it.prefixLen }
                                .thenBy { it.network }
                        ).take(cap)
                    }
                    var appliedExcludes = 0
                    var skippedExcludes = 0
                    for (cidr in subset) {
                        val ok = runCatching {
                            val prefix = IpPrefix(InetAddress.getByAddress(cidr.toBytes()), cidr.prefixLen)
                            builder.excludeRoute(prefix)
                        }.isSuccess
                        if (ok) appliedExcludes++ else skippedExcludes++
                    }
                    diag("Applied excludeRoute (cap=$cap): ok=$appliedExcludes skipped=$skippedExcludes")
                    diag("Calling Builder.establish()...")
                    try {
                        val candidate = builder.establish()
                        if (candidate != null) {
                            established = candidate
                            break
                        }
                        diag("Builder.establish() returned NULL (cap=$cap)", isError = true)
                    } catch (e: Exception) {
                        lastError = e
                        diag("Builder.establish() THREW (cap=$cap): ${e.javaClass.simpleName}: ${e.message}", isError = true)
                        if (attempt == caps.lastIndex) throw e
                    }
                }
                pfd = established ?: run {
                    lastError?.let { throw it }
                    diag("Builder.establish() returned NULL — Android denied/failed VPN interface creation", isError = true)
                    error("android: VpnService.Builder.establish() failed")
                }
                appliedSignature = built.routeSignature
            } else {
                val builder = initialBuilder
                for (route in routes.split(',').map(String::trim).filter(String::isNotEmpty)) {
                    val address = route.substringBefore('/')
                    if (address == "::1" || address.startsWith("127.")) continue
                    try {
                        builder.addRoute(address, route.substringAfter('/').toInt())
                    } catch (e: Exception) {
                        diag("Builder.addRoute($route) FAILED: $e", isError = true)
                        throw IllegalStateException("Android не применил маршрут VPN $route", e)
                    }
                }
                diag("Calling Builder.establish()...")
                pfd = try {
                    builder.establish()
                } catch (e: Exception) {
                    diag("Builder.establish() THREW: ${e.javaClass.simpleName}: ${e.message}", isError = true)
                    throw e
                } ?: run {
                    diag("Builder.establish() returned NULL — Android denied/failed VPN interface creation", isError = true)
                    error("android: VpnService.Builder.establish() failed")
                }
                appliedSignature = built.routeSignature
            }
        } else {
            val builder = createBaseBuilder(verbose = true)
            require(routing.length <= 32_768) { "Недопустимый размер App routing" }
            val rule = org.json.JSONObject(java.util.Base64.getDecoder().decode(routing).toString(Charsets.UTF_8))
            val mode = rule.optString("apps_mode")
            require(mode == "" || mode == "only" || mode == "except") { "Некорректный режим App routing" }
            val packages = rule.optJSONArray("packages")
            val selected = if (packages == null) emptySet() else (0 until packages.length()).map { packages.optString(it) }.filter(String::isNotEmpty).toSet()
            val transport = setOf(packageName)
            if (mode == "only") {
                val installed = (selected - transport).filter(::isInstalled)
                check(installed.isNotEmpty()) { "На устройстве нет приложений из списка App routing" }
                installed.forEach { builder.addAllowedApplication(it) }
            } else {
                val excluded = if (mode == "except") transport + selected else transport
                excluded.filter(::isInstalled).forEach { builder.addDisallowedApplication(it) }
            }
            val routes = BypassRoutes.panelAllowedIps(rule, applicationContext) ?: "0.0.0.0/0"
            for (route in routes.split(',').map(String::trim).filter(String::isNotEmpty)) {
                val address = route.substringBefore('/')
                if (address == "::1" || address.startsWith("127.")) continue
                try {
                    builder.addRoute(address, route.substringAfter('/').toInt())
                } catch (e: Exception) {
                    diag("Builder.addRoute($route) FAILED: $e", isError = true)
                    throw IllegalStateException("Android не применил маршрут VPN $route", e)
                }
            }
            diag("Calling Builder.establish()...")
            pfd = try {
                builder.establish()
            } catch (e: Exception) {
                diag("Builder.establish() THREW: ${e.javaClass.simpleName}: ${e.message}", isError = true)
                throw e
            } ?: run {
                diag("Builder.establish() returned NULL — Android denied/failed VPN interface creation", isError = true)
                error("android: VpnService.Builder.establish() failed")
            }
            appliedSignature = routes
        }
        tunFd = pfd
        BypassRoutes.noteAppliedAllowedIps(appliedSignature)
        runCatching { previousTun?.close() }
        diag("Raw TUN established OK: fd=${pfd.fd} ip=$ip mtu=$mtu")
        Log.i(TAG, "Raw TUN established fd=${pfd.fd} ip=$ip mtu=$mtu")
        return pfd
    }

    private fun diag(message: String, isError: Boolean = false) {
        Log.i(TAG, message)
        runCatching { TunnelManager.addRawDiagLog(message, isError) }
    }

    /**
     * Обход/исключения сайтов: читается при подъёме TUN, полностью suspend (отменяемо)
     * и ограничено по времени, чтобы даже большой список доменов не вешал запуск туннеля.
     * На Android 13+ использует нативный excludeRoute вместо дробления всего IPv4.
     */
    private suspend fun localRoutePlan(dnsServers: List<String>): BypassRoutes.BuildResult {
        if (FORCE_FULL_TUNNEL) {
            diag("FORCE_FULL_TUNNEL: игнорирую bypass routes — 0.0.0.0/0")
            return BypassRoutes.BuildResult("0.0.0.0/0", 0, emptyList(), false, allowedCount = 1)
        }
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val store = SettingsStore(applicationContext)
            val routeWhitelist: Boolean
            val addressWhitelist: Boolean
            val addresses: List<String>
            val domains: List<String>
            withContext(Dispatchers.IO) {
                routeWhitelist = store.routeWhitelist.first()
                addressWhitelist = store.addressWhitelist.first()
                addresses = BypassRoutes.parseRules(store.bypassRoutes.first())
                    .filter(BypassRoutes::isAddressRule)
                domains = BypassRoutes.parseRules(
                    if (routeWhitelist) store.domainBypassWhitelist.first()
                    else store.domainBypassBlacklist.first()
                )
            }
            val totalRules = addresses.size + domains.size
            if (totalRules == 0) {
                diag("Bypass rules: (empty)")
                return BypassRoutes.BuildResult("0.0.0.0/0", 0, emptyList(), false, allowedCount = 1)
            }
            val domMode = if (routeWhitelist) "БС" else "ЧС"
            val ipMode = if (addressWhitelist) "БС" else "ЧС"
            diag("Bypass rules: total=$totalRules (domains=${domains.size} $domMode, addresses=${addresses.size} $ipMode)")
            val raw = (addresses + domains).joinToString("\n")
            val result = BypassRoutes.buildAllowedIpsSuspend(
                rawRules = raw,
                context = applicationContext,
                domainWhitelist = routeWhitelist,
                addressWhitelist = addressWhitelist,
                preferExcludeRoutes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                // Служебные адреса Go: DNS для всех сайтов и разбор рекламы в видео.
                protectedIps = dnsServers + "198.18.0.0/15",
                deadlineMs = BypassRoutes.DEFAULT_BUILD_DEADLINE_MS,
            )
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val sampleUnresolved = if (result.unresolved.isEmpty()) "" else
                " sample=${result.unresolved.take(5).joinToString()}"
            diag(
                "BypassRoutes: mode=${if (result.useExcludeRoutes) "excludeRoute" else "allowedIps"} " +
                    "excludes=${result.excludeCount} allowed=${result.allowedCount} " +
                    "unresolved=${result.unresolved.size}$sampleUnresolved " +
                    "truncated=${result.truncated} timedOut=${result.timedOut} elapsed=${elapsedMs}ms"
            )
            if (result.geoErrors.isNotEmpty()) {
                diag("Bypass geoErrors (${result.geoErrors.size}): ${result.geoErrors.take(3).joinToString("; ")}", isError = true)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag("BypassRoutes failed, falling back to 0.0.0.0/0: ${e.message}", isError = true)
            BypassRoutes.BuildResult("0.0.0.0/0", 0, emptyList(), false, allowedCount = 1)
        }
    }

    private fun applyAppFilters(builder: Builder) {
        if (FORCE_FULL_TUNNEL) {
            diag("FORCE_FULL_TUNNEL: игнорирую фильтр приложений — весь трафик через туннель")
            val transport = setOf(packageName)
            for (pkg in transport) {
                if (isInstalled(pkg)) {
                    val r = runCatching { builder.addDisallowedApplication(pkg) }
                    if (r.isFailure) diag("addDisallowedApplication($pkg) FAILED: ${r.exceptionOrNull()}", isError = true)
                }
            }
            return
        }
        // Режимы приложений (VPN + AdBlock / Только VPN / Только AdBlock / Напрямую) определяют,
        // какие приложения входят в туннель, а какие обходят его.
        val plan = runBlocking(Dispatchers.IO) { AppRouting.tunnelPlan(applicationContext) }
        val transport = setOf(packageName)
        diag(
            "App filters: allowed=${plan.allowed} bypass=${plan.disallowed} " +
                "dns=${plan.dnsPolicy} dnsExempt=${plan.dnsExempt} directExit=${plan.directExit} " +
                "transport=$transport"
        )

        val allowed = plan.allowed
        if (allowed != null) {
            // В whitelist-режиме Android не позволяет одновременно задавать и allowed, и disallowed.
            val installed = allowed.filter { it !in transport && isInstalled(it) }
            check(installed.isNotEmpty()) { AppRouting.NO_APPS_SELECTED_MESSAGE }
            installed.forEach { builder.addAllowedApplication(it) }
        } else {
            for (pkg in transport + plan.disallowed) {
                if (isInstalled(pkg)) {
                    val r = runCatching { builder.addDisallowedApplication(pkg) }
                    if (r.isFailure) diag("addDisallowedApplication($pkg) FAILED: ${r.exceptionOrNull()}", isError = true)
                }
            }
        }
    }

    private fun isInstalled(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun closeTun() {
        runCatching { tunFd?.close() }
        tunFd = null
    }

    fun currentTunFd(): ParcelFileDescriptor? = tunFd

    companion object {
        private const val TAG = "RawTunVpnService"

        @Volatile
        var instance: RawTunVpnService? = null
            private set
    }
}
