package com.mrtt.client

import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val BINDING_PORT = 56002

/** Тот же ключ считает сервер (bindingSecret): привязка аккаунта не меняет ссылку конфига. */
internal fun bindingKey(provider: String, password: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest("mrtt-turn-binding\u0000$provider\u0000$password".toByteArray()))

internal class TurnBindingConfig private constructor(
    val provider: String,
    val peer: String,
    val endpoint: String,
    val grant: String,
    val workers: Int,
    val pin: String,
    /** DNS-туннель до сервера привязки, когда VPS напрямую недоступен (белые списки). */
    val dnsDomain: String = "",
    val dnsKey: String = "",
    /** Опциональный HTTPS-релей в белом списке (например Yandex Cloud / RU-прокси) для работы без MDTT. */
    val relayUrl: String = "",
    /** Публичная ссылка зашифрованного Яндекс Маяка (белые списки без MDTT). */
    val beaconUrl: String = "",
    /** 32-байтный ключ AES-256-GCM расшифровки Яндекс Маяка. */
    val beaconKey: String = "",
) {
    fun workerCount(requested: Int): Int = requested.coerceIn(1, SettingsStore.VK_ACCOUNT_MAX_WORKERS)
    val label: String
        get() = "Серверная привязка ${transportProviderTitle(provider)}"

    val hasDnsTunnel: Boolean get() = dnsDomain.isNotEmpty() && dnsKey.isNotEmpty()

    fun withDnsDomain(domain: String) = TurnBindingConfig(provider, peer, endpoint, grant, workers, pin, domain, dnsKey, relayUrl, beaconUrl, beaconKey)

    /** [nativeLibraryDir] — где лежит клиент DNS-туннеля (libmdtt.so). */
    fun applyTo(
        environment: MutableMap<String, String>,
        nativeLibraryDir: String,
        alternates: List<TurnBindingConfig> = emptyList(),
        mode: String = provider,
        pinned: Boolean = false,
    ) {
        environment["MRTT_BINDING_PROVIDER"] = provider
        environment["MRTT_BINDING_URL"] = endpoint
        environment["MRTT_BINDING_GRANT"] = grant
        val others = alternates.filter { it.provider != provider && it.grant.isNotEmpty() }.distinctBy { it.provider }
        others.take(TRANSPORT_SERVICES.size - 1).forEachIndexed { index, other ->
            val name = if (index == 0) "MRTT_BINDING_ALT" else "MRTT_BINDING_ALT${index + 1}"
            environment["${name}_PROVIDER"] = other.provider
            environment["${name}_GRANT"] = other.grant
        }
        if (others.isNotEmpty() && isMultiProvider(mode)) {
            environment[if (mode == PROVIDER_ALL) "MRTT_BINDING_ALL" else "MRTT_BINDING_BOTH"] = "1"
        }
        if (pinned) environment["MRTT_BINDING_PINNED"] = "1"
        if (pin.isNotEmpty()) environment["MRTT_BINDING_PIN"] = pin
        if (relayUrl.isNotEmpty()) environment["MRTT_BINDING_RELAY_URL"] = relayUrl
        if (beaconUrl.isNotEmpty() && beaconKey.isNotEmpty()) {
            environment["MRTT_BEACON_URL"] = beaconUrl
            environment["MRTT_BEACON_KEY"] = beaconKey
        }
        if (dnsDomain.isNotEmpty() && dnsKey.isNotEmpty()) {
            environment["MRTT_BINDING_DNS_DOMAIN"] = dnsDomain
            environment["MRTT_BINDING_DNS_KEY"] = dnsKey
            environment["MRTT_DNS_TUNNEL_BIN"] = "$nativeLibraryDir/libmdtt.so"
        }
    }

    fun encode(): String = JSONObject().put("provider", provider).put("peer", peer).put("url", endpoint)
        .put("grant", grant).put("workers", workers).put("pin", pin).put("dns", dnsDomain).put("dk", dnsKey)
        .apply {
            if (relayUrl.isNotEmpty()) put("relay", relayUrl)
            if (beaconUrl.isNotEmpty()) put("burl", beaconUrl)
            if (beaconKey.isNotEmpty()) put("bk", beaconKey)
        }.toString()

    companion object {
        val DNS_DOMAIN = Regex("""([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")

        fun parse(text: String): TurnBindingConfig {
            require(text.length <= 4096)
            val json = JSONObject(text)
            val provider = json.getString("provider")
            val peer = json.getString("peer")
            val endpoint = json.getString("url")
            val grant = json.getString("grant")
            val workers = json.optInt("workers", 20)
            val pin = json.optString("pin")
            val dnsDomain = json.optString("dns")
            val dnsKey = json.optString("dk")
            val relayUrl = json.optString("relay").takeIf { it.startsWith("https://", ignoreCase = true) }.orEmpty()
            val beaconUrl = json.optString("burl").takeIf { it.startsWith("https://", ignoreCase = true) }.orEmpty()
            val beaconKey = json.optString("bk").takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }.orEmpty()
            val url = URI(endpoint)
            val target = URI("udp://$peer")
            require(
                provider in TRANSPORT_SERVICES && workers in 1..100 &&
                    target.host != null && target.port in 1..65535 && target.rawUserInfo == null &&
                    target.rawPath.isNullOrEmpty() && target.rawQuery == null && target.rawFragment == null &&
                    url.scheme == "https" && url.host != null && url.rawUserInfo == null &&
                    url.rawPath == "/api/turn-binding" && url.rawQuery == null && url.rawFragment == null &&
                    grant.matches(Regex("[A-Za-z0-9_-]{43}")) &&
                    (pin.isEmpty() || pin.startsWith("sha256/") && Base64.getDecoder().decode(pin.removePrefix("sha256/")).size == 32) &&
                    (dnsDomain.isEmpty() || dnsDomain.length <= 120 && dnsDomain.matches(DNS_DOMAIN) &&
                        dnsKey.matches(Regex("[A-Za-z0-9+/=_-]{16,128}")))
            )
            return TurnBindingConfig(provider, peer, endpoint, grant, workers, pin, dnsDomain, dnsKey, relayUrl, beaconUrl, beaconKey)
        }
    }
}

internal data class ProfileTurnBindings(
    val selected: String,
    val grants: List<TurnBindingConfig>,
    val defaultTunnel: Boolean = false,
    val serverSelected: Boolean = true,
    /** Null identifies a pre-existing record that didn't store the source of each grant. */
    val derivedProviders: Set<String>? = emptySet(),
) {
    init {
        require(grants.size in 1..TRANSPORT_SERVICES.size && grants.map { it.provider }.distinct().size == grants.size)
        require(
            providerFits(selected, grants.map { it.provider })
        )
        require(grants.map { it.peer }.distinct().size == 1)
        require(derivedProviders.orEmpty().all { provider -> grants.any { it.provider == provider } })
    }

    val active: TurnBindingConfig
        get() = grantFor(selected) ?: grants.first()

    /** Основной грант режима: у режима из нескольких сервисов это первый из них. */
    fun grantFor(provider: String, bound: Collection<String> = TRANSPORT_SERVICES): TurnBindingConfig? {
        val have = grants.map { it.provider }.filter { it in bound }
        return providerServices(provider, have).firstNotNullOfOrNull { service -> grants.firstOrNull { it.provider == service } }
    }

    fun supportsProvider(provider: String): Boolean =
        providerFits(provider, grants.map { it.provider })

    fun encode(): String = JSONObject().put("selected", selected)
        .put("bindings", JSONArray(grants.map { JSONObject(it.encode()) })).put("default_tunnel", defaultTunnel)
        .put("server_selected", serverSelected).apply {
            derivedProviders?.let { put("derived_providers", JSONArray(it.sorted())) }
        }.toString()

    fun managedProviders(profile: ConnectionProfile): Set<String> {
        derivedProviders?.let { return it }
        val expected = runCatching { deriveProfileBindings(profile, active.peer, selected) }.getOrNull()
            ?: return emptySet()
        return grants.filter { saved -> expected.grants.any { candidate ->
            saved.provider == candidate.provider && saved.grant == candidate.grant &&
                saved.endpoint == candidate.endpoint && saved.pin == candidate.pin &&
                saved.dnsDomain == candidate.dnsDomain && saved.dnsKey == candidate.dnsKey
        } }.mapTo(mutableSetOf()) { it.provider }
    }

    fun withUpdatedServerAccess(previous: ConnectionProfile, updated: ConnectionProfile): ProfileTurnBindings {
        val managed = managedProviders(previous)
        if (managed.isEmpty()) return this
        val fresh = checkNotNull(deriveProfileBindings(updated, active.peer, selected))
        val prevBound = serverAccessBoundProviders(previous.serverAccess)
        val nextBound = serverAccessBoundProviders(updated.serverAccess)
        val allManaged = grants.all { it.provider in managed }
        val nextServerSelected = when {
            nextBound != null && nextBound.isEmpty() && prevBound != nextBound && allManaged -> false
            nextBound != null && nextBound.isNotEmpty() && (prevBound == null || prevBound.isEmpty()) && allManaged -> true
            else -> serverSelected
        }
        val nextProv = runCatching { JSONObject(updated.serverAccess).optString("prov") }.getOrNull()
            ?.takeIf(::isTransportProvider)
            ?.takeIf { nextBound == null || providerFits(it, nextBound) }
            ?: nextBound?.let(::sortServices)?.firstOrNull()
        val updatedGrants = grants.map { saved ->
            if (saved.provider in managed) fresh.grants.first { it.provider == saved.provider } else saved
        }
        val nextSelected = if (nextServerSelected && nextProv != null &&
            providerFits(nextProv, updatedGrants.map { it.provider })) {
            nextProv
        } else {
            selected
        }
        return copy(
            selected = nextSelected,
            serverSelected = nextServerSelected,
            derivedProviders = managed,
            grants = updatedGrants,
        )
    }

    companion object {
        fun parse(text: String): ProfileTurnBindings {
            require(text.length <= 16_384)
            val json = JSONObject(text)
            val entries = json.optJSONArray("bindings")
            if (entries == null) {
                val single = TurnBindingConfig.parse(text)
                return ProfileTurnBindings(single.provider, listOf(single))
            }
            require(entries.length() in 1..TRANSPORT_SERVICES.size)
            val derived = json.optJSONArray("derived_providers")?.let { items ->
                (0 until items.length()).mapTo(mutableSetOf()) { items.getString(it) }
            }
            return ProfileTurnBindings(json.getString("selected"), List(entries.length()) {
                TurnBindingConfig.parse(entries.getJSONObject(it).toString())
            }, json.optBoolean("default_tunnel"), json.optBoolean("server_selected", true), derived)
        }
    }
}

private fun deriveProfileBindings(profile: ConnectionProfile, peer: String, provider: String): ProfileTurnBindings? {
    val password = profile.password.takeIf(String::isNotBlank) ?: return null
    val host = PeerAddress.host(peer).removeSurrounding("[", "]")
    val address = if (':' in host) "[$host]" else host
    val access = runCatching { JSONObject(profile.serverAccess) }.getOrNull()
    val apiPort = access?.optInt("bp", BINDING_PORT)?.takeIf { it in 1..65535 } ?: BINDING_PORT
    val pin = access?.optString("pin")?.takeIf { it.startsWith("sha256/") }
        ?: error("Обновите ссылку профиля: для серверной привязки нужен отпечаток сертификата.")
    val dnsDomain = access.optString("dns")
    val dnsKey = access.optString("dk")
    val relayUrl = access.optString("relay")
    val beaconUrl = access.optString("burl")
    val beaconKey = access.optString("bk")
    val grants = TRANSPORT_SERVICES.map { id ->
        TurnBindingConfig.parse(JSONObject().put("provider", id).put("peer", peer)
            .put("url", "https://$address:$apiPort/api/turn-binding").put("grant", bindingKey(id, password))
            .put("workers", if (id == "max") PersonalMax.MAX_WORKERS else SettingsStore.VK_ACCOUNT_MAX_WORKERS)
            .put("pin", pin).put("dns", dnsDomain).put("dk", dnsKey)
            .apply {
                if (relayUrl.isNotBlank()) put("relay", relayUrl)
                if (beaconUrl.isNotBlank()) put("burl", beaconUrl)
                if (beaconKey.isNotBlank()) put("bk", beaconKey)
            }.toString())
    }
    return ProfileTurnBindings(provider, grants, serverSelected = false, derivedProviders = TRANSPORT_SERVICES.toSet())
}

/**
 * Провайдеры серверной привязки, явно указанные в serverAccess ("bound").
 * null — старая ссылка без поля "bound".
 */
internal fun serverAccessBoundProviders(serverAccess: String): Set<String>? {
    if (serverAccess.isBlank()) return null
    val access = runCatching { JSONObject(serverAccess) }.getOrNull() ?: return null
    if (!access.has("bound")) return null
    val array = access.optJSONArray("bound") ?: return emptySet()
    return buildSet {
        for (i in 0 until array.length()) {
            array.optString(i).takeIf { it in TRANSPORT_SERVICES }?.let(::add)
        }
    }
}

/**
 * Выбор провайдера с учётом привязанных на сервере аккаунтов. Если в ссылке известен список
 * привязанных (bound) и выбранный сервис в него не входит, берётся сервис по умолчанию сервера
 * (prov), иначе первый привязанный. Без списка bound выбор не меняется.
 */
internal fun resolveBoundProvider(requested: String, serverAccess: String): String {
    val bound = serverAccessBoundProviders(serverAccess)
    if (bound.isNullOrEmpty()) return requested
    if (providerFits(requested, bound)) return requested
    // Один из трёх сервисов отвязали: режим продолжает работать на двух оставшихся.
    if (requested == PROVIDER_ALL && providerFits(PROVIDER_BOTH, bound)) return PROVIDER_BOTH
    val prov = runCatching { JSONObject(serverAccess).optString("prov") }.getOrDefault("")
    if (isTransportProvider(prov) && providerFits(prov, bound)) return prov
    return sortServices(bound).first()
}

/** Нужно ли автоматически включать «Серверную привязку» при первом импорте ссылки с serverAccess. */
internal fun shouldAutoSelectServerBinding(serverAccess: String): Boolean {
    if (serverAccess.isBlank()) return false
    val access = runCatching { JSONObject(serverAccess) }.getOrNull() ?: return false
    // Серверная привязка работает и по прямому pinned HTTPS (без MDTT), и через MDTT.
    if (!access.optString("pin").startsWith("sha256/")) return false
    if (access.optInt("auto", 0) == 1) return true
    val bound = serverAccessBoundProviders(serverAccess)
    if (bound != null) return bound.isNotEmpty()
    // Старые ссылки без "bound": включаем привязку только если сервер явно указал сервис по умолчанию.
    return isTransportProvider(access.optString("prov"))
}

/**
 * Провайдеры привязанного серверного аккаунта для отображения в UI (индикатор и подпись).
 * Пустой список — у конфига нет привязанного серверного аккаунта.
 */
internal fun displayBoundProviders(serverAccess: String, stored: ProfileTurnBindings?): List<String> {
    val explicitGrants = if (stored != null && stored.derivedProviders != null) {
        stored.grants.filter { it.provider !in stored.derivedProviders }.map { it.provider }
    } else {
        emptyList()
    }
    val declared = serverAccessBoundProviders(serverAccess)
    val providers = when {
        declared != null -> declared + explicitGrants
        explicitGrants.isNotEmpty() -> explicitGrants
        stored != null && stored.serverSelected -> {
            val prov = runCatching { JSONObject(serverAccess).optString("prov") }.getOrNull()
                ?.takeIf(::isTransportProvider)
            when {
                prov != null -> providerServices(prov)
                stored.derivedProviders == null -> stored.grants.map { it.provider }
                // Ключи выведены из пароля сразу для всех сервисов, а сервер ещё не назвал свой:
                // показывать VK наугад нельзя.
                else -> emptyList()
            }
        }
        else -> emptyList()
    }
    return sortServices(providers)
}

/**
 * Сервисы, через которые конфиг работает сейчас, для значков у профиля. Привязаны могут быть
 * и VK, и MAX, и OK, а выбран один: тогда виден только он. Пустой список — сервис неизвестен.
 */
internal fun displayActiveProviders(serverAccess: String, stored: ProfileTurnBindings?, preferred: String?): List<String> {
    val bound = displayBoundProviders(serverAccess, stored)
    if (bound.isEmpty() || stored?.serverSelected == false) return bound
    val prov = runCatching { JSONObject(serverAccess).optString("prov") }.getOrDefault("").takeIf(::isTransportProvider)
    val wanted = listOfNotNull(preferred, prov).firstOrNull { providerFits(it, bound) } ?: return bound
    return providerServices(wanted, bound)
}

/** Данные доступа с сервисом конфига и списком привязанных аккаунтов, полученными от сервера. */
internal fun serverAccessWithService(serverAccess: String, provider: String, bound: Collection<String>): String {
    val access = runCatching { JSONObject(serverAccess) }.getOrNull() ?: return serverAccess
    val services = sortServices(bound)
    val service = provider.takeIf { isTransportProvider(it) && (services.isEmpty() || providerFits(it, services)) }
        ?: services.firstOrNull() ?: return serverAccess
    access.put("prov", service)
    if (services.isNotEmpty()) access.put("bound", JSONArray(services))
    return access.toString()
}

/**
 * Старая ссылка не называет сервис. При повторном импорте уже известный сервис конфига
 * остаётся, иначе до ответа сервера его пришлось бы угадывать.
 */
internal fun keepKnownService(incoming: String, saved: String): String {
    val next = runCatching { JSONObject(incoming) }.getOrNull() ?: return incoming
    if (next.optInt("auto", 0) != 1 || next.has("prov") || next.has("bound")) return incoming
    val known = runCatching { JSONObject(saved) }.getOrNull() ?: return incoming
    for (field in listOf("prov", "bound")) known.opt(field)?.let { next.put(field, it) }
    return next.toString()
}

/** Выбор телефона [mode] отличается от последнего известного сервиса сервера. */
internal fun serviceChosenOnPhone(mode: String, serverAccess: String): Boolean {
    val server = runCatching { JSONObject(serverAccess).optString("prov") }.getOrDefault("")
    return isTransportProvider(server) && server != mode
}

/** An explicit own-account choice must survive server-access refreshes. */
internal fun shouldAdoptServerProvider(options: ProfileTurnBindings?): Boolean =
    options == null || options.serverSelected

internal class TurnBindings(context: Context) {
    private val app = context.applicationContext
    private val values = context.applicationContext.getSharedPreferences("server_turn_bindings", Context.MODE_PRIVATE)
    private val secrets = SecureStringStore(context)
    private val profiles = ProfilesStore(context)
    private val settings = SettingsStore(context)

    /**
     * Реальный провайдер подключения: выбор пользователя, но только из тех, что действительно
     * привязаны на сервере. Если выбранный VK/MAX/OK не привязан, берётся сервис по умолчанию
     * сервера или первый привязанный, чтобы в логах и в работе всегда был один и тот же сервис.
     */
    suspend fun providerForProfile(profileId: String, peer: String): String {
        val stored = runCatching { storedOptions(profileId, peer) }.getOrNull()
        val requested = settings.transportProvider(profileId).first() ?: stored?.selected ?: "vk"
        if (stored != null && !stored.serverSelected) return requested
        val access = runCatching { profiles.getProfileOnce(profileId)?.serverAccess.orEmpty() }.getOrDefault("")
        return resolveBoundProvider(requested, access)
    }

    /**
     * Лечит отсутствующую запись серверной привязки: ссылка конфига уже содержит
     * данные доступа, но запись не была создана при импорте (или была удалена) —
     * без неё подключение падает в «свой аккаунт» и просит вход в VK/MAX вручную,
     * хотя аккаунт привязан на сервере. Вызывается при подключении и при открытии
     * экрана «Транспорт»; осознанный выбор «Свой аккаунт» (запись есть,
     * serverSelected = false) не трогается.
     */
    suspend fun healStoredBinding(profileId: String, peer: String) {
        if (profileId.isBlank() || peer.isBlank()) return
        val existing = runCatching { storedOptions(profileId, peer) }.getOrNull()
        if (existing != null) {
            completeDerivedGrants(profileId, peer, existing)
            return
        }
        val profile = runCatching { profiles.getProfileOnce(profileId) }.getOrNull() ?: return
        if (profile.peer != peer || profile.serverAccess.isBlank()) return
        runCatching { adoptServerAccess(profileId) }
    }

    /**
     * Старые записи привязки содержат только VK/MAX. Добавляет недостающие серверные
     * гранты (OK, WB), чтобы выбранный сервис, проверка привязки и запасной сервис работали.
     */
    private suspend fun completeDerivedGrants(profileId: String, peer: String, existing: ProfileTurnBindings) {
        if (!existing.serverSelected || existing.grants.size >= TRANSPORT_SERVICES.size) return
        val derived = runCatching { derivedOptions(profileId, peer) }.getOrNull() ?: return
        val have = existing.grants.map { it.provider }.toSet()
        val extra = derived.grants.filter { it.provider !in have && it.peer == existing.active.peer }
        if (extra.isEmpty()) return
        val managed = (existing.derivedProviders ?: existing.grants.map { it.provider }.toSet()) + extra.map { it.provider }
        runCatching {
            val merged = existing.copy(grants = existing.grants + extra, derivedProviders = managed)
            profiles.updateBinding(profileId, secrets.encrypt(merged.encode()))
        }
    }

    suspend fun forProfile(profileId: String, peer: String): TurnBindingConfig? {
        healStoredBinding(profileId, peer)
        val saved = storedOptions(profileId, peer)
        val requested = settings.transportProvider(profileId).first() ?: saved?.selected ?: "vk"
        if (saved?.serverSelected == true) {
            val access = runCatching { profiles.getProfileOnce(profileId)?.serverAccess.orEmpty() }.getOrDefault("")
            val provider = resolveBoundProvider(requested, access)
            val chosen = saved.grantFor(provider, serverAccessBoundProviders(access)?.ifEmpty { null } ?: TRANSPORT_SERVICES)
                ?: saved.active
            return chosen.also {
                requirePeer(it, peer)
            }
        }
        return if (requested == "max" && PersonalMax(app).group() == null) ownMax(profileId, peer) else null
    }

    /** На телефоне выбран не тот сервис, что на сервере: ядро не должно переходить за сервером само. */
    suspend fun isPinned(profileId: String, mode: String): Boolean {
        val access = runCatching { profiles.getProfileOnce(profileId)?.serverAccess.orEmpty() }.getOrDefault("")
        return serviceChosenOnPhone(mode, access)
    }

    /**
     * Остальные гранты того же профиля. С ними go_client бесшовно переходит за сервером и
     * берёт воркеры сразу у нескольких сервисов. Первыми идут сервисы выбранного режима,
     * затем сервис по умолчанию сервера и остальные привязанные.
     */
    suspend fun alternatesForProfile(profileId: String, peer: String, active: TurnBindingConfig): List<TurnBindingConfig> {
        val saved = runCatching { storedOptions(profileId, peer) }.getOrNull()
        val derived = runCatching { derivedOptions(profileId, peer) }.getOrNull()
        val candidates = (saved?.grants.orEmpty() + derived?.grants.orEmpty())
            .filter { it.peer == peer && it.provider != active.provider }
            .distinctBy { it.provider }
        if (candidates.isEmpty()) return emptyList()
        val access = runCatching { profiles.getProfileOnce(profileId)?.serverAccess.orEmpty() }.getOrDefault("")
        val requested = settings.transportProvider(profileId).first() ?: saved?.selected ?: "vk"
        val bound = serverAccessBoundProviders(access)?.takeIf { it.isNotEmpty() } ?: TRANSPORT_SERVICES
        val mode = resolveBoundProvider(requested, access)
        val order = providerServices(mode, bound) +
            runCatching { JSONObject(access).optString("prov") }.getOrDefault("") +
            sortServices(bound) + TRANSPORT_SERVICES
        return order.distinct().mapNotNull { wanted -> candidates.firstOrNull { it.provider == wanted } }
    }

    fun ownMax(profileId: String, peer: String): TurnBindingConfig? = values.getString("own-max:$profileId", null)?.let {
        TurnBindingConfig.parse(checkNotNull(secrets.decrypt(it))).takeIf { config -> config.peer == peer }
    }

    suspend fun options(profileId: String, peer: String): ProfileTurnBindings? =
        storedOptions(profileId, peer)?.also { requirePeer(it.active, peer) }

    private fun requirePeer(config: TurnBindingConfig, peer: String) {
        check(config.peer == peer) { "У привязки другой адрес или порт подключения." }
    }

    suspend fun storedOptions(profileId: String, peer: String): ProfileTurnBindings? {
        if (profileId.isBlank()) return null
        val encrypted = profiles.encryptedBinding(profileId) ?: values.getString("profile:$profileId", null)
        if (encrypted == null) {
            check(!values.contains(peer)) { "Переимпортируйте прежнюю серверную привязку в этот профиль." }
            return null
        }
        val plain = checkNotNull(secrets.decrypt(encrypted)) { "Ключ привязки недоступен. Импортируйте его снова." }
        return ProfileTurnBindings.parse(plain)
    }

    suspend fun save(profileId: String, peer: String, text: String, expectedProvider: String): TurnBindingConfig {
        val config = TurnBindingConfig.parse(text)
        require(profileId.isNotBlank() && config.provider == expectedProvider && config.peer == peer)
        val previous = runCatching { options(profileId, peer) }.getOrNull()
        val grants = previous?.grants.orEmpty().filterNot { it.provider == config.provider } + config
        val derived = profiles.getProfileOnce(profileId)?.let { previous?.managedProviders(it) }.orEmpty()
        profiles.updateBinding(profileId, secrets.encrypt(ProfileTurnBindings(config.provider, grants,
            previous?.defaultTunnel == true, derivedProviders = derived - config.provider).encode()))
        values.edit().remove("profile:$profileId").remove(peer).apply()
        return config
    }

    suspend fun select(profileId: String, peer: String, provider: String): Boolean {
        val options = options(profileId, peer) ?: return false
        if (!options.supportsProvider(provider)) return false
        profiles.updateBinding(profileId, secrets.encrypt(options.copy(selected = provider, serverSelected = true).encode()))
        return true
    }

    suspend fun selectSource(profileId: String, peer: String, useServer: Boolean): Boolean {
        val stored = runCatching { storedOptions(profileId, peer) }.getOrNull()
        // Серверная привязка всегда берётся по паролю конфига: старые ключи из ссылок заменяются.
        // Выбор «Свой аккаунт» сохраняется всегда, иначе при подключении запись серверной привязки
        // создалась бы автоматически и подключение пошло бы через сервер.
        val saved = if (useServer) derivedOptions(profileId, peer) ?: return false
        else stored ?: derivedOptions(profileId, peer) ?: return true
        if (useServer) requirePeer(saved.active, peer)
        profiles.updateBinding(profileId, secrets.encrypt(saved.copy(serverSelected = useServer).encode()))
        return true
    }

    /**
     * Сервис по умолчанию из ссылки применяется при импорте и когда сервер его сменил.
     * Первый импорт включает серверную привязку только если в ссылке реально привязан аккаунт (VK/MAX)
     * и настроен MDTT; уже настроенную привязку не трогает.
     */
    suspend fun adoptServerAccess(profileId: String) {
        val profile = profiles.getProfileOnce(profileId) ?: return
        val access = runCatching { JSONObject(profile.serverAccess) }.getOrNull() ?: return
        val bound = serverAccessBoundProviders(profile.serverAccess)
        val provider = access.optString("prov").takeIf(::isTransportProvider)
            ?.takeIf { bound == null || providerFits(it, bound) }
            ?: bound?.let(::sortServices)?.firstOrNull()
        val encrypted = profiles.encryptedBinding(profileId)
        val stored = encrypted?.let {
            runCatching { secrets.decrypt(it)?.let(ProfileTurnBindings::parse) }.getOrNull()
        }
        // Если пользователь явно выбрал «Свой аккаунт», серверная ссылка не должна
        // менять провайдера и переводить подключение в личный MAX/VK вход. Для
        // серверной привязки обновление по-прежнему применяется.
        if (shouldAdoptServerProvider(stored)) provider?.let { settings.adoptServerProvider(profileId, it) }
        if (encrypted != null) {
            if (stored != null && stored.serverSelected && provider != null &&
                stored.selected != provider && stored.supportsProvider(provider)) {
                profiles.updateBinding(profileId, secrets.encrypt(stored.copy(selected = provider).encode()))
            }
            return
        }
        if (!shouldAutoSelectServerBinding(profile.serverAccess)) return
        val options = derivedOptions(profileId, profile.peer) ?: return
        val selectedProv = provider?.takeIf { options.supportsProvider(it) } ?: options.selected
        profiles.initDerivedBinding(profile, secrets.encrypt(options.copy(selected = selectedProv, serverSelected = true).encode()))
    }

    /**
     * Применяет смену сервиса и списка привязок, пришедшую с сервера. Возвращает true, если
     * работающему подключению нужен другой сервис. Одна перемена приходит и по туннелю, и
     * ответом API, поэтому вызовы идут по очереди: второй увидит её уже применённой.
     */
    suspend fun syncFromServer(profileId: String, defaultProvider: String, boundProviders: List<String>): Boolean =
        syncLock.withLock { applyServerState(profileId, defaultProvider, boundProviders) }

    private suspend fun applyServerState(profileId: String, defaultProvider: String, boundProviders: List<String>): Boolean {
        if (profileId.isBlank()) return false
        val profile = profiles.getProfileOnce(profileId) ?: return false
        val validBound = sortServices(boundProviders)
        val previousProv = settings.transportProvider(profileId).first()
            ?: runCatching { storedOptions(profileId, profile.peer)?.selected }.getOrNull()
        val validProv = defaultProvider.takeIf { it in TRANSPORT_SERVICES || isMultiProvider(it) && providerFits(it, validBound) }
            // Сервер сервис не выбирал: выбор телефона остаётся, пока его аккаунт привязан.
            ?: previousProv?.takeIf { defaultProvider.isEmpty() && providerFits(it, validBound) }
            ?: validBound.firstOrNull() ?: return false
        val previousBound = serverAccessBoundProviders(profile.serverAccess)?.takeIf { it.isNotEmpty() }
        val access = runCatching {
            if (profile.serverAccess.isNotBlank()) JSONObject(profile.serverAccess) else JSONObject()
        }.getOrDefault(JSONObject())
        access.put("prov", validProv)
        if (validBound.isNotEmpty()) {
            access.put("bound", JSONArray(validBound))
        }
        val nextAccess = access.toString()
        if (nextAccess != profile.serverAccess && profile.serverAccess.isNotBlank()) {
            profiles.saveProfile(profile.copy(serverAccess = nextAccess), fromSubscriptionSync = true)
        }
        val stored = runCatching { storedOptions(profileId, profile.peer) }.getOrNull()
        if (!shouldAdoptServerProvider(stored)) return false
        settings.adoptServerProvider(profileId, validProv)
        if (stored != null && stored.supportsProvider(validProv) && stored.selected != validProv) {
            profiles.updateBinding(profileId, secrets.encrypt(stored.copy(selected = validProv).encode()))
        }
        // Выбор, сделанный на телефоне, действует, пока сервер не сменил свой.
        val current = settings.transportProvider(profileId).first() ?: validProv
        if (previousProv != null && previousProv != current) return true
        // Режим тот же («два сервиса»), но пара другая: VK + MAX стало VK + OK.
        return previousBound != null && validBound.isNotEmpty() &&
            providerServices(current, previousBound) != providerServices(current, validBound)
    }

    /** Новый домен MDTT от сервера: в данных доступа конфига и в сохранённой привязке. */
    suspend fun followDnsDomain(profileId: String, source: TurnBindingConfig, domain: String) {
        require(domain.length <= 120 && domain.matches(TurnBindingConfig.DNS_DOMAIN))
        profiles.followBindingDomain(profileId, source, domain)
    }

    /** Серверная привязка из обычной ссылки конфига: ключ выводится из пароля, сервер решает, какой аккаунт выдать. */
    private suspend fun derivedOptions(profileId: String, peer: String): ProfileTurnBindings? {
        val profile = profiles.getProfileOnce(profileId) ?: return null
        val provider = settings.transportProvider(profileId).first() ?: "vk"
        return deriveProfileBindings(profile, peer, provider)
    }

    suspend fun remove(profileId: String, peer: String) {
        check(values.edit().remove("profile:$profileId").remove(peer).commit())
        profiles.updateBinding(profileId, null)
    }

    suspend fun hasBinding(profileId: String, peer: String): Boolean =
        profiles.encryptedBinding(profileId) != null || values.contains("profile:$profileId") || values.contains(peer)

    private companion object {
        val syncLock = Mutex()
    }
}
