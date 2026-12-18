package com.mrtt.client

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * Режим работы отдельного приложения, выбираемый долгим нажатием в списке приложений.
 *
 * | режим          | трафик через VPN-туннель | фильтр рекламы (DNS) |
 * |----------------|--------------------------|----------------------|
 * | TUNNEL_ADBLOCK | да                       | да                   |
 * | TUNNEL         | да                       | нет                  |
 * | ADBLOCK        | нет (мимо узла)          | да (всегда)          |
 * | DIRECT         | нет                      | нет                  |
 *
 * ADBLOCK-приложения входят в VPN-интерфейс, чтобы их DNS перехватывался
 * и фильтровался при работающем туннеле, но их данные Go-клиент выводит
 * напрямую, мимо удалённого узла (direct_exit.go) — обещание режима
 * «без VPN-туннеля» сохраняется.
 */
internal object AppModes {
    const val TUNNEL_ADBLOCK = "tunnel_adblock"
    const val TUNNEL = "tunnel"
    const val ADBLOCK = "adblock"
    const val DIRECT = "direct"

    /** Идентификатор из прежних версий: «Без туннеля + вырезка рекламы». */
    private const val LEGACY_DIRECT_ADBLOCK = "direct_adblock"

    data class Option(
        val id: String,
        val title: String,
        val short: String,
        val description: String,
        val usesTunnel: Boolean,
        val usesAdBlock: Boolean,
    )

    val options = listOf(
        Option(
            TUNNEL_ADBLOCK, "VPN + AdBlock", "VPN + AD",
            "Трафик идёт через VPN, реклама и трекеры блокируются на уровне DNS.",
            usesTunnel = true, usesAdBlock = true,
        ),
        Option(
            TUNNEL, "Только VPN", "VPN",
            "Трафик идёт через VPN, DNS-запросы приложения не фильтруются.",
            usesTunnel = true, usesAdBlock = false,
        ),
        Option(
            ADBLOCK, "Только AdBlock (без VPN-туннеля)", "AD",
            "Трафик идёт напрямую, мимо удалённого узла. Реклама блокируется всегда: пока туннель выключен — " +
                "локальным DNS-фильтром, а при работающем туннеле — перехватом DNS внутри VPN: запросы " +
                "приложения фильтруются, но сами данные выходят в сеть напрямую.",
            usesTunnel = false, usesAdBlock = true,
        ),
        Option(
            DIRECT, "Напрямую (без VPN и AdBlock)", "Напрямую",
            "Приложение полностью обходит и VPN, и фильтр рекламы.",
            usesTunnel = false, usesAdBlock = false,
        ),
    )

    fun option(id: String): Option = options.firstOrNull { it.id == id } ?: options.first()

    fun title(id: String): String = option(id).title

    fun short(id: String): String = option(id).short

    fun usesTunnel(id: String): Boolean = option(id).usesTunnel

    fun usesAdBlock(id: String): Boolean = option(id).usesAdBlock

    fun parse(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = json.optString(key, "").let { if (it == LEGACY_DIRECT_ADBLOCK) ADBLOCK else it }
            if (options.any { it.id == value }) result[key] = value
        }
        return result
    }

    fun pack(modes: Map<String, String>): String {
        val json = JSONObject()
        modes.forEach { (key, value) -> json.put(key, value) }
        return json.toString()
    }

    /**
     * Переключает флажок приложения в списке.
     * Снятие убирает приложение и сбрасывает явно заданный режим.
     * Установка добавляет приложение в список, сохраняя уже заданный режим
     * (например, ADBLOCK или DIRECT не перезаписываются на TUNNEL_ADBLOCK).
     */
    fun toggleSelection(
        pkg: String,
        selected: Set<String>,
        modes: Map<String, String>,
    ): Pair<Set<String>, Map<String, String>> =
        if (pkg in selected) (selected - pkg) to (modes - pkg)
        else (selected + pkg) to modes

    /**
     * Применяет явно выбранный режим из диалога (долгое нажатие):
     * сохраняет режим и отмечает приложение флажком.
     */
    fun applyModeSelection(
        pkg: String,
        mode: String,
        selected: Set<String>,
        modes: Map<String, String>,
    ): Pair<Set<String>, Map<String, String>> {
        check(options.any { it.id == mode }) { "Неизвестный режим приложения" }
        return (selected + pkg) to (modes + (pkg to mode))
    }

    /**
     * Итоговый режим приложения. Явно выбранный режим главнее; иначе — по флажку в списке:
     * в чёрном списке отмеченное приложение обходит VPN, в белом — идёт через VPN.
     */
    fun effective(pkg: String, selected: Set<String>, whitelist: Boolean, modes: Map<String, String>): String? =
        modes[pkg] ?: when {
            pkg !in selected -> null
            whitelist -> TUNNEL_ADBLOCK
            else -> DIRECT
        }

    /** Подпись и признак активности бейджа с учётом того, включён ли общий AdBlock. */
    fun displayBadge(mode: String?, adBlockEnabled: Boolean): Pair<String, Boolean>? = when {
        mode == null -> null
        adBlockEnabled -> short(mode) to true
        mode == TUNNEL_ADBLOCK -> short(TUNNEL) to true
        mode == ADBLOCK -> "AD · выкл." to false
        else -> short(mode) to true
    }

    /** Режим, иконку которого показывать на бейдже приложения. */
    fun displayIconMode(mode: String, adBlockEnabled: Boolean): String =
        if (!adBlockEnabled && mode == TUNNEL_ADBLOCK) TUNNEL else mode
}

/**
 * Индивидуальный DNS для отдельного приложения (хранится в DataStore в формате JSON,
 * как и [AppModes]). Пустое значение означает «По умолчанию» (обычный DNS подключения).
 */
internal object AppDns {
    data class Endpoint(
        val kind: String, // udp | tcp | tls | doh
        val host: String,
        val port: Int,
        val url: String = "",
    )

    /** Нормализует аргумент DNS или возвращает null («По умолчанию» / некорректно). */
    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || '\r' in trimmed || '\n' in trimmed || '|' in trimmed) return null
        val arg = SettingsStore.profileGoDnsArg(trimmed) ?: return null
        return if ('\r' in arg || '\n' in arg || '|' in arg) null else arg
    }

    fun parse(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            if (key.isEmpty()) continue
            val value = normalize(json.optString(key, ""))
            if (value != null) result[key] = value
        }
        return result
    }

    fun pack(overrides: Map<String, String>): String {
        if (overrides.isEmpty()) return ""
        val json = JSONObject()
        overrides.forEach { (key, value) ->
            val pkg = key.trim()
            val normalized = normalize(value)
            if (pkg.isNotEmpty() && normalized != null) json.put(pkg, normalized)
        }
        return if (json.length() == 0) "" else json.toString()
    }

    fun withOverride(pkg: String, rawArg: String?, current: Map<String, String>): Map<String, String> {
        val key = pkg.trim()
        if (key.isEmpty()) return current
        val normalized = normalize(rawArg)
        return if (normalized == null) current - key else current + (key to normalized)
    }

    /** Возвращает переопределение DNS для UID с одним или несколькими пакетами. */
    fun pickForPackages(packages: Array<String>, overrides: Map<String, String>): String? {
        if (packages.isEmpty() || overrides.isEmpty()) return null
        if (packages.size == 1) return normalize(overrides[packages[0]])
        return packages.sorted().firstNotNullOfOrNull { normalize(overrides[it]) }
    }

    fun shortLabel(arg: String?): String? {
        val normalized = normalize(arg) ?: return null
        return when {
            normalized == "operator" -> "Оператор"
            normalized.startsWith("doh:", ignoreCase = true) -> "Свой DoH"
            normalized.startsWith("custom:", ignoreCase = true) -> "Свой DNS"
            else -> SettingsStore.dnsPresetById(normalized)?.label
        }
    }

    fun summary(arg: String?): String? {
        val normalized = normalize(arg) ?: return null
        return when {
            normalized == "operator" -> "DNS текущей сети (оператор / Wi-Fi)"
            normalized.startsWith("doh:", ignoreCase = true) -> normalized.substringAfter(':')
            normalized.startsWith("custom:", ignoreCase = true) -> normalized.substringAfter(':')
            else -> SettingsStore.dnsPresetById(normalized)?.addresses?.joinToString(", ")
        }
    }

    /** Разбирает пресет/custom-строку в список серверов (для локального AdBlock VPN). */
    fun endpoints(arg: String?): List<Endpoint> {
        val normalized = normalize(arg) ?: return emptyList()
        if (normalized == "operator") return emptyList()
        val rawEntries = when {
            normalized.startsWith("custom:", ignoreCase = true) ->
                normalized.substringAfter(':').split(',')
            normalized.startsWith("doh:", ignoreCase = true) ->
                normalized.substringAfter(':').split(',')
            else -> SettingsStore.dnsPresetById(normalized)?.addresses.orEmpty()
        }
        val out = ArrayList<Endpoint>()
        val seen = LinkedHashSet<Endpoint>()
        for (raw in rawEntries) {
            if (out.size >= 8) break
            val entry = raw.trim()
            if (entry.isEmpty()) continue
            val candidate = when {
                entry.contains("://") -> entry
                entry.count { it == ':' } > 1 && !entry.startsWith("[") -> "udp://[$entry]"
                else -> "udp://$entry"
            }
            val uri = runCatching { java.net.URI(candidate) }.getOrNull() ?: continue
            val scheme = uri.scheme?.lowercase() ?: continue
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.takeIf(String::isNotBlank) ?: continue
            if (uri.userInfo != null || uri.port == 0 || uri.port > 65535) continue
            val ep = when (scheme) {
                "https" -> Endpoint("doh", host, if (uri.port > 0) uri.port else 443, entry)
                "udp", "tcp", "tls" -> {
                    if (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null) continue
                    val defaultPort = if (scheme == "tls") 853 else 53
                    Endpoint(scheme, host, if (uri.port > 0) uri.port else defaultPort)
                }
                else -> continue
            }
            if (seen.add(ep)) out.add(ep)
        }
        return out
    }
}

/** Как фильтровать DNS внутри туннеля. */
internal enum class DnsPolicyKind { ALL, NONE, PER_APP }

/** Итог разбора режимов приложений для одного подключения. */
internal data class AppRoutingPlan(
    /** Приложения, которые нужно исключить из VPN (режим «чёрный список»). */
    val disallowed: Set<String>,
    /** Приложения, которые единственные идут в VPN (режим «белый список»); null — не используется. */
    val allowed: Set<String>?,
    val dnsPolicy: DnsPolicyKind,
    /** Пакеты, чьи DNS-запросы внутри туннеля не фильтруются («Только VPN»). */
    val dnsExempt: Set<String>,
    /**
     * Приложения «Только AdBlock»: входят в VPN-интерфейс (чтобы их DNS
     * перехватывался и фильтровался), но их трафик Go-клиент выводит напрямую,
     * мимо удалённого узла (FLOW_OWNER → direct_exit.go).
     */
    val directExit: Set<String> = emptySet(),
)

/** Итог разбора режимов приложений для локального DNS-фильтра (без VPN-туннеля). */
internal data class LocalAdBlockPlan(
    /** Приложения, чьи DNS фильтруются (режим «белый список»); null — не используется. */
    val allowed: Set<String>?,
    /** Приложения, исключаемые из фильтра (режим «чёрный список»). */
    val disallowed: Set<String>,
)

internal object AppRouting {
    const val NO_APPS_SELECTED_MESSAGE = "Нужно выбрать хотя бы одно приложение, чтобы запустить VPN"
    const val NO_ADBLOCK_APPS_SELECTED_MESSAGE =
        "В белом списке не выбрано ни одного приложения с AdBlock. Выберите приложение в «Маршрут» → «Приложения»."

    /** Возвращает текст ошибки, если в текущем режиме не выбрано ни одного приложения для VPN. */
    suspend fun missingTunnelAppsError(context: Context): String? {
        if (FORCE_FULL_TUNNEL) return null
        return missingTunnelAppsError(tunnelPlan(context), context.packageName)
    }

    internal fun missingTunnelAppsError(plan: AppRoutingPlan, selfPackage: String): String? {
        val allowed = plan.allowed ?: return null
        return if (allowed.any { it != selfPackage }) null else NO_APPS_SELECTED_MESSAGE
    }

    internal fun missingLocalAppsError(plan: LocalAdBlockPlan, selfPackage: String): String? {
        val allowed = plan.allowed ?: return null
        return if (allowed.any { it != selfPackage }) null else NO_ADBLOCK_APPS_SELECTED_MESSAGE
    }

    /** Строит план для основного VPN-туннеля. */
    suspend fun tunnelPlan(context: Context): AppRoutingPlan {
        val store = SettingsStore(context)
        store.migrateLegacyWhitelistMode()
        val selected = store.excludedApps.first().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val whitelist = store.isWhitelist.first()
        val modes = AppModes.parse(store.appModes.first())
        return buildTunnelPlan(selected, whitelist, modes) { isInstalled(context.packageManager, it) }
    }

    internal fun buildTunnelPlan(
        selected: Set<String>,
        whitelist: Boolean,
        modes: Map<String, String>,
        installed: (String) -> Boolean,
    ): AppRoutingPlan {
        val known = (selected + modes.keys).filter(installed).toSet()
        // «Только AdBlock» входит в VPN-интерфейс: Android разрешает только один
        // активный VPN, и без входа в интерфейс DNS-запросы такого приложения
        // не перехватывались бы при работающем туннеле (блокировка молча
        // отключалась). Обещание «без VPN» сохраняет Go-клиент: его трафик
        // завершается локально и уходит напрямую, мимо удалённого узла
        // (direct_exit.go). Полностью «Напрямую» обходит VPN, как и раньше.
        val inTunnel = known.filter { pkg ->
            AppModes.effective(pkg, selected, whitelist, modes)?.let {
                AppModes.usesTunnel(it) || AppModes.usesAdBlock(it)
            } == true
        }.toSet()
        val directExit = known.filter { pkg ->
            AppModes.effective(pkg, selected, whitelist, modes) == AppModes.ADBLOCK
        }.toSet()
        val bypass = known.filter { pkg ->
            AppModes.effective(pkg, selected, whitelist, modes)?.let {
                !AppModes.usesTunnel(it) && !AppModes.usesAdBlock(it)
            } == true
        }.toSet()
        val exempt = inTunnel.filter { modes[it] == AppModes.TUNNEL }.toSet()
        val filtered = inTunnel - exempt

        val policy = if (whitelist) {
            when {
                exempt.isEmpty() -> DnsPolicyKind.ALL
                filtered.isEmpty() -> DnsPolicyKind.NONE
                else -> DnsPolicyKind.PER_APP
            }
        } else {
            // Остальные приложения (не из списка) идут через VPN и фильтруются по умолчанию.
            if (exempt.isEmpty()) DnsPolicyKind.ALL else DnsPolicyKind.PER_APP
        }
        return AppRoutingPlan(
            disallowed = if (whitelist) emptySet() else bypass,
            allowed = if (whitelist) inTunnel else null,
            dnsPolicy = policy,
            dnsExempt = exempt,
            directExit = directExit,
        )
    }

    /** Строит план для локального DNS-фильтра (без VPN-туннеля). */
    suspend fun localPlan(context: Context): LocalAdBlockPlan {
        val store = SettingsStore(context)
        store.migrateLegacyWhitelistMode()
        val selected = store.excludedApps.first().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val whitelist = store.isWhitelist.first()
        val modes = AppModes.parse(store.appModes.first())
        return buildLocalPlan(selected, whitelist, modes) { isInstalled(context.packageManager, it) }
    }

    internal fun buildLocalPlan(
        selected: Set<String>,
        whitelist: Boolean,
        modes: Map<String, String>,
        installed: (String) -> Boolean,
    ): LocalAdBlockPlan {
        val known = (selected + modes.keys).filter(installed).toSet()
        if (whitelist) {
            val allowed = known.filter { pkg ->
                AppModes.effective(pkg, selected, true, modes)?.let(AppModes::usesAdBlock) == true
            }.toSet()
            return LocalAdBlockPlan(allowed = allowed, disallowed = emptySet())
        }
        val disallowed = known.filter { pkg ->
            val mode = AppModes.effective(pkg, selected, false, modes)
            mode == AppModes.DIRECT || mode == AppModes.TUNNEL
        }.toSet()
        return LocalAdBlockPlan(allowed = null, disallowed = disallowed)
    }

    private fun isInstalled(pm: PackageManager, pkg: String): Boolean = try {
        pm.getApplicationInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}
