package com.mrtt.client

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Правила обхода VPN: IP / CIDR / wildcard IP / домены / geoip / geosite.
 *
 * Гарантии безопасности и скорости:
 * - На Android 13+ (API 33+) в режиме ЧС используется `0.0.0.0/0` + нативный
 *   [android.net.VpnService.Builder.excludeRoute], без дробления всего IPv4.
 * - На Android 9–12 (API 28–32) вычисляется точное дополнение [complementCidrs],
 *   и при превышении лимита [MAX_COMPLEMENT_ROUTES] урезается **список исключений**
 *   (бинарным поиском), а не хвост `AllowedIPs` — верхняя часть IPv4 (YouTube,
 *   Telegram и др.) никогда не выпадает из туннеля.
 * - DNS-резолв ограничен по параллелизму ([MAX_PARALLEL_DNS_RULES]), объёму
 *   ([MAX_DNS_RULES_PER_BUILD]) и жёсткому дедлайну ([DEFAULT_BUILD_DEADLINE_MS]),
 *   кэшируется в памяти и на диске, полностью отменяем и никогда не вешает старт TUN.
 */
object BypassRoutes {
    private const val TAG = "BypassRoutes"

    /** Макс. число правил при сохранении/импорте (см. BypassRulesCapacityTest). */
    const val MAX_RULES = 100_000

    /** Макс. число исключённых префиксов при нативном excludeRoute (Android 13+). */
    internal const val MAX_EXCLUDE_ROUTES = 1_024

    /** Макс. число CIDR в AllowedIPs при вычитании на Android 9–12 (безопасно для Binder/netd). */
    internal const val MAX_COMPLEMENT_ROUTES = 1_024

    /** Сколько некэшированных доменов максимум резолвить за один старт TUN. */
    internal const val MAX_DNS_RULES_PER_BUILD = 600

    /** Ограничиваем параллелизм ниже 64, чтобы не забивать весь Dispatchers.IO приложения. */
    private const val MAX_PARALLEL_DNS_RULES = 24

    /** Жёсткий дедлайн резолва при подъёме TUN, чтобы туннель никогда не зависал. */
    internal const val DEFAULT_BUILD_DEADLINE_MS = 6_000L

    /** Бюджет DNS-ответов на Android 9–12, где complementCidrs вмещает ~100–140 /32 в 1024 CIDR. */
    private const val COMPLEMENT_HOLE_DNS_BUDGET = 200

    private const val DISK_CACHE_FILE = "bypass_dns_cache_v1.tsv"
    private const val RESOLVE_TTL_MS = 15 * 60 * 1000L
    private const val NEGATIVE_RESOLVE_TTL_MS = 60 * 1000L
    private const val DISK_RESOLVE_TTL_MS = 60 * 60 * 1000L
    private const val MAX_CACHED_RESOLUTIONS = 20_000
    private const val MAX_DISK_CACHED_RESOLUTIONS = 2_000

    private val DOMAIN_LABEL_REGEX = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")

    private val LOOPBACK_CIDR = mustCidr("127.0.0.0/8")

    private val BOGON_OR_PRIVATE_CIDRS: List<Ipv4Cidr> = listOf(
        mustCidr("0.0.0.0/8"),
        mustCidr("10.0.0.0/8"),
        mustCidr("100.64.0.0/10"),
        LOOPBACK_CIDR,
        mustCidr("169.254.0.0/16"),
        mustCidr("172.16.0.0/12"),
        mustCidr("192.168.0.0/16"),
        mustCidr("224.0.0.0/4"),
        mustCidr("240.0.0.0/4"),
    )

    /**
     * Диапазоны, которые доменный ЧС не имеет права выкидывать из туннеля
     * (публичный DNS туннеля, официальные DC Telegram и основные сети Google/YouTube).
     */
    private val PROTECTED_DOMAIN_BYPASS_CIDRS: List<Ipv4Cidr> = listOf(
        // Публичный DNS (Cloudflare / Google)
        mustCidr("1.1.1.1/32"),
        mustCidr("1.0.0.1/32"),
        mustCidr("8.8.8.8/32"),
        mustCidr("8.8.4.4/32"),
        // Telegram IPv4 DC
        mustCidr("91.105.192.0/23"),
        mustCidr("91.108.4.0/22"),
        mustCidr("91.108.8.0/22"),
        mustCidr("91.108.12.0/22"),
        mustCidr("91.108.16.0/22"),
        mustCidr("91.108.20.0/22"),
        mustCidr("91.108.56.0/22"),
        mustCidr("95.161.64.0/20"),
        mustCidr("149.154.160.0/20"),
        mustCidr("185.76.151.0/24"),
        // Google / YouTube core IPv4
        mustCidr("64.233.160.0/19"),
        mustCidr("74.125.0.0/16"),
        mustCidr("108.177.0.0/17"),
        mustCidr("142.250.0.0/15"),
        mustCidr("172.217.0.0/16"),
        mustCidr("173.194.0.0/16"),
        mustCidr("209.85.128.0/17"),
        mustCidr("216.58.192.0/19"),
    )

    private fun mustCidr(raw: String): Ipv4Cidr = requireNotNull(parseCidr(raw))

    private data class CacheEntry(
        val timestampMs: Long,
        val expiresAtMs: Long,
        val cidrs: Set<Ipv4Cidr>,
        val negative: Boolean = false,
    )

    private val resolveCache = ConcurrentHashMap<String, CacheEntry>()
    private val diskCacheLock = Any()
    @Volatile
    private var diskCacheLoaded = false

    /** Как часто переспрашивать DNS доменов, пока VPN поднят. */
    const val AUTO_REFRESH_INTERVAL_MS = 20 * 60 * 1000L

    @Volatile
    private var lastAppliedAllowedIps: String? = null
    private var autoRefreshJob: Job? = null

    data class BuildResult(
        val allowedIps: String,
        val excludeCount: Int,
        val unresolved: List<String>,
        val truncated: Boolean,
        /** Краткие строки «host → ip, ip» для подсказки в UI. */
        val resolvedPreview: List<String> = emptyList(),
        val geoErrors: List<String> = emptyList(),
        /** Префиксы для VpnService.Builder.excludeRoute() на Android 13+. */
        val excludedCidrs: List<Ipv4Cidr> = emptyList(),
        val useExcludeRoutes: Boolean = false,
        val allowedCount: Int = 1,
        val timedOut: Boolean = false,
    ) {
        val routeSignature: String
            get() = if (useExcludeRoutes) {
                "exclude:" + excludedCidrs.joinToString(",") { it.toString() }
            } else {
                allowedIps
            }
    }

    internal data class RoutePlan(
        val allowed: List<Ipv4Cidr>,
        val excluded: List<Ipv4Cidr>,
        val useExcludeRoutes: Boolean,
        val appliedExcludes: Int,
        val truncated: Boolean,
    )

    private data class RuleResult(
        val rule: String,
        val cidrs: List<Ipv4Cidr>?,
        val isDomain: Boolean,
        val geoError: String? = null,
    )

    private fun safeLogD(msg: String) {
        runCatching { Log.d(TAG, msg) }
    }

    private fun safeLogI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    /** Домены YouTube не должны попадать в список обхода из RU/других каталогов. */
    fun isYouTubeRule(rule: String): Boolean {
        val host = normalizeRuleInput(rule)
            .removePrefix("+.").removePrefix("*.").removePrefix(".")
            .lowercase(Locale.US).trimEnd('.')
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "youtu.be" || host.endsWith(".youtu.be") ||
            host == "youtube.googleapis.com" || host.endsWith(".youtube.googleapis.com") ||
            host == "youtubei.googleapis.com" || host.endsWith(".youtubei.googleapis.com") ||
            host == "googlevideo.com" || host.endsWith(".googlevideo.com") ||
            host == "ytimg.com" || host.endsWith(".ytimg.com") ||
            host == "ggpht.com" || host.endsWith(".ggpht.com")
    }

    /** Домены Telegram не должны попадать в доменный ЧС (мимо VPN). */
    fun isTelegramRule(rule: String): Boolean {
        val host = normalizeRuleInput(rule)
            .removePrefix("+.").removePrefix("*.").removePrefix(".")
            .lowercase(Locale.US).trimEnd('.')
        return host == "telegram.org" || host.endsWith(".telegram.org") ||
            host == "t.me" || host.endsWith(".t.me") ||
            host == "telegram.me" || host.endsWith(".telegram.me") ||
            host == "tdesktop.com" || host.endsWith(".tdesktop.com") ||
            host == "telegra.ph" || host.endsWith(".telegra.ph") ||
            host == "telesco.pe" || host.endsWith(".telesco.pe") ||
            host == "tx.me" || host.endsWith(".tx.me") ||
            host == "tg.dev" || host.endsWith(".tg.dev")
    }

    internal fun isBogonOrPrivate(cidr: Ipv4Cidr): Boolean =
        BOGON_OR_PRIVATE_CIDRS.any { it.overlaps(cidr) }

    internal fun isProtectedDomainBypassCidr(
        cidr: Ipv4Cidr,
        extraProtected: Collection<Ipv4Cidr> = emptyList(),
    ): Boolean {
        if (cidr.prefixLen == 0) return true
        if (isBogonOrPrivate(cidr)) return true
        if (PROTECTED_DOMAIN_BYPASS_CIDRS.any { it.overlaps(cidr) }) return true
        if (extraProtected.any { it.overlaps(cidr) }) return true
        return false
    }

    internal fun filterDomainHoles(
        cidrs: Collection<Ipv4Cidr>,
        extraProtected: Collection<Ipv4Cidr> = emptyList(),
    ): List<Ipv4Cidr> = cidrs.filterNot { isProtectedDomainBypassCidr(it, extraProtected) }

    fun parseRules(raw: String): List<String> {
        return raw.lineSequence()
            .map { it.substringBefore('#').trim() }
            .map { normalizeRuleInput(it) }
            .filter { it.isNotEmpty() && !isYouTubeRule(it) }
            .distinct()
            .toList()
    }

    /** Обрезает список до [MAX_RULES] (сохранение / импорт). */
    fun limitRules(rules: List<String>): List<String> = rules.take(MAX_RULES)

    /** https://whoer.net/ru → whoer.net */
    fun normalizeRuleInput(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
            s = runCatching {
                android.net.Uri.parse(s).host?.trim().orEmpty()
            }.getOrDefault("")
            if (s.isEmpty()) return raw.trim()
        } else if ('/' in s && parseCidr(s) == null) {
            s = s.substringBefore('/').trim()
        }
        return s.trim().trimEnd('.')
    }

    fun hasDomainRules(raw: String): Boolean {
        return parseRules(raw).any { GeoDatabases.kindOf(it) == GeoKind.SITE || domainLookupHosts(it) != null }
    }

    fun noteAppliedAllowedIps(allowedIps: String) {
        lastAppliedAllowedIps = allowedIps
    }

    fun clearResolveCache() {
        resolveCache.clear()
        diskCacheLoaded = false
    }

    fun clearResolveCache(context: Context) {
        clearResolveCache()
        runCatching { File(context.applicationContext.cacheDir, DISK_CACHE_FILE).delete() }
    }

    /**
     * Пока VPN активен — раз в [AUTO_REFRESH_INTERVAL_MS] заново резолвит домены
     * (если в настройках включён автоперерезолв).
     */
    fun startAutoRefresh(
        scope: CoroutineScope,
        appContext: Context,
        onIpsChanged: suspend () -> Unit,
    ) {
        stopAutoRefresh()
        val app = appContext.applicationContext
        autoRefreshJob = scope.launch(Dispatchers.IO) {
            val store = SettingsStore(app)
            if (!store.bypassAutoRefresh.first()) {
                safeLogD("auto-refresh skipped (disabled in settings)")
                return@launch
            }
            safeLogD("auto-refresh started every ${AUTO_REFRESH_INTERVAL_MS / 1000}s")
            while (isActive) {
                delay(AUTO_REFRESH_INTERVAL_MS)
                try {
                    if (!store.bypassAutoRefresh.first()) {
                        safeLogD("auto-refresh stopped (disabled in settings)")
                        break
                    }
                    val routeWhitelist = store.routeWhitelist.first()
                    val addressWhitelist = store.addressWhitelist.first()
                    val addresses = parseRules(store.bypassRoutes.first()).filter(::isAddressRule)
                    val domains = parseRules(
                        if (routeWhitelist) store.domainBypassWhitelist.first()
                        else store.domainBypassBlacklist.first()
                    )
                    val raw = (addresses + domains).distinct().joinToString("\n")
                    if (!hasDomainRules(raw)) continue
                    val result = buildAllowedIpsSuspend(
                        rawRules = raw,
                        context = app,
                        domainWhitelist = routeWhitelist,
                        addressWhitelist = addressWhitelist,
                        preferExcludeRoutes = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU,
                        deadlineMs = 15_000L,
                    )
                    val previous = lastAppliedAllowedIps
                    if (previous != null && result.routeSignature == previous) {
                        safeLogD("auto-refresh: IPs unchanged (${result.excludeCount} excludes)")
                        continue
                    }
                    safeLogI("auto-refresh: IPs changed (excludes=${result.excludeCount}), reloading tunnel")
                    onIpsChanged()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    safeLogW("auto-refresh failed: ${e.message}")
                }
            }
        }
    }

    fun stopAutoRefresh() {
        autoRefreshJob?.cancel()
        autoRefreshJob = null
    }

    fun buildAllowedIps(
        rawRules: String,
        context: Context,
        domainWhitelist: Boolean = false,
        addressWhitelist: Boolean = false,
        domainWhitelistRaw: String? = null,
        preferExcludeRoutes: Boolean = false,
        protectedIps: Collection<String> = emptyList(),
        deadlineMs: Long = DEFAULT_BUILD_DEADLINE_MS,
    ): BuildResult = runBlocking(Dispatchers.IO) {
        buildAllowedIpsSuspend(
            rawRules = rawRules,
            context = context,
            domainWhitelist = domainWhitelist,
            addressWhitelist = addressWhitelist,
            domainWhitelistRaw = domainWhitelistRaw,
            preferExcludeRoutes = preferExcludeRoutes,
            protectedIps = protectedIps,
            deadlineMs = deadlineMs,
        )
    }

    suspend fun buildAllowedIpsSuspend(
        rawRules: String,
        context: Context,
        domainWhitelist: Boolean = false,
        addressWhitelist: Boolean = false,
        domainWhitelistRaw: String? = null,
        preferExcludeRoutes: Boolean = false,
        protectedIps: Collection<String> = emptyList(),
        deadlineMs: Long = DEFAULT_BUILD_DEADLINE_MS,
    ): BuildResult = withContext(Dispatchers.IO) {
        val rules = limitRules(parseRules(rawRules))
        if (rules.isEmpty()) {
            return@withContext BuildResult("0.0.0.0/0", 0, emptyList(), false, allowedCount = 1)
        }

        val explicitDomainWhitelist = domainWhitelistRaw
            ?.let { parseRules(it).mapTo(hashSetOf()) { r -> r.lowercase(Locale.US) } }
        val app = context.applicationContext
        val cacheDir = runCatching { app.cacheDir }.getOrNull()
        if (cacheDir != null) loadDiskCache(cacheDir)

        val goDnsArg = SettingsStore(app).resolveGoDnsArg()
        val operatorDns = runCatching { NetworkDns.current(app) }.getOrDefault(emptyList())
        val protectedCidrs = protectedIps.mapNotNull(::parseCidr)

        val effectiveDeadlineMs = deadlineMs.coerceAtLeast(800L)
        val deadlineAt = System.currentTimeMillis() + effectiveDeadlineMs
        val results = ConcurrentHashMap<Int, RuleResult>()
        val collectedCidrs = AtomicInteger(0)
        val newCacheWrites = AtomicInteger(0)
        var truncated = false
        var timedOut = false

        val isBlacklistOnly = !domainWhitelist && !addressWhitelist && explicitDomainWhitelist.isNullOrEmpty()
        val cidrBudget = if (isBlacklistOnly && !preferExcludeRoutes) {
            COMPLEMENT_HOLE_DNS_BUDGET
        } else {
            MAX_EXCLUDE_ROUTES
        }

        data class PendingDomain(val index: Int, val rule: String, val hosts: List<String>)

        val uncachedDomains = ArrayList<PendingDomain>()
        val now = System.currentTimeMillis()

        // 1. Мгновенно обрабатываем статические IP/CIDR/wildcard, geoip и свежий DNS-кэш.
        for ((index, rule) in rules.withIndex()) {
            val kind = GeoDatabases.kindOf(rule)
            if (kind == GeoKind.IP) {
                try {
                    val entries = GeoDatabases(app).entries(rule, MAX_EXCLUDE_ROUTES)
                    val cidrs = entries.mapNotNull(::parseCidr)
                    results[index] = RuleResult(rule, cidrs.ifEmpty { null }, isDomain = false)
                    collectedCidrs.addAndGet(cidrs.size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    results[index] = RuleResult(rule, null, false, "$rule — ${e.message ?: "Ошибка чтения геобазы"}")
                }
                continue
            }
            if (kind == GeoKind.SITE) {
                try {
                    val entries = GeoDatabases(app).entries(rule, 64)
                    val hosts = entries.flatMap { domainLookupHosts(it).orEmpty() }.distinct()
                    if (hosts.isNotEmpty()) {
                        uncachedDomains.add(PendingDomain(index, rule, hosts))
                    } else {
                        results[index] = RuleResult(rule, null, isDomain = true)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    results[index] = RuleResult(rule, null, false, "$rule — ${e.message ?: "Ошибка чтения геобазы"}")
                }
                continue
            }

            val parsed = parseRule(rule)
            if (parsed != null) {
                results[index] = RuleResult(rule, parsed, isDomain = false)
                collectedCidrs.addAndGet(parsed.size)
                continue
            }

            val hosts = domainLookupHosts(rule)
            if (hosts == null) {
                results[index] = RuleResult(rule, null, isDomain = false)
                continue
            }

            // В режиме ЧС не резолвим и не исключаем Telegram (защита от случайных записей).
            val targetsBlacklist = when {
                explicitDomainWhitelist != null -> rule.lowercase(Locale.US) !in explicitDomainWhitelist
                else -> !domainWhitelist
            }
            if (targetsBlacklist && isTelegramRule(rule)) {
                results[index] = RuleResult(rule, emptyList(), isDomain = true)
                continue
            }

            val cached = lookupFreshCache(goDnsArg, hosts, now)
            if (cached != null) {
                results[index] = RuleResult(rule, cached.toList().ifEmpty { null }, isDomain = true)
                collectedCidrs.addAndGet(cached.size)
            } else {
                uncachedDomains.add(PendingDomain(index, rule, hosts))
            }
        }

        // 2. Резолвим только некэшированные домены — с однократной проверкой DNS,
        //    ограниченным параллелизмом, ранней остановкой по бюджету и жёстким дедлайном.
        if (uncachedDomains.isNotEmpty() && collectedCidrs.get() < cidrBudget) {
            val toResolve = if (uncachedDomains.size > MAX_DNS_RULES_PER_BUILD) {
                truncated = true
                uncachedDomains.subList(0, MAX_DNS_RULES_PER_BUILD)
            } else {
                uncachedDomains
            }
            val bulkMode = toResolve.size > 20
            val perQueryMaxMs = if (bulkMode) 900L else 1_400L
            val probeBudgetMs = (deadlineAt - System.currentTimeMillis()).coerceIn(300L, 1_400L)
            val prepared = AppDnsResolver.prepareBypassResolvers(
                goDnsArg = goDnsArg,
                operatorDns = operatorDns,
                probeBudgetMs = probeBudgetMs,
            )

            val remainingForResolve = (deadlineAt - System.currentTimeMillis()).coerceAtLeast(300L)
            val completed = withTimeoutOrNull(remainingForResolve) {
                coroutineScope {
                    val semaphore = Semaphore(MAX_PARALLEL_DNS_RULES)
                    for (item in toResolve) {
                        if (collectedCidrs.get() >= cidrBudget || System.currentTimeMillis() >= deadlineAt) {
                            truncated = true
                            break
                        }
                        launch {
                            semaphore.withPermit {
                                val leftMs = deadlineAt - System.currentTimeMillis()
                                if (leftMs <= 120L || collectedCidrs.get() >= cidrBudget) {
                                    return@withPermit
                                }
                                val queryTimeout = leftMs.coerceIn(200L, perQueryMaxMs).toInt()
                                val resolved = resolveHosts(
                                    goDnsArg = goDnsArg,
                                    hosts = item.hosts,
                                    prepared = prepared,
                                    stopOnFirstAnswer = bulkMode,
                                    timeoutMs = queryTimeout,
                                    operatorDns = operatorDns,
                                    newCacheWrites = newCacheWrites,
                                )
                                if (resolved.isNotEmpty()) {
                                    collectedCidrs.addAndGet(resolved.size)
                                    results[item.index] = RuleResult(item.rule, resolved.toList(), isDomain = true)
                                } else {
                                    results[item.index] = RuleResult(item.rule, null, isDomain = true)
                                }
                            }
                        }
                    }
                }
                true
            }
            if (completed == null) {
                timedOut = true
                truncated = true
            } else if (results.size < rules.size) {
                truncated = true
            }
        } else if (uncachedDomains.isNotEmpty()) {
            truncated = true
        }

        if (cacheDir != null && newCacheWrites.get() > 0) {
            saveDiskCache(cacheDir)
        }

        // 3. Собираем отверстия/принудительные сети в исходном порядке приоритета.
        val domainHoles = linkedSetOf<Ipv4Cidr>()
        val addressHoles = linkedSetOf<Ipv4Cidr>()
        val domainForced = linkedSetOf<Ipv4Cidr>()
        val addressForced = linkedSetOf<Ipv4Cidr>()
        val unresolved = mutableListOf<String>()
        val resolvedPreview = mutableListOf<String>()
        val geoErrors = mutableListOf<String>()

        for (index in rules.indices) {
            val r = results[index] ?: continue
            if (r.geoError != null) {
                geoErrors.add(r.geoError)
                continue
            }
            if (r.cidrs == null) {
                unresolved.add(r.rule)
                continue
            }
            if (r.cidrs.isEmpty()) continue

            val isAddress = isAddressRule(r.rule)
            val target = when {
                isAddress && addressWhitelist -> addressForced
                isAddress -> addressHoles
                explicitDomainWhitelist != null && r.rule.lowercase(Locale.US) in explicitDomainWhitelist -> domainForced
                explicitDomainWhitelist != null -> domainHoles
                domainWhitelist -> domainForced
                else -> domainHoles
            }
            val effectiveCidrs = if (target === domainHoles) {
                filterDomainHoles(r.cidrs, protectedCidrs)
            } else {
                r.cidrs
            }
            if (effectiveCidrs.isEmpty()) continue

            target.addAll(effectiveCidrs)
            if (r.isDomain && resolvedPreview.size < 4) {
                resolvedPreview.add("${r.rule} → ${effectiveCidrs.take(4).joinToString { it.toString() }}")
            }
        }

        // Явные IP-правила пользователя идут первыми, затем доменные.
        val holes = (addressHoles.toList() + domainHoles.toList()).distinct()
        val forced = (addressForced.toList() + domainForced.toList()).distinct()
        val maxRoutes = if (forced.isEmpty() && preferExcludeRoutes) MAX_EXCLUDE_ROUTES else MAX_COMPLEMENT_ROUTES
        val plan = computeRoutePlan(holes, forced, preferExcludeRoutes, maxRoutes)
        truncated = truncated || plan.truncated

        if (plan.allowed.isEmpty()) {
            safeLogW("Bypass rules excluded entire IPv4 space; falling back to 0.0.0.0/0")
            return@withContext BuildResult(
                allowedIps = "0.0.0.0/0",
                excludeCount = 0,
                unresolved = unresolved,
                truncated = true,
                geoErrors = geoErrors,
                allowedCount = 1,
                timedOut = timedOut,
            )
        }

        val allowedIpsString = if (plan.useExcludeRoutes) {
            "0.0.0.0/0"
        } else {
            plan.allowed.joinToString(", ") { it.toString() }
        }
        safeLogD(
            "bypass mode=${if (plan.useExcludeRoutes) "excludeRoute" else "complement"} " +
                "holes=${holes.size} applied=${plan.appliedExcludes} allowed=${plan.allowed.size} " +
                "unresolved=${unresolved.size} truncated=$truncated timedOut=$timedOut"
        )
        BuildResult(
            allowedIps = allowedIpsString,
            excludeCount = plan.appliedExcludes,
            unresolved = unresolved,
            truncated = truncated,
            resolvedPreview = resolvedPreview,
            geoErrors = geoErrors,
            excludedCidrs = plan.excluded,
            useExcludeRoutes = plan.useExcludeRoutes,
            allowedCount = plan.allowed.size,
            timedOut = timedOut,
        )
    }

    /**
     * Чистый (JVM-тестируемый) расчёт итогового набора маршрутов.
     *
     * В режиме ЧС ([forced] пуст) **никогда** не обрезает хвост [complementCidrs],
     * а подбирает максимальный префикс [holes], помещающийся в [maxRoutes].
     */
    internal fun computeRoutePlan(
        holes: List<Ipv4Cidr>,
        forced: List<Ipv4Cidr>,
        preferExcludeRoutes: Boolean,
        maxRoutes: Int = MAX_COMPLEMENT_ROUTES,
    ): RoutePlan {
        val safeMax = maxRoutes.coerceAtLeast(1)
        val cleanHoles = holes.asSequence()
            .map { it.networkCidr() }
            .filterNot { it.prefixLen == 0 || LOOPBACK_CIDR.contains(it) }
            .distinct()
            .toList()
        val cleanForced = forced.asSequence()
            .map { it.networkCidr() }
            .filterNot { LOOPBACK_CIDR.contains(it) }
            .distinct()
            .toList()

        if (cleanForced.isEmpty()) {
            if (cleanHoles.isEmpty()) {
                return RoutePlan(listOf(Ipv4Cidr.ALL), emptyList(), false, 0, false)
            }
            if (preferExcludeRoutes) {
                val kept = ArrayList<Ipv4Cidr>(minOf(cleanHoles.size, safeMax))
                var dropped = false
                for (hole in cleanHoles) {
                    if (kept.any { it.contains(hole) }) continue
                    if (kept.size >= safeMax) {
                        dropped = true
                        break
                    }
                    kept.add(hole)
                }
                val merged = mergeCidrs(kept)
                return RoutePlan(
                    allowed = listOf(Ipv4Cidr.ALL),
                    excluded = merged,
                    useExcludeRoutes = true,
                    appliedExcludes = merged.size,
                    truncated = dropped,
                )
            }
            val full = complementCidrs(cleanHoles)
            if (full.size <= safeMax) {
                return RoutePlan(full, emptyList(), false, cleanHoles.size, false)
            }
            // Бинарный поиск максимального числа исключений, чьё дополнение <= safeMax.
            var lo = 0
            var hi = cleanHoles.size - 1
            var bestK = 0
            var bestAllowed = listOf(Ipv4Cidr.ALL)
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val candidate = complementCidrs(cleanHoles.subList(0, mid))
                if (candidate.size <= safeMax) {
                    bestK = mid
                    bestAllowed = candidate
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return RoutePlan(bestAllowed, emptyList(), false, bestK, truncated = true)
        }

        // Режим БС: только forced минус holes.
        val mergedForced = mergeCidrs(cleanForced)
        val baseForced = if (mergedForced.size > safeMax) mergedForced.take(safeMax) else mergedForced
        val forcedTruncated = mergedForced.size > safeMax
        if (cleanHoles.isEmpty()) {
            return RoutePlan(baseForced, emptyList(), false, 0, forcedTruncated)
        }
        val fullSub = subtractCidrs(baseForced, cleanHoles)
        if (fullSub.size <= safeMax) {
            return RoutePlan(fullSub, emptyList(), false, cleanHoles.size, forcedTruncated)
        }
        var lo = 0
        var hi = cleanHoles.size - 1
        var bestK = 0
        var bestAllowed = baseForced
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val candidate = subtractCidrs(baseForced, cleanHoles.subList(0, mid))
            if (candidate.size <= safeMax) {
                bestK = mid
                bestAllowed = candidate
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return RoutePlan(bestAllowed, emptyList(), false, bestK, truncated = true)
    }

    internal suspend fun panelAllowedIps(routing: org.json.JSONObject, context: Context): String? =
        withContext(Dispatchers.IO) {
            fun values(key: String): List<String> {
                val items = routing.optJSONArray(key) ?: return emptyList()
                return (0 until items.length()).map(items::getString)
            }
            val databases = GeoDatabases(context)
            val domains = values("domains").flatMap { rule ->
                if (GeoDatabases.kindOf(rule) == GeoKind.SITE) databases.entries(rule, 64) else listOf(rule)
            }
            val ips = values("ips").flatMap { rule ->
                if (GeoDatabases.kindOf(rule) == GeoKind.IP) databases.entries(rule, MAX_EXCLUDE_ROUTES) else listOf(rule)
            }
            if (domains.isEmpty() && ips.isEmpty()) return@withContext null
            val dns = SettingsStore(context).resolveGoDnsArg()
            val operatorDns = runCatching { NetworkDns.current(context) }.getOrDefault(emptyList())
            val domainCidrs = domains.flatMap { host ->
                resolveHosts(dns, domainLookupHosts(host) ?: listOf(host), operatorDns = operatorDns).also {
                    check(it.isNotEmpty()) { "App routing: не удалось разрешить домен $host" }
                }
            }
            val ipCidrs = ips.flatMap { rule ->
                if ('-' in rule) {
                    val start = requireNotNull(parseIpv4(rule.substringBefore('-')))
                    val end = requireNotNull(parseIpv4(rule.substringAfter('-')))
                    require(start <= end)
                    rangeToCidrs(start, end)
                } else {
                    listOf(requireNotNull(parseCidr(rule)))
                }
            }
            val include = mutableListOf<Ipv4Cidr>()
            val exclude = mutableListOf<Ipv4Cidr>()
            val domainsOnly = routing.optString("domains_mode") == "tunnel"
            val ipsOnly = routing.optString("ips_mode") == "tunnel"
            (if (domainsOnly) include else exclude).addAll(domainCidrs)
            (if (ipsOnly) include else exclude).addAll(ipCidrs)
            val allowed = if (domainsOnly || ipsOnly) {
                var routes = mergeCidrs(include)
                for (hole in exclude.distinct()) {
                    routes = routes.flatMap { it.subtract(hole) }
                    require(routes.size <= MAX_COMPLEMENT_ROUTES) { "App routing: слишком много маршрутов" }
                }
                routes
            } else {
                complementCidrs(exclude)
            }
            check(allowed.isNotEmpty() && allowed.size <= MAX_COMPLEMENT_ROUTES) {
                "App routing: нет допустимых маршрутов или превышен лимит"
            }
            allowed.joinToString(", ")
        }

    /** Правило-адрес (IP, подсеть, маска со звёздочкой), а не домен: для счётчиков на экране «Маршрут». */
    fun isAddressRule(rule: String): Boolean = GeoDatabases.kindOf(rule) == GeoKind.IP || parseRule(rule.trim()) != null

    private fun parseRule(rule: String): List<Ipv4Cidr>? {
        parseCidr(rule)?.let { return listOf(it) }
        parseIpWildcard(rule)?.let { return listOf(it) }
        return null
    }

    /** Домен или *.domain → список хостов для DNS. */
    private fun domainLookupHosts(rule: String): List<String>? {
        var host = normalizeRuleInput(rule).lowercase(Locale.US)
        if (host.startsWith("*.")) {
            host = host.removePrefix("*.")
            if (!isDomainName(host)) return null
            return listOf(host, "www.$host")
        }
        if (!isDomainName(host)) return null
        return listOf(host)
    }

    private fun isDomainName(host: String): Boolean {
        if (host.length !in 1..253) return false
        if (host.startsWith(".") || host.endsWith(".") || ".." in host) return false
        if (!host.contains('.')) return false
        val labels = host.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return false
        if (labels.any { !DOMAIN_LABEL_REGEX.matches(it) }) return false
        val tld = labels.last()
        return tld.any { it.isLetter() }
    }

    private fun lookupFreshCache(goDnsArg: String, hosts: List<String>, now: Long): Set<Ipv4Cidr>? {
        val out = linkedSetOf<Ipv4Cidr>()
        for (host in hosts) {
            val entry = resolveCache["$goDnsArg|$host"] ?: return null
            if (now >= entry.expiresAtMs) return null
            out.addAll(entry.cidrs)
        }
        return out
    }

    private fun putCache(cacheKey: String, entry: CacheEntry) {
        if (resolveCache.size >= MAX_CACHED_RESOLUTIONS) {
            val now = entry.timestampMs
            resolveCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (resolveCache.size >= MAX_CACHED_RESOLUTIONS) {
                resolveCache.keys.firstOrNull()?.let(resolveCache::remove)
            }
        }
        resolveCache[cacheKey] = entry
    }

    private fun resolveHosts(
        goDnsArg: String,
        hosts: List<String>,
        prepared: AppDnsResolver.PreparedResolvers? = null,
        stopOnFirstAnswer: Boolean = false,
        timeoutMs: Int = 1_200,
        operatorDns: List<String> = emptyList(),
        newCacheWrites: AtomicInteger? = null,
    ): Set<Ipv4Cidr> {
        val now = System.currentTimeMillis()
        val out = linkedSetOf<Ipv4Cidr>()
        for (host in hosts) {
            val cacheKey = "$goDnsArg|$host"
            val cached = resolveCache[cacheKey]
            if (cached != null && now < cached.expiresAtMs) {
                out.addAll(cached.cidrs)
                continue
            }
            val outcome = runCatching {
                AppDnsResolver.lookupAForBypassDetailed(
                    goDnsArg = goDnsArg,
                    hostname = host,
                    timeoutMs = timeoutMs,
                    operatorDns = operatorDns,
                    prepared = prepared,
                    stopOnFirstAnswer = stopOnFirstAnswer,
                )
            }.getOrElse {
                safeLogW("bypass DNS resolve failed for $host: ${it.message}")
                AppDnsResolver.LookupOutcome(emptySet(), authoritative = false)
            }

            val stale = cached?.cidrs
            if (outcome.cidrs.isNotEmpty()) {
                putCache(cacheKey, CacheEntry(now, now + RESOLVE_TTL_MS, outcome.cidrs, negative = false))
                newCacheWrites?.incrementAndGet()
                out.addAll(outcome.cidrs)
            } else if (!stale.isNullOrEmpty()) {
                // При временном сбое DNS сохраняем прошлые IP.
                out.addAll(stale)
            } else if (outcome.authoritative) {
                // Сервер ответил NXDOMAIN или NOERROR без A — кэшируем ненадолго, чтобы не долбить.
                putCache(cacheKey, CacheEntry(now, now + NEGATIVE_RESOLVE_TTL_MS, emptySet(), negative = true))
            }
        }
        return out
    }

    private fun loadDiskCache(cacheDir: File) {
        if (diskCacheLoaded) return
        synchronized(diskCacheLock) {
            if (diskCacheLoaded) return
            diskCacheLoaded = true
            val file = File(cacheDir, DISK_CACHE_FILE)
            if (!file.isFile) return
            val now = System.currentTimeMillis()
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    var count = 0
                    for (line in lines) {
                        if (count >= MAX_DISK_CACHED_RESOLUTIONS) break
                        val parts = line.split('\t')
                        if (parts.size != 4) continue
                        val ts = parts[0].toLongOrNull() ?: continue
                        val expiresAt = ts + DISK_RESOLVE_TTL_MS
                        if (now >= expiresAt || ts > now + 60_000L) continue
                        val cidrs = parts[3].split(',').mapNotNull(::parseCidr).toSet()
                        if (cidrs.isEmpty()) continue
                        resolveCache.putIfAbsent("${parts[1]}|${parts[2]}", CacheEntry(ts, expiresAt, cidrs))
                        count++
                    }
                }
            }
        }
    }

    private fun saveDiskCache(cacheDir: File) {
        synchronized(diskCacheLock) {
            val now = System.currentTimeMillis()
            val snapshot = resolveCache.entries.asSequence()
                .filter { !it.value.negative && it.value.cidrs.isNotEmpty() && now - it.value.timestampMs < DISK_RESOLVE_TTL_MS }
                .sortedByDescending { it.value.timestampMs }
                .take(MAX_DISK_CACHED_RESOLUTIONS)
                .toList()
            runCatching {
                val tmp = File(cacheDir, "$DISK_CACHE_FILE.tmp")
                val target = File(cacheDir, DISK_CACHE_FILE)
                tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for ((key, entry) in snapshot) {
                        val sep = key.indexOf('|')
                        if (sep < 0) continue
                        val dnsArg = key.substring(0, sep)
                        val host = key.substring(sep + 1)
                        if ('\t' in dnsArg || '\n' in dnsArg || '\t' in host || '\n' in host) continue
                        writer.write(entry.timestampMs.toString())
                        writer.write('\t'.code)
                        writer.write(dnsArg)
                        writer.write('\t'.code)
                        writer.write(host)
                        writer.write('\t'.code)
                        writer.write(entry.cidrs.joinToString(",") { it.toString() })
                        writer.write('\n'.code)
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    internal fun parseCidr(raw: String): Ipv4Cidr? {
        val s = raw.trim()
        val slash = s.indexOf('/')
        if (slash < 0) {
            val ip = parseIpv4(s) ?: return null
            return Ipv4Cidr(ip, 32)
        }
        val ip = parseIpv4(s.substring(0, slash)) ?: return null
        val prefix = s.substring(slash + 1).toIntOrNull() ?: return null
        if (prefix !in 0..32) return null
        return Ipv4Cidr(ip, prefix).networkCidr()
    }

    private fun parseIpWildcard(raw: String): Ipv4Cidr? {
        val parts = raw.trim().split('.')
        if (parts.size != 4) return null
        if (parts.none { it == "*" }) return null
        var network = 0L
        var prefix = 0
        var seenStar = false
        for (i in 0..3) {
            val p = parts[i]
            if (p == "*") {
                seenStar = true
                continue
            }
            if (seenStar) return null
            val o = p.toIntOrNull() ?: return null
            if (o !in 0..255) return null
            network = network or (o.toLong() shl (24 - 8 * i))
            prefix = (i + 1) * 8
        }
        return Ipv4Cidr(network, prefix).networkCidr()
    }

    private fun parseIpv4(s: String): Long? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        var ip = 0L
        for (i in 0..3) {
            val o = parts[i].toIntOrNull() ?: return null
            if (o !in 0..255) return null
            ip = ip or (o.toLong() shl (24 - 8 * i))
        }
        return ip
    }

    /** [base] минус [holes] — компактный список CIDR для режима БС. */
    private fun subtractCidrs(base: Collection<Ipv4Cidr>, holes: Collection<Ipv4Cidr>): List<Ipv4Cidr> {
        if (holes.isEmpty()) return mergeCidrs(base.toList())
        var result = mergeCidrs(base.toList())
        for (hole in holes) {
            val next = ArrayList<Ipv4Cidr>(result.size * 2)
            for (cidr in result) next.addAll(cidr.subtract(hole))
            result = mergeCidrs(next)
            if (result.isEmpty()) break
        }
        return result
    }

    /**
     * 0.0.0.0/0 минус [holes] → компактный список CIDR для AllowedIPs.
     * Гораздо меньше префиксов, чем поштучный subtract+split.
     */
    internal fun complementCidrs(holes: Collection<Ipv4Cidr>): List<Ipv4Cidr> {
        if (holes.isEmpty()) return listOf(Ipv4Cidr.ALL)

        val ranges = holes.map { h ->
            val n = h.networkCidr()
            val start = n.network
            val hostBits = 32 - n.prefixLen
            val size = if (hostBits >= 32) 0x1_0000_0000L else (1L shl hostBits)
            start to (start + size - 1)
        }.sortedBy { it.first }

        val merged = ArrayList<Pair<Long, Long>>(ranges.size)
        for ((start, end) in ranges) {
            if (merged.isEmpty() || start > merged.last().second + 1) {
                merged.add(start to end)
            } else {
                val prev = merged.removeAt(merged.lastIndex)
                merged.add(prev.first to maxOf(prev.second, end))
            }
        }

        val out = ArrayList<Ipv4Cidr>(merged.size * 2 + 2)
        var cursor = 0L
        for ((start, end) in merged) {
            if (cursor < start) {
                out.addAll(rangeToCidrs(cursor, start - 1))
            }
            cursor = end + 1
            if (cursor > 0xFFFF_FFFFL) break
        }
        if (cursor <= 0xFFFF_FFFFL) {
            out.addAll(rangeToCidrs(cursor, 0xFFFF_FFFFL))
        }
        return out
    }

    /** Максимальные CIDR, покрывающие включительный диапазон IP. */
    private fun rangeToCidrs(start: Long, end: Long): List<Ipv4Cidr> {
        if (start > end) return emptyList()
        if (start == 0L && end == 0xFFFF_FFFFL) return listOf(Ipv4Cidr.ALL)

        val out = ArrayList<Ipv4Cidr>(8)
        var cur = start
        while (cur <= end) {
            val remaining = end - cur + 1
            val alignBits = when {
                cur == 0L -> 31
                else -> cur.countTrailingZeroBits().coerceAtMost(31)
            }
            var lenBits = 0
            while (lenBits < alignBits) {
                val nextSize = 1L shl (lenBits + 1)
                if (nextSize > remaining) break
                lenBits++
            }
            val block = 1L shl lenBits
            out.add(Ipv4Cidr(cur, 32 - lenBits))
            cur += block
        }
        return out
    }

    private fun mergeCidrs(list: List<Ipv4Cidr>): List<Ipv4Cidr> {
        if (list.isEmpty()) return emptyList()
        val sorted = list.map { it.networkCidr() }.distinct().sortedWith(
            compareBy<Ipv4Cidr> { it.prefixLen }.thenBy { it.network }
        )
        val kept = mutableListOf<Ipv4Cidr>()
        for (c in sorted) {
            if (kept.any { it.contains(c) }) continue
            kept.removeAll { c.contains(it) }
            kept.add(c)
        }
        var changed = true
        var cur = kept.sortedWith(compareBy({ it.network }, { it.prefixLen })).toMutableList()
        while (changed) {
            changed = false
            val next = mutableListOf<Ipv4Cidr>()
            var i = 0
            while (i < cur.size) {
                if (i + 1 < cur.size) {
                    val merged = cur[i].tryMerge(cur[i + 1])
                    if (merged != null) {
                        next.add(merged)
                        i += 2
                        changed = true
                        continue
                    }
                }
                next.add(cur[i])
                i++
            }
            cur = next
        }
        return cur.sortedWith(compareBy({ it.network }, { it.prefixLen }))
    }
}

/** IPv4 CIDR as network address (host bits zeroed) + prefix length. */
data class Ipv4Cidr(val network: Long, val prefixLen: Int) {
    init {
        require(prefixLen in 0..32)
        require(network in 0..0xFFFF_FFFFL)
    }

    fun networkCidr(): Ipv4Cidr = Ipv4Cidr(network and mask(), prefixLen)

    fun mask(): Long = if (prefixLen == 0) 0L else (-1L shl (32 - prefixLen)) and 0xFFFF_FFFFL

    fun contains(other: Ipv4Cidr): Boolean {
        if (prefixLen > other.prefixLen) return false
        return (other.network and mask()) == network
    }

    fun overlaps(other: Ipv4Cidr): Boolean = contains(other) || other.contains(this)

    fun subtract(hole: Ipv4Cidr): List<Ipv4Cidr> {
        val self = networkCidr()
        val h = hole.networkCidr()
        if (!self.overlaps(h)) return listOf(self)
        if (h.contains(self)) return emptyList()
        val result = ArrayList<Ipv4Cidr>(8)
        val queue = ArrayDeque<Ipv4Cidr>()
        queue.add(self)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (!cur.overlaps(h)) {
                result.add(cur)
                continue
            }
            if (h.contains(cur)) continue
            if (cur.prefixLen >= 32) continue
            val (left, right) = cur.split()
            queue.add(left)
            queue.add(right)
        }
        return result
    }

    fun split(): Pair<Ipv4Cidr, Ipv4Cidr> {
        require(prefixLen < 32)
        val bit = 1L shl (31 - prefixLen)
        val left = Ipv4Cidr(network, prefixLen + 1)
        val right = Ipv4Cidr(network or bit, prefixLen + 1)
        return left to right
    }

    fun tryMerge(other: Ipv4Cidr): Ipv4Cidr? {
        if (prefixLen != other.prefixLen || prefixLen == 0) return null
        val parentLen = prefixLen - 1
        val parentMask = if (parentLen == 0) 0L else (-1L shl (32 - parentLen)) and 0xFFFF_FFFFL
        if ((network and parentMask) != (other.network and parentMask)) return null
        val bit = 1L shl (31 - parentLen)
        if ((network xor other.network) != bit) return null
        return Ipv4Cidr(network and parentMask, parentLen)
    }

    fun toBytes(): ByteArray = byteArrayOf(
        ((network ushr 24) and 0xff).toByte(),
        ((network ushr 16) and 0xff).toByte(),
        ((network ushr 8) and 0xff).toByte(),
        (network and 0xff).toByte(),
    )

    override fun toString(): String {
        val a = ((network ushr 24) and 0xff).toInt()
        val b = ((network ushr 16) and 0xff).toInt()
        val c = ((network ushr 8) and 0xff).toInt()
        val d = (network and 0xff).toInt()
        return "$a.$b.$c.$d/$prefixLen"
    }

    companion object {
        val ALL = Ipv4Cidr(0, 0)

        fun fromAddress(bytes: ByteArray): Ipv4Cidr {
            require(bytes.size == 4)
            var ip = 0L
            for (i in 0..3) {
                ip = ip or ((bytes[i].toLong() and 0xff) shl (24 - 8 * i))
            }
            return Ipv4Cidr(ip, 32)
        }
    }
}
