package com.mrtt.client

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Списки «мимо туннеля» (ЧС) одним файлом для Go-движка (go_client/site_routes.go).
 *
 * Раньше адреса из них становились маршрутами Android — до 4 096 штук. Каждый такой
 * маршрут система держит объектом у себя и в каждом приложении, которое следит за
 * сетью, поэтому при подключении память кончалась у всего телефона. Теперь Android
 * видит один общий маршрут, а каждое соединение по списку разбирает Go: там подсеть
 * занимает 8 байт, и списки не нужно ни урезать, ни разрешать через DNS заранее.
 *
 * Файл собирается заново, только когда изменились списки или геобазы.
 * Белые списки по-прежнему задаются маршрутами: см. [BypassRoutes.buildAllowedIpsSuspend].
 */
internal object RouteRules {
    /** Меняется вместе с правилами отбора, чтобы старый файл собрался заново. */
    private const val HEADER = "MRTT-ROUTES 1 "
    private const val FILE = "site_routes.txt"

    /** Служебные адреса Go: разбор рекламы в видео. */
    private val SERVICE = listOf(requireNotNull(BypassRoutes.parseCidr("198.18.0.0/15")))

    private val lock = Mutex()

    /**
     * @param file правила для Go; null — таких правил нет.
     * @param local адреса, введённые вручную: их, пока немного, Android исключает сам —
     *   так работают и устройства домашней сети, и протоколы кроме TCP и UDP.
     */
    class Prepared(val file: File?, val local: List<Ipv4Cidr>, val errors: List<String>)

    class Lists(
        val addresses: List<String>,
        val domains: List<String>,
        /** Через туннель только перечисленное. Пустой белый список ничего не ограничивает. */
        val addressesOnly: Boolean,
        val domainsOnly: Boolean,
    )

    suspend fun lists(context: Context): Lists = withContext(Dispatchers.IO) {
        val store = SettingsStore(context)
        val whitelist = store.routeWhitelist.first()
        val (addresses, oldDomains) = BypassRoutes.parseRules(store.bypassRoutes.first())
            .partition(BypassRoutes::isAddressRule)
        val domains = BypassRoutes.parseRules(
            if (whitelist) store.domainBypassWhitelist.first() else store.domainBypassBlacklist.first()
        )
        Lists(
            addresses = addresses,
            domains = if (whitelist) domains else (domains + oldDomains).distinct(),
            addressesOnly = addresses.isNotEmpty() && store.addressWhitelist.first(),
            domainsOnly = whitelist && domains.isNotEmpty(),
        )
    }

    /** Готовит файл; [use] вызывается, пока другой вызов [prepare] не вернулся. */
    suspend fun prepare(context: Context, use: (Prepared) -> Unit = {}): Prepared = lock.withLock {
        withContext(Dispatchers.IO) {
            val lists = lists(context)
            build(File(context.filesDir, FILE), lists, GeoDatabases(context)).also(use)
        }
    }

    private fun build(file: File, lists: Lists, geo: GeoDatabases): Prepared {
        // Белый список сайтов задаёт весь набор маршрутов сразу, вместе с адресами.
        val addresses = if (lists.addressesOnly || lists.domainsOnly) emptyList() else lists.addresses
        val domains = if (lists.domainsOnly) emptyList() else lists.domains
        if (addresses.isEmpty() && domains.isEmpty()) {
            file.delete()
            return Prepared(null, emptyList(), emptyList())
        }
        val usesGeo = (addresses + domains).any { GeoDatabases.kindOf(it) != null }
        val header = HEADER + signature(addresses, domains, if (usesGeo) geo.stamp() else "")
        read(file, header)?.let { return it }
        val temp = File(file.path + ".tmp")
        temp.bufferedWriter().use { out ->
            out.appendLine(header)
            write(addresses, domains, { rule, limit -> geo.entries(rule, limit, truncate = true) }) { out.appendLine(it) }
        }
        check(temp.renameTo(file)) { "Не удалось сохранить списки" }
        return checkNotNull(read(file, header))
    }

    private fun signature(addresses: List<String>, domains: List<String>, geo: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (rule in addresses) digest.update("$rule\n".toByteArray())
        digest.update(0)
        for (rule in domains) digest.update("$rule\n".toByteArray())
        digest.update(0)
        digest.update(geo.toByteArray())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Строки для приложения («s», «e») стоят первыми, остальной файл не читается. */
    internal fun read(file: File, header: String): Prepared? {
        if (!file.isFile) return null
        return file.bufferedReader().useLines { lines ->
            val rows = lines.iterator()
            if (!rows.hasNext() || rows.next() != header) return@useLines null
            val local = mutableListOf<Ipv4Cidr>()
            val errors = mutableListOf<String>()
            while (rows.hasNext()) {
                val row = rows.next()
                when {
                    row.startsWith("s ") -> BypassRoutes.parseCidr(row.substring(2))?.let(local::add)
                    row.startsWith("e ") -> errors += row.substring(2)
                    else -> break
                }
            }
            Prepared(file, local, errors)
        }
    }

    internal fun write(
        addresses: List<String>,
        domains: List<String>,
        entries: (rule: String, limit: Int) -> List<String>,
        line: (String) -> Unit,
    ) {
        val errors = mutableListOf<String>()
        fun category(rule: String, limit: Int): List<String> = try {
            entries(rule, limit)
        } catch (e: Exception) {
            errors += "$rule — ${e.message ?: "Ошибка чтения геобазы"}".replace('\n', ' ')
            emptyList()
        }
        val manual = LinkedHashSet<Ipv4Cidr>()
        val ranges = ArrayList<Ipv4Cidr>()
        for (rule in addresses) {
            if (GeoDatabases.kindOf(rule) == GeoKind.IP) {
                ranges += BypassRoutes.prepareGeoIpCidrs(
                    tag = GeoDatabases.tagOf(rule),
                    entries = category(rule, BypassRoutes.MAX_GEOIP_READ_ENTRIES),
                    filterForeign = true,
                    extraProtected = SERVICE,
                )
            } else {
                BypassRoutes.parseRule(rule)?.map(Ipv4Cidr::networkCidr)
                    ?.filterTo(manual) { it.prefixLen > 0 && it.toString() != "127.0.0.0/8" }
            }
        }
        val hosts = LinkedHashSet<String>()
        for (rule in domains) {
            if (GeoDatabases.kindOf(rule) == GeoKind.SITE) {
                hosts += BypassRoutes.prepareGeoSiteHosts(
                    tag = GeoDatabases.tagOf(rule),
                    entries = category(rule, BypassRoutes.MAX_GEOSITE_READ_ENTRIES),
                    limit = BypassRoutes.MAX_GEOSITE_READ_ENTRIES,
                )
            } else if (!BypassRoutes.isTelegramRule(rule)) {
                BypassRoutes.domainLookupHosts(rule)?.let { hosts += it.first() }
            }
        }
        manual.sortedByDescending(BypassRoutes::isBogonOrPrivate).forEach { line("s $it") }
        errors.forEach { line("e $it") }
        (manual + ranges).forEach { line("r $it") }
        // Правило действует и на поддомены, отдельная строка для www не нужна.
        hosts.forEach { if (!it.startsWith("www.") || it.removePrefix("www.") !in hosts) line("d $it") }
    }

    /** Что задать Android: маршруты белых списков или один общий, если списки разбирает Go. */
    suspend fun systemRoutes(
        context: Context,
        lists: Lists,
        dnsServers: List<String>,
        deadlineMs: Long = BypassRoutes.DEFAULT_BUILD_DEADLINE_MS,
    ): BypassRoutes.BuildResult {
        val excludeRoutes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        if (!lists.domainsOnly && !lists.addressesOnly) {
            val prepared = prepare(context)
            return systemPlan(prepared.local, dnsServers, excludeRoutes).copy(geoErrors = prepared.errors)
        }
        // Сайты «мимо туннеля» разбирает Go, их адреса здесь не нужны.
        val rules = if (lists.domainsOnly) lists.addresses + lists.domains else lists.addresses
        return BypassRoutes.buildAllowedIpsSuspend(
            rawRules = rules.joinToString("\n"),
            context = context,
            domainWhitelist = lists.domainsOnly,
            addressWhitelist = lists.addressesOnly,
            preferExcludeRoutes = excludeRoutes,
            protectedIps = dnsServers + SERVICE.map(Ipv4Cidr::toString),
            deadlineMs = deadlineMs,
        )
    }

    /**
     * Маршруты Android для списков «мимо туннеля»: всё в туннель, кроме [local].
     * Не поместившееся в предел разберёт Go.
     */
    internal fun systemPlan(
        local: List<Ipv4Cidr>,
        dnsServers: List<String>,
        excludeRoutes: Boolean,
    ): BypassRoutes.BuildResult {
        val dns = dnsServers.mapNotNull(BypassRoutes::parseCidr) + SERVICE
        val holes = local.filter { hole -> dns.none(hole::overlaps) }
            .take(if (excludeRoutes) MAX_EXCLUDED else MAX_SUBTRACTED)
        val plan = BypassRoutes.computeRoutePlan(holes, emptyList(), excludeRoutes)
        return BypassRoutes.BuildResult(
            allowedIps = plan.allowed.joinToString(", "),
            excludeCount = plan.appliedExcludes,
            unresolved = emptyList(),
            truncated = false,
            excludedCidrs = plan.excluded,
            useExcludeRoutes = plan.useExcludeRoutes,
            allowedCount = plan.allowed.size,
        )
    }

    private const val MAX_EXCLUDED = 64

    /** До Android 13 исключений нет: каждая дыра дробит общий маршрут на десятки. */
    private const val MAX_SUBTRACTED = 6
}
