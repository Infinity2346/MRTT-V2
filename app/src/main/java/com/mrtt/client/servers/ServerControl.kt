package com.mrtt.client.servers

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

internal data class ClientDevice(
    val id: String,
    val name: String,
    val ip: String,
    val lastSeen: Long,
    val online: Boolean,
)

internal data class ServerClient(
    val password: String,
    val name: String,
    val up: Long,
    val down: Long,
    val expires: Long,
    val active: Boolean,
    val activeSessions: Int,
    val ip: String,
    val vkHashes: String,
    val vkToken: Boolean,
    val peerPort: Int,
    val localPort: Int,
    val groupId: String,
    val routingRuleId: String,
    val link: String,
    val workers: Int,
    val maxDevices: Int,
    val devices: List<ClientDevice>,
    val transport: String = "",
    val linkRoomOff: Boolean = false,
    val exit: String = "",
) {
    val isOwner: Boolean get() = ip == OWNER_TUNNEL_IP && expires == 0L && groupId.isEmpty() && name == "Владелец"
}

internal data class ServerExit(val id: String, val name: String, val host: String, val table: Int, val remotePassword: String = "")

internal const val EXIT_DIRECT = "direct"
internal const val EXIT_PRIORITY_CONFIG = "config"

internal data class ServerGroup(
    val id: String,
    val name: String,
    val routingRuleId: String,
    val memberCount: Int,
    val up: Long,
    val down: Long,
    val activeSessions: Int,
)

internal data class RoutingRuleData(
    val id: String = "",
    val name: String = "",
    val appsWhitelist: Boolean = false,
    val packages: List<String> = emptyList(),
    val templateDomains: Boolean = false,
    val domainsWhitelist: Boolean = false,
    val domains: List<String> = emptyList(),
    val ipWhitelist: Boolean = false,
    val ips: List<String> = emptyList(),
    val groups: List<String> = emptyList(),
    val clients: List<String> = emptyList(),
)

internal data class ProxyProfile(
    val id: String = "",
    val name: String = "",
    val port: Int = 45000,
    val username: String = "",
    val password: String = "",
)

internal data class ProxyState(
    val activeId: String,
    val profiles: List<ProxyProfile>,
    val routeActive: Boolean,
    val portListening: Boolean,
    val healthError: String,
)

internal data class ServerSettings(
    val mainPassword: String = "",
    val dnsProvider: String = "yandex",
    val dnsPrimary: String = "",
    val dnsSecondary: String = "",
    val autoRestartHours: Int = 0,
    val vkToken: String = "",
    val vkHashes: String = "",
    val jitsiRoom: String = "",
    val jitsiSeats: Int = 6,
    val restartRequired: Boolean = false,
    val exits: List<ServerExit> = emptyList(),
    val defaultExit: String = "",
    val exitPriority: String = "",
)

internal const val OWNER_TUNNEL_IP = "10.66.67.2"

internal val DNS_PROVIDER_ADDRESSES = mapOf(
    "cloudflare" to ("1.1.1.1" to "1.0.0.1"),
    "google" to ("8.8.8.8" to "8.8.4.4"),
    "quad9" to ("9.9.9.9" to "149.112.112.112"),
    "controld" to ("76.76.2.0" to "76.76.10.0"),
    "dnssb" to ("185.222.222.222" to "45.11.45.11"),
    "opendns" to ("208.67.222.222" to "208.67.220.220"),
    "adguard" to ("94.140.14.14" to "94.140.15.14"),
    "yandex" to ("77.88.8.8" to "77.88.8.1"),
)

internal val DNS_PROVIDERS = listOf(
    "cloudflare" to "Cloudflare (1.1.1.1)",
    "google" to "Google (8.8.8.8)",
    "quad9" to "Quad9 (9.9.9.9)",
    "controld" to "Control D (76.76.2.0)",
    "dnssb" to "DNS.SB (185.222.222.222)",
    "opendns" to "OpenDNS (208.67.222.222)",
    "adguard" to "AdGuard (94.140.14.14)",
    "yandex" to "Yandex DNS (77.88.8.8)",
    "custom" to "Ручной DNS",
)

internal class ServerControl(context: Context, server: VpsServer) {
    private val api = ServerApi(context, server)

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    suspend fun clients(): List<ServerClient> = api.getArray("/api/clients").objects().map(::parseClient)

    suspend fun createClient(
        name: String,
        groupId: String,
        days: Int,
        workers: Int,
        maxDevices: Int,
        vkHashes: String,
        vkToken: Boolean,
        transport: String,
        linkRoomOff: Boolean,
        exit: String,
    ) {
        api.post(
            "/api/clients",
            JSONObject()
                .put("name", name)
                .put("group_id", groupId)
                .put("days", days)
                .put("hash", if (vkToken) "" else vkHashes)
                .put("vk_token", vkToken)
                .put("workers", workers)
                .put("max_devices", maxDevices)
                .put("transport", transport)
                .put("link_room_off", linkRoomOff)
                .put("exit", exit),
        )
    }

    suspend fun updateClient(
        client: ServerClient,
        name: String,
        groupId: String,
        days: Int,
        workers: Int,
        maxDevices: Int,
        vkHashes: String,
        vkToken: Boolean,
        transport: String,
        linkRoomOff: Boolean,
        exit: String,
    ) {
        api.post(
            "/api/clients/${enc(client.password)}",
            JSONObject()
                .put("name", name)
                .put("group_id", groupId)
                .put("days", days)
                .put("hash", if (vkToken) "" else vkHashes)
                .put("vk_token", vkToken)
                .put("peer_port", client.peerPort)
                .put("local_port", client.localPort)
                .put("workers", workers)
                .put("max_devices", maxDevices)
                .put("transport", transport)
                .put("link_room_off", linkRoomOff)
                .put("exit", exit),
        )
    }

    suspend fun toggleClient(password: String) = api.post("/api/clients/${enc(password)}/toggle")
    suspend fun deleteClient(password: String) = api.delete("/api/clients/${enc(password)}")
    suspend fun extendClient(password: String) = api.post("/api/clients/${enc(password)}/extend", JSONObject().put("days", 30))
    suspend fun resetTraffic(password: String) = api.post("/api/clients/${enc(password)}/reset-traffic")
    suspend fun unbindDevice(password: String, deviceId: String) =
        api.post("/api/clients/${enc(password)}/unbind?device=${enc(deviceId)}")

    suspend fun batch(action: String, passwords: Collection<String>, extra: JSONObject.() -> Unit = {}) {
        val body = JSONObject().put("passwords", JSONArray(passwords)).apply(extra)
        api.post("/api/clients/batch-$action", body)
    }

    suspend fun groups(): List<ServerGroup> = api.getArray("/api/groups").objects().map {
        ServerGroup(
            id = it.optString("id"),
            name = it.optString("name"),
            routingRuleId = it.optString("routing_rule_id"),
            memberCount = it.optInt("member_count"),
            up = it.optLong("up"),
            down = it.optLong("down"),
            activeSessions = it.optInt("active_sessions"),
        )
    }

    suspend fun createGroup(name: String) = api.post("/api/groups", JSONObject().put("name", name))
    suspend fun updateGroup(id: String, name: String, routingRuleId: String) =
        api.put("/api/groups/${enc(id)}", JSONObject().put("name", name).put("routing_rule_id", routingRuleId))
    suspend fun deleteGroup(id: String) = api.delete("/api/groups/${enc(id)}")

    suspend fun routingRules(): List<RoutingRuleData> = api.getArray("/api/routing-rules").objects().map {
        RoutingRuleData(
            id = it.optString("id"),
            name = it.optString("name"),
            appsWhitelist = it.optBoolean("is_whitelist"),
            packages = it.optJSONArray("packages").strings(),
            templateDomains = it.optBoolean("template_domains"),
            domainsWhitelist = it.optBoolean("domains_is_whitelist"),
            domains = it.optJSONArray("direct_domains").strings(),
            ipWhitelist = it.optBoolean("ip_is_whitelist"),
            ips = it.optJSONArray("ips").strings(),
            groups = it.optJSONArray("assigned_groups").strings(),
            clients = it.optJSONArray("assigned_clients").strings(),
        )
    }

    suspend fun saveRoutingRule(rule: RoutingRuleData) {
        val body = JSONObject()
            .put("name", rule.name)
            .put("is_whitelist", rule.appsWhitelist)
            .put("packages", JSONArray(rule.packages))
            .put("template_domains", rule.templateDomains)
            .put("domains_is_whitelist", rule.domainsWhitelist)
            .put("direct_domains", JSONArray(rule.domains))
            .put("ip_is_whitelist", rule.ipWhitelist)
            .put("ips", JSONArray(rule.ips))
            .put("assigned_groups", JSONArray(rule.groups))
            .put("assigned_clients", JSONArray(rule.clients))
        if (rule.id.isEmpty()) api.post("/api/routing-rules", body) else api.put("/api/routing-rules/${enc(rule.id)}", body)
    }

    suspend fun deleteRoutingRule(id: String) = api.delete("/api/routing-rules/${enc(id)}")

    suspend fun proxy(): ProxyState {
        val json = api.getObject("/api/local-proxy")
        return ProxyState(
            activeId = json.optString("active_profile_id"),
            profiles = json.optJSONArray("profiles").objects().map {
                ProxyProfile(
                    id = it.optString("id"),
                    name = it.optString("name"),
                    port = it.optInt("port", 45000),
                    username = it.optString("username"),
                    password = it.optString("password"),
                )
            },
            routeActive = json.optBoolean("route_active"),
            portListening = json.optBoolean("port_listening", true),
            healthError = json.optString("health_error").takeUnless { it == "null" }.orEmpty(),
        )
    }

    suspend fun saveProxy(profile: ProxyProfile) {
        val body = JSONObject()
            .put("name", profile.name)
            .put("port", profile.port)
            .put("username", profile.username)
            .put("password", profile.password)
        if (profile.id.isEmpty()) api.post("/api/local-proxy", body) else api.put("/api/local-proxy/profiles/${enc(profile.id)}", body)
    }

    suspend fun deleteProxy(id: String) = api.delete("/api/local-proxy/profiles/${enc(id)}")
    suspend fun activateProxy(id: String) = api.post("/api/local-proxy/activate/${enc(id)}")
    suspend fun deactivateProxy() = api.post("/api/local-proxy/deactivate")

    suspend fun settings(): ServerSettings {
        val json = api.getObject("/api/settings")
        val primary = json.optString("dns_primary").trim()
        val secondary = json.optString("dns_secondary").trim()
        val rawProvider = json.optString("dns_provider", "yandex").trim()
        val normalizedProvider = when {
            rawProvider != "custom" && DNS_PROVIDERS.any { it.first == rawProvider } -> rawProvider
            else -> DNS_PROVIDER_ADDRESSES.entries
                .firstOrNull { (_, pair) -> pair.first == primary && pair.second == secondary }
                ?.key
                ?: "custom"
        }
        return ServerSettings(
            mainPassword = json.optString("main_password"),
            dnsProvider = normalizedProvider,
            dnsPrimary = primary,
            dnsSecondary = secondary,
            autoRestartHours = json.optInt("auto_restart_interval_hours"),
            vkToken = json.optString("vk_token"),
            vkHashes = json.optString("vk_hashes"),
            jitsiRoom = json.optString("jitsi_room"),
            jitsiSeats = json.optInt("jitsi_seats", 6),
            restartRequired = json.optBoolean("restart_required"),
            exits = json.optJSONArray("exits").objects().map {
                ServerExit(it.optString("id"), it.optString("name"), it.optString("host"), it.optInt("table"), it.optString("remote_password"))
            },
            defaultExit = json.optString("default_exit"),
            exitPriority = json.optString("exit_priority"),
        )
    }

    suspend fun saveExits(exits: List<ServerExit>, defaultExit: String) {
        val list = org.json.JSONArray()
        exits.forEach {
            list.put(JSONObject().put("id", it.id).put("name", it.name).put("host", it.host).put("table", it.table).put("remote_password", it.remotePassword))
        }
        api.post("/api/settings", JSONObject().put("exits", list).put("default_exit", defaultExit))
    }

    suspend fun saveSettings(settings: ServerSettings) {
        fun buildBody(provider: String, primary: String, secondary: String) = JSONObject()
            .put("default_exit", settings.defaultExit)
            .put("exit_priority", settings.exitPriority)
            .put("main_password", settings.mainPassword)
            .put("dns_provider", provider)
            .put("auto_restart_interval_hours", settings.autoRestartHours)
            .put("vk_token", settings.vkToken)
            .put("vk_hashes", settings.vkHashes)
            .put("jitsi_room", settings.jitsiRoom)
            .put("jitsi_seats", settings.jitsiSeats)
            .apply {
                if (provider == "custom") {
                    put("dns_primary", primary)
                    put("dns_secondary", secondary)
                }
            }
        try {
            api.post("/api/settings", buildBody(settings.dnsProvider, settings.dnsPrimary, settings.dnsSecondary))
        } catch (e: Exception) {
            val fallbackIps = DNS_PROVIDER_ADDRESSES[settings.dnsProvider]
            if (fallbackIps != null && e.message?.contains("unknown DNS provider", ignoreCase = true) == true) {
                api.post("/api/settings", buildBody("custom", fallbackIps.first, fallbackIps.second))
            } else {
                throw e
            }
        }
    }

    suspend fun applyVkToAllClients(vkToken: String, vkHashes: String) = api.post(
        "/api/links/batch-vk",
        JSONObject().put("vk_token", vkToken).put("vk_hashes", vkHashes).put("apply_to_all_clients", true),
    )

    suspend fun links(): List<Pair<String, String>> = api.getArray("/api/links").objects()
        .map { it.optString("name") to it.optString("link") }
        .filter { it.second.isNotBlank() }

    suspend fun stats(): JSONObject = api.getObject("/api/stats")
    suspend fun logs(): JSONObject = api.getObject("/api/logs")
    suspend fun setLogging(active: Boolean) = api.post("/api/logs/toggle", JSONObject().put("active", active))
    suspend fun clearLogs() = api.post("/api/logs/clear")
    suspend fun exportConfig(): String = api.getText("/api/export")
    suspend fun importConfig(json: String) = api.request("POST", "/api/import", json)
    suspend fun reboot() = api.post("/api/reboot")
    suspend fun trimMemory() = api.post("/api/memory/trim")

    private fun parseClient(it: JSONObject) = ServerClient(
        password = it.optString("password"),
        name = it.optString("name"),
        up = it.optLong("up"),
        down = it.optLong("down"),
        expires = it.optLong("expires"),
        active = it.optBoolean("active"),
        activeSessions = it.optInt("active_sessions"),
        ip = it.optString("ip"),
        vkHashes = it.optString("vk_hashes"),
        vkToken = it.optBoolean("vk_token"),
        peerPort = it.optInt("peer_port"),
        localPort = it.optInt("local_port"),
        groupId = it.optString("group_id"),
        routingRuleId = it.optString("routing_rule_id"),
        link = it.optString("link"),
        workers = if (it.isNull("workers")) 0 else it.optInt("workers"),
        maxDevices = it.optInt("max_devices", 1),
        transport = it.optString("transport"),
        linkRoomOff = it.optBoolean("link_room_off"),
        exit = it.optString("exit"),
        devices = it.optJSONArray("devices").objects().map { device ->
            ClientDevice(
                id = device.optString("id"),
                name = device.optString("name"),
                ip = device.optString("ip"),
                lastSeen = device.optLong("last_seen"),
                online = device.optBoolean("online"),
            )
        },
    )
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }
