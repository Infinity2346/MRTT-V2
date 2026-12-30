package com.mrtt.client.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.AdminApiClient
import com.mrtt.client.PROVIDER_ALL
import com.mrtt.client.TRANSPORT_SERVICES
import com.mrtt.client.providerFits
import com.mrtt.client.LegacyMrttLink
import com.mrtt.client.MRTTColors
import com.mrtt.client.ManagedServer
import com.mrtt.client.PeerAddress
import com.mrtt.client.SecureStringStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private data class AccessSubscription(
    val id: String,
    val name: String,
    val sources: Set<String>,
    val accounts: Map<String, List<String>> = emptyMap(),
    val provider: String = "vk",
    val members: List<AdminApiClient.AdminPassword> = emptyList(),
    val enabled: Boolean = true,
    val legacy: Boolean = false,
    val groupId: String = "",
    val maxDevices: Int = 0,
    val expiresAt: Long? = null,
    val devices: List<String> = emptyList(),
    val phones: List<AdminApiClient.AdminDevice> = emptyList(),
    val admission: JSONObject? = null,
    val nodes: List<String> = emptyList(),
    val memberBindings: Map<String, Map<String, List<String>>> = emptyMap(),
)

private fun effectiveSubscriptionAccounts(
    subscription: AccessSubscription,
    extraMemberBindings: Map<String, Map<String, List<String>>> = emptyMap(),
): Map<String, Set<String>> {
    val merged = linkedMapOf<String, MutableSet<String>>()
    fun addList(provider: String, ids: List<String>) {
        if (provider !in TRANSPORT_SERVICES) return
        for (id in ids) {
            if (id.isNotBlank()) merged.getOrPut(provider) { linkedSetOf() }.add(id)
        }
    }
    val memberPasswords = subscription.members.mapTo(hashSetOf()) { it.password }
    val resolved = subscription.memberBindings + extraMemberBindings.filterKeys { it in memberPasswords }
    if (subscription.members.isNotEmpty() && resolved.size == subscription.members.size) {
        resolved.values.forEach { it.forEach(::addList) }
    } else {
        subscription.accounts.forEach(::addList)
        resolved.values.forEach { it.forEach(::addList) }
    }
    return merged
}

private fun JSONObject.multiStrings(multiName: String, singleName: String): Map<String, List<String>> {
    val multi = optJSONObject(multiName)
    if (multi != null) {
        return buildMap {
            val keys = multi.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val arr = multi.optJSONArray(key)
                if (arr != null) {
                    val ids = buildList {
                        for (i in 0 until arr.length()) {
                            val v = arr.optString(i, "")
                            if (v.isNotBlank()) add(v)
                        }
                    }.distinct()
                    if (ids.isNotEmpty()) put(key, ids)
                } else {
                    val v = multi.optString(key, "")
                    if (v.isNotBlank()) put(key, listOf(v))
                }
            }
        }
    }
    return optJSONObject(singleName)?.let { obj ->
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val v = obj.optString(key, "")
                if (v.isNotBlank()) put(key, listOf(v))
            }
        }
    }.orEmpty()
}

private suspend fun ManagedServer.subscriptions(body: JSONObject? = null): List<AccessSubscription> {
    AdminApiClient.configureServer(ip, apiPort, adminCertPin)
    val result = AdminApiClient.manage(ip, apiPort, adminApiToken, "/admin/subscriptions", body)
    val reply = when (result) {
        is AdminApiClient.Result.Success -> result.value
        is AdminApiClient.Result.Failure -> error(result.message)
    }.getJSONArray("subscriptions")
    return List(reply.length()) { index ->
        val item = reply.getJSONObject(index)
        val members = item.getJSONArray("members")
        val configs = List(members.length(), members::getJSONObject)
        val parsedMembers = configs.map(AdminApiClient::parsePassword)
        val memberBindings = parsedMembers.mapNotNull { member -> member.bindings?.let { member.password to it } }.toMap()
        AccessSubscription(item.getString("id"), item.getString("name"),
            configs.map { it.getString("source") }.toSet(), item.multiStrings("accounts_multi", "accounts"),
            item.optString("provider", "vk"), parsedMembers, item.getBoolean("enabled"),
            groupId = item.optString("group_id"), maxDevices = item.optInt("max_devices"),
            expiresAt = item.optLong("expires_at").takeUnless { item.isNull("expires_at") },
            devices = item.optJSONArray("devices").strings(),
            phones = AdminApiClient.parseDevices(item.optJSONArray("phones")),
            admission = item.optJSONObject("admission"), nodes = item.optJSONArray("nodes").strings(),
            memberBindings = memberBindings)
    }.sortedBy { it.name.lowercase() }
}

private fun JSONArray?.strings(): List<String> = this?.let { values -> List(values.length(), values::getString) }.orEmpty()

private fun ManagedServer.address(): String {
    val host = PeerAddress.host(ip).removeSurrounding("[", "]")
    return if (':' in host) "[$host]:$apiPort" else "$host:$apiPort"
}

private fun newAdmissionToken(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")

private suspend fun linkedSubscriptions(
    server: ManagedServer, servers: List<ManagedServer>, subscription: AccessSubscription,
): Map<ManagedServer, AccessSubscription> = coroutineScope {
    val peers = subscription.nodes.filter { it != server.address() }
    val calls = peers.map { address ->
        val node = servers.firstOrNull { it.address() == address } ?: error("VPS $address отсутствует в списке")
        async { node to node.subscriptions().firstOrNull { it.id == subscription.id } }
    }
    mapOf(server to subscription) + calls.map { it.await() }.mapNotNull { (node, fragment) ->
        fragment?.let { node to it }
    }.toMap()
}

internal suspend fun removeServerSubscriptions(deleted: ManagedServer, servers: List<ManagedServer>) {
    if (deleted.adminApiToken.isBlank()) return
    for (subscription in deleted.subscriptions()) {
        val remaining = linkedSubscriptions(deleted, servers, subscription).filterKeys { it.id != deleted.id }
            .filterValues { it.members.isNotEmpty() || it.admission?.optString("endpoint").orEmpty().isBlank() }
        val remainingAddresses = JSONArray(remaining.keys.map { it.address() })
        val authority = when {
            remaining.isEmpty() -> null
            subscription.admission?.optString("endpoint").orEmpty().isBlank() -> remaining.keys.first()
            else -> remaining.keys.firstOrNull { it.address() == subscription.admission?.optString("endpoint") }
        }
        if (authority != null) {
            val token = subscription.admission?.optString("token")?.takeIf { it.isNotBlank() } ?: newAdmissionToken()
            val deviceList = JSONArray(remaining.values.flatMap { it.devices }.plus(subscription.devices).distinct())
            val ordered = listOf(authority) + remaining.keys.filter { it.id != authority.id }
            for (node in ordered) {
                val admission = JSONObject().put("token", token)
                if (node.id != authority.id) admission.put("endpoint", authority.address()).put("pin", authority.adminCertPin)
                val mutation = subscription.request("admission").put("admission", admission).put("nodes", remainingAddresses)
                if (node.id == authority.id) mutation.put("admitted_devices", deviceList)
                node.subscriptions(mutation)
            }
        }
        deleted.subscriptions(subscription.request("delete"))
    }
}

private data class NodeProfiles(val server: ManagedServer, val profiles: List<AdminApiClient.AdminPassword>?, val error: String? = null)

private fun AccessSubscription.request(operation: String): JSONObject {
    val norm = normalizeAccountBindings(accounts)
    val singleObj = JSONObject()
    val multiObj = JSONObject()
    for ((prov, ids) in norm) {
        if (ids.isNotEmpty()) {
            singleObj.put(prov, ids.first())
            multiObj.put(prov, JSONArray(ids))
        }
    }
    return JSONObject()
        .put("op", operation).put("id", id).put("name", name).put("sources", JSONArray(sources.toList()))
        .put("accounts", singleObj).put("accounts_multi", multiObj).put("provider", provider).put("enabled", enabled)
        .put("group_id", groupId)
}

@Composable
internal fun AccessSubscriptions(server: ManagedServer, servers: List<ManagedServer>, profiles: List<AdminApiClient.AdminPassword>, exits: ExitState,
    createOnEntry: Boolean, onCreateOpened: () -> Unit, onChanged: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var subscriptions by remember(server.id) { mutableStateOf<List<AccessSubscription>?>(null) }
    var memberBindings by remember(server.id) { mutableStateOf<Map<String, Map<String, List<String>>>>(emptyMap()) }
    val allAccountLabels by ServerAccountLabels.flow().collectAsState()
    val accountLabels = allAccountLabels[server.id].orEmpty()
    var previousSubscriptions by remember(server.id) { mutableStateOf<List<AccessSubscription>>(emptyList()) }
    var editing by remember(server.id) { mutableStateOf<AccessSubscription?>(null) }
    var details by remember(server.id) { mutableStateOf<AccessSubscription?>(null) }
    var deleting by remember(server.id) { mutableStateOf<AccessSubscription?>(null) }
    var bulk by remember(server.id) { mutableStateOf(false) }
    var message by remember(server.id) { mutableStateOf("") }
    var saving by remember(server.id) { mutableStateOf(false) }
    val legacyStore = remember(context) {
        context.getSharedPreferences("managed_subscriptions", android.content.Context.MODE_PRIVATE)
    }

    fun perform(block: suspend () -> Unit) {
        if (saving) return
        saving = true
        message = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "Не удалось выполнить операцию." }
            finally { saving = false }
        }
    }

    suspend fun reloadSubscriptions(): List<AccessSubscription> {
        val list = server.subscriptions()
        subscriptions = list
        val apiMap = buildMap<String, Map<String, List<String>>> {
            list.forEach { putAll(it.memberBindings) }
        }
        val missing = list.flatMap { sub -> sub.members.filter { it.bindings == null }.map { it.password } }.distinct()
        val sshMap = if (missing.isNotEmpty()) {
            try { missing.zip(configBindings(context, server, missing)).toMap() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyMap() }
        } else emptyMap()
        memberBindings = apiMap + sshMap
        if (memberBindings.values.any { it.isNotEmpty() } || list.any { it.accounts.isNotEmpty() }) {
            runCatching { loadServerAccountLabels(context, server) }
                .onFailure { err -> if (err is CancellationException) throw err }
        }
        return list
    }

    suspend fun applyDefaults(node: ManagedServer, subscription: AccessSubscription) {
        // Не наследуем аккаунты исходных конфигов: если в подписке аккаунт не выбран,
        // участники подписки остаются без серверной привязки.
        val accounts = normalizeAccountBindings(subscription.accounts)
        val chosenProvider = if (accounts.isNotEmpty()) resolveChosenProvider(subscription.provider, accounts) else null
        for (entry in subscription.members) {
            val remaining = entry.expiresAt - System.currentTimeMillis() / 1000
            val days = if (entry.expiresAt == 0L) 365 else ((remaining + 86_399) / 86_400).coerceIn(1, 365).toInt()
            applyConfigBindingsAndDefault(
                context = context,
                server = node,
                password = entry.password,
                accounts = accounts,
                days = days,
                defaultProvider = chosenProvider,
                clearDefault = accounts.isEmpty(),
            )
        }
    }

    LaunchedEffect(server.id) {
        try {
            previousSubscriptions = withContext(Dispatchers.IO) {
                val saved = legacyStore.getString(server.id, null) ?: return@withContext emptyList()
                val items = JSONArray(checkNotNull(SecureStringStore(context).decrypt(saved)))
                List(items.length()) { index ->
                    val item = items.getJSONObject(index)
                    val members = item.getJSONArray("members")
                    val legacyAccounts = item.optJSONObject("accounts")?.let { obj ->
                        buildMap<String, List<String>> {
                            val keys = obj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                val v = obj.optString(k, "")
                                if (v.isNotBlank()) put(k, listOf(v))
                            }
                        }
                    }.orEmpty()
                    AccessSubscription(item.getString("id"), item.getString("name"),
                        List(members.length(), members::getString).toSet(), legacyAccounts,
                        item.optString("provider", "vk"), legacy = true)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = "Не удалось прочитать старые подписки." }
        try { reloadSubscriptions() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = e.message ?: "Не удалось загрузить подписки." }
    }
    LaunchedEffect(createOnEntry, subscriptions != null) {
        if (createOnEntry && subscriptions != null) {
            editing = AccessSubscription(UUID.randomUUID().toString(), "", emptySet())
            onCreateOpened()
        }
    }

    LazyColumn(modifier, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (message.isNotBlank()) item { Text(message, color = MaterialTheme.colorScheme.error) }
        if (subscriptions == null && message.isNotBlank()) item {
            OutlinedButton(onClick = { perform { reloadSubscriptions() } }) { Text("Повторить") }
        }
        if (!subscriptions.isNullOrEmpty()) item {
            OutlinedButton(enabled = !saving, onClick = { bulk = true }) { Text("Настройки всех подписок") }
        }
        val managed = subscriptions.orEmpty()
        items(managed + previousSubscriptions.filter { old -> managed.none { it.id == old.id } }, key = { it.id }) { subscription ->
            val boundAccounts = effectiveSubscriptionAccounts(subscription, memberBindings)
            val boundSummary = formatBoundAccountsSummary(boundAccounts, accountLabels)
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable(enabled = !subscription.legacy) { details = subscription }) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (boundAccounts.isNotEmpty()) {
                                ProviderIcons(boundAccounts.keys, counts = boundAccounts.mapValues { it.value.size })
                            }
                            Text(
                                subscription.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        Text(
                            if (subscription.legacy) "Переиздать с отдельными ключами"
                            else if (boundSummary.isNotEmpty()) "Конфигов · ${subscription.members.size} · $boundSummary"
                            else "Конфигов · ${subscription.members.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!subscription.legacy) Switch(subscription.enabled, enabled = !saving, onCheckedChange = { enabled ->
                        perform {
                            val fragments = linkedSubscriptions(server, servers, subscription)
                            for ((node, fragment) in fragments) node.subscriptions(fragment.copy(enabled = enabled).request("enable"))
                            reloadSubscriptions()
                            onChanged()
                        }
                    })
                    IconButton(enabled = !saving && subscriptions != null, onClick = { editing = subscription }) {
                        Icon(Icons.Filled.Edit, if (subscription.legacy) "Переиздать подписку" else "Редактировать подписку")
                    }
                    if (!subscription.legacy) IconButton(enabled = !saving, onClick = { deleting = subscription }) {
                        Icon(Icons.Filled.DeleteOutline, "Удалить подписку")
                    }
                }
            }
        }
        if (managed.isEmpty() && previousSubscriptions.isEmpty() && subscriptions != null) item { Text("Подписок пока нет") }
    }

    if (bulk) {
        var accounts by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
        var provider by remember { mutableStateOf(PROVIDER_ALL) }
        MrttDialog(onDismissRequest = { if (!saving) bulk = false }, title = { Text("Для всех подписок") },
            text = { AccountSlots(server, accounts, provider, !saving, { accounts = it }, { provider = it }) },
            confirmButton = {
                Button(enabled = !saving, onClick = {
                    perform {
                        for (subscription in subscriptions.orEmpty()) {
                            val fragments = linkedSubscriptions(server, servers, subscription)
                            for ((node, fragment) in fragments) {
                                val nextAccounts = if (node.id == server.id) normalizeAccountBindings(accounts) else fragment.accounts
                                val chosenProvider = resolveChosenProvider(provider, nextAccounts)
                                val updated = fragment.copy(accounts = nextAccounts, provider = chosenProvider)
                                applyDefaults(node, updated)
                                node.subscriptions(updated.request("defaults"))
                            }
                        }
                        reloadSubscriptions()
                        bulk = false
                        onChanged()
                    }
                }) { Text("Применить") }
            },
            dismissButton = { TextButton(enabled = !saving, onClick = { bulk = false }) { Text("Отмена") } })
    }

    editing?.let { initial ->
        key(initial.id) {
            var name by remember { mutableStateOf(initial.name) }
            var fragments by remember { mutableStateOf<Map<ManagedServer, AccessSubscription>?>(null) }
            var nodeProfiles by remember { mutableStateOf<List<NodeProfiles>>(emptyList()) }
            var selectedSources by remember { mutableStateOf(mapOf(server.id to initial.sources)) }
            var accountsByNode by remember { mutableStateOf(mapOf(server.id to initial.accounts)) }
            var accountNodeId by remember { mutableStateOf(server.id) }
            val candidatesByNode = (listOf(server) + servers.filter { it.id != server.id && it.adminApiToken.isNotBlank() })
            LaunchedEffect(initial.id, candidatesByNode) {
                try {
                    val current = linkedSubscriptions(server, servers, initial)
                    selectedSources = current.mapKeys { it.key.id }.mapValues { it.value.sources }
                    accountsByNode = current.mapKeys { it.key.id }.mapValues { it.value.accounts }
                    fragments = current
                    nodeProfiles = coroutineScope {
                        val queries = candidatesByNode.map { node ->
                            async {
                                if (node.id == server.id) NodeProfiles(node, profiles) else {
                                    AdminApiClient.configureServer(node.ip, node.apiPort, node.adminCertPin)
                                    when (val result = AdminApiClient.listPasswords(node.ip, node.apiPort, node.adminApiToken)) {
                                        is AdminApiClient.Result.Success -> NodeProfiles(node, result.value)
                                        is AdminApiClient.Result.Failure -> NodeProfiles(node, null, result.message)
                                    }
                                }
                            }
                        }
                        queries.map { it.await() }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "Не удалось загрузить список VPS" }
            }
            var provider by remember { mutableStateOf(initial.provider) }
            var exit by remember { mutableStateOf<String?>(null) }
            var deviceLimit by remember { mutableStateOf(initial.maxDevices.coerceAtLeast(0).toString()) }
            var daysInput by remember { mutableStateOf("") }
            val maxDevices = deviceLimit.trim().toIntOrNull()?.takeIf { it in 0..10000 }
            val days = daysInput.trim().toIntOrNull()?.takeIf { it in 0..365 }
            MrttDialog(onDismissRequest = { if (!saving) editing = null }, title = { Text("Подписка MRTT") }, text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it.take(100) }, Modifier.fillMaxWidth(),
                        label = { Text("Название") }, singleLine = true)
                    OutlinedTextField(deviceLimit, { value -> if (value.all(Char::isDigit)) deviceLimit = value.take(5) }, Modifier.fillMaxWidth(),
                        label = { Text("Лимит устройств подписки") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        supportingText = { Text("0 — без лимита устройств подписки") })
                    OutlinedTextField(daysInput, { daysInput = it.take(3) }, Modifier.fillMaxWidth(),
                        label = { Text("Срок действия, дней") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        supportingText = { Text(when (val expiry = initial.expiresAt) {
                            // Сервер не различает 0 и «нет срока» (effectiveExpiryLocked): срок
                            // берётся из профилей. Узлы подписки получают 0 от основного VPS.
                            null, 0L -> "0 — без собственного срока. Действуют сроки профилей"
                            else -> "До ${java.text.DateFormat.getDateInstance().format(java.util.Date(expiry * 1000))}. Пусто — сохранить"
                        }) })
                    if (initial.legacy) Text("Старые ссылки используют пароль исходного конфига. Раздайте новую ссылку после переиздания.")
                    if (candidatesByNode.size > 1) MrttChoice("Аккаунты подписки на VPS", accountNodeId,
                        candidatesByNode.map { it.id to "${it.name.ifBlank { "VPS" }} · ${it.ip}" },
                        enabled = !saving) { accountNodeId = it }
                    val accountNode = candidatesByNode.first { it.id == accountNodeId }
                    val selectedNodeAccounts = accountsByNode[accountNodeId].orEmpty()
                    key(accountNodeId) {
                        AccountSlots(accountNode, selectedNodeAccounts, provider, !saving,
                            { accountsByNode = accountsByNode + (accountNodeId to it) }, { provider = it })
                    }
                    val nodeFragment = fragments?.entries?.firstOrNull { it.key.id == accountNodeId }?.value
                    val liveNodeAccounts = nodeFragment?.let {
                        effectiveSubscriptionAccounts(it, if (accountNodeId == server.id) memberBindings else emptyMap())
                    }.orEmpty()
                    if (selectedNodeAccounts.isEmpty() && liveNodeAccounts.isNotEmpty()) {
                        val nodeLabels = allAccountLabels[accountNodeId].orEmpty()
                        Text(
                            "Сейчас у конфигов подписки есть привязка (${formatBoundAccountsSummary(liveNodeAccounts, nodeLabels)}). " +
                                "Сохранение без выбора аккаунта отвяжет её; чтобы оставить — выберите аккаунт выше.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (exits.exits.isNotEmpty()) {
                        MrttChoice("Каскад", exit ?: "keep", listOf("keep" to "Сохранить текущий",
                            "" to "Общий каскад сервера", EXIT_DIRECT to "Напрямую") + exits.exits.map { it.id to it.name },
                            enabled = !saving) { exit = it.takeUnless { value -> value == "keep" } }
                    }
                    Text("Профили подписки", style = MaterialTheme.typography.titleSmall)
                    if (nodeProfiles.isEmpty() && message.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    for (group in nodeProfiles) {
                        HorizontalDivider(Modifier.padding(top = 4.dp))
                        Text(group.server.name.ifBlank { "VPS" }, style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            ServerCountryFlag(group.server.country)
                            Text(group.server.ip, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val configured = selectedSources[group.server.id].orEmpty()
                        val available = group.profiles?.filter { !it.isDeactivated || it.password in configured }
                        if (available == null) Text(group.error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        else if (available.isEmpty()) Text("Нет доступных профилей", style = MaterialTheme.typography.bodySmall)
                        else for (profile in available) {
                            val selected = profile.password in configured
                            val toggle = { checked: Boolean ->
                                selectedSources = selectedSources + (group.server.id to if (checked) configured + profile.password
                                    else configured - profile.password)
                            }
                            Row(Modifier.fillMaxWidth().toggleable(selected, enabled = !saving, role = Role.Checkbox,
                                onValueChange = toggle), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(selected, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                                Column {
                                    Text(profile.label.ifBlank { "Профиль MRTT" })
                                    if (profile.maxDevices > 0 && initial.name !in profile.subscriptionSlots &&
                                        profile.deviceIds.size + profile.subscriptionSlots.size >= profile.maxDevices) {
                                        Text("Лимит устройств профиля заполнен", style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
                }
            }, confirmButton = {
                Button(enabled = !saving && name.isNotBlank() && maxDevices != null && fragments != null &&
                    (daysInput.isBlank() || days != null) && selectedSources.values.any { it.isNotEmpty() },
                    onClick = {
                    perform {
                        val current = checkNotNull(fragments)
                        val authorityAddress = initial.admission?.optString("endpoint").orEmpty()
                        val authority = if (authorityAddress.isBlank()) server
                            else current.keys.firstOrNull { it.address() == authorityAddress }
                                ?: error("VPS с устройствами подписки недоступен")
                        val nodes = listOf(authority) + candidatesByNode.filter { it.id != authority.id && !selectedSources[it.id].isNullOrEmpty() }
                        val isShared = initial.admission != null || nodes.size > 1
                        val token = if (isShared) initial.admission?.optString("token")?.takeIf { it.isNotBlank() }
                            ?: newAdmissionToken() else ""
                        var sharedExpiry: Long? = null
                        val sortedNodes = JSONArray(nodes.map { it.address() })
                        for (node in nodes) {
                            val old = current.entries.firstOrNull { it.key.id == node.id }?.value
                            val nodeAccounts = normalizeAccountBindings(accountsByNode[node.id].orEmpty())
                            val chosenProvider = resolveChosenProvider(provider, nodeAccounts)
                            val updated = (old ?: initial).copy(
                                name = name.trim(), sources = selectedSources[node.id].orEmpty(),
                                accounts = nodeAccounts, provider = chosenProvider,
                                groupId = old?.groupId.orEmpty(),
                            )
                            val mutation = updated.request("save").put("max_devices", maxDevices).put("nodes", sortedNodes)
                            if (isShared) {
                                val admission = JSONObject().put("token", token)
                                if (node.id != authority.id) admission.put("endpoint", authority.address()).put("pin", authority.adminCertPin)
                                mutation.put("admission", admission)
                            }
                            if (node.id == authority.id && days != null) mutation.put("days", days)
                            if (node.id != authority.id) sharedExpiry?.let { mutation.put("shared_expiry", it) }
                            val saved = node.subscriptions(mutation).first { it.id == initial.id }
                            if (node.id == authority.id) sharedExpiry = saved.expiresAt ?: 0L
                            applyDefaults(node, saved)
                            if (node.id == server.id && saved.members.isNotEmpty()) exit?.let {
                                setSubscriptionExit(context, node, saved.members.map { member -> member.password }, it)
                            }
                            if (initial.enabled != saved.enabled) node.subscriptions(saved.copy(enabled = initial.enabled).request("enable"))
                        }
                        for ((node, fragment) in current) {
                            if (nodes.none { it.id == node.id } && !fragment.legacy) node.subscriptions(fragment.request("delete"))
                        }
                        if (initial.legacy) {
                            withContext(Dispatchers.IO) {
                                val secrets = SecureStringStore(context)
                                val saved = legacyStore.getString(server.id, null)
                                if (saved != null) {
                                    val data = JSONArray(checkNotNull(secrets.decrypt(saved)))
                                    val remaining = JSONArray()
                                    for (index in 0 until data.length()) {
                                        val old = data.getJSONObject(index)
                                        if (old.getString("id") != initial.id) remaining.put(old)
                                    }
                                    check(legacyStore.edit().putString(server.id, secrets.encrypt(remaining.toString())).commit())
                                }
                            }
                            previousSubscriptions = previousSubscriptions.filterNot { it.id == initial.id }
                        }
                        reloadSubscriptions()
                        editing = null
                        onChanged()
                    }
                }) { Text("Сохранить") }
            }, dismissButton = { TextButton(enabled = !saving, onClick = { editing = null }) { Text("Отмена") } })
        }
    }

    deleting?.let { subscription ->
        MrttDialog(onDismissRequest = { if (!saving) deleting = null }, title = { Text("Удалить подписку?") },
            text = { Text("Сервер отзовёт все ключи подписки «${subscription.name}».") },
            confirmButton = { Button(enabled = !saving, onClick = {
                perform {
                    val fragments = linkedSubscriptions(server, servers, subscription)
                    for ((node, fragment) in fragments) node.subscriptions(fragment.request("delete"))
                    reloadSubscriptions()
                    deleting = null
                    onChanged()
                }
            }) { Text("Удалить") } },
            dismissButton = { TextButton(enabled = !saving, onClick = { deleting = null }) { Text("Отмена") } })
    }

    details?.let { subscription ->
        var fragments by remember(subscription.id) { mutableStateOf<Map<ManagedServer, AccessSubscription>?>(null) }
        var loadError by remember(subscription.id) { mutableStateOf("") }
        var providers by remember(subscription.id) { mutableStateOf<Map<ManagedServer, WorkerLimitState>>(emptyMap()) }
        var nodeBindings by remember(subscription.id) { mutableStateOf<Map<String, Map<String, Map<String, List<String>>>>>(emptyMap()) }
        LaunchedEffect(subscription.id) {
            try {
                val linked = linkedSubscriptions(server, servers, subscription)
                val loaded = coroutineScope {
                    val queries = linked.map { (node, fragment) ->
                        async {
                            val passwords = fragment.members.map { it.password }
                            val defaults = try { loadWorkerLimits(context, node, passwords) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { WorkerLimitState() }
                            val apiBindings = fragment.memberBindings
                            val missing = fragment.members.filter { it.bindings == null }.map { it.password }
                            val sshBindings = if (missing.isNotEmpty()) {
                                try { missing.zip(configBindings(context, node, missing)).toMap() }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { emptyMap() }
                            } else emptyMap()
                            val combined = apiBindings + sshBindings
                            if (combined.values.any { it.isNotEmpty() } || fragment.accounts.isNotEmpty()) {
                                runCatching { loadServerAccountLabels(context, node) }
                                    .onFailure { err -> if (err is CancellationException) throw err }
                            }
                            Triple(node, defaults, combined)
                        }
                    }
                    queries.map { it.await() }
                }
                providers = loaded.associate { it.first to it.second }
                nodeBindings = loaded.associate { it.first.id to it.third }
                fragments = linked
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { loadError = e.message ?: "Не удалось загрузить профили подписки" }
        }
        val ownProfiles by remember(context) { com.mrtt.client.ProfilesStore(context).profiles }
            .collectAsStateWithLifecycle(initialValue = emptyList())
        val link = remember(fragments, providers, nodeBindings, ownProfiles) {
            val links = fragments.orEmpty().flatMap { (node, part) ->
                val port = if (node.manualPortsEnabled) node.dtlsPort else 56000
                val knownNodeBindings = nodeBindings[node.id].orEmpty()
                part.members.map { member ->
                    val memberKnown = knownNodeBindings.containsKey(member.password)
                    val memberAccounts = if (memberKnown) knownNodeBindings[member.password].orEmpty() else part.accounts
                    val bound = if (memberKnown || part.accounts.isNotEmpty()) memberAccounts.keys else null
                    val provider = if (bound == null || bound.isNotEmpty()) {
                        val validBoundProvider: (String) -> Boolean = { p ->
                            bound == null || providerFits(p, bound)
                        }
                        providers[node]?.defaults?.get(member.password)?.takeIf { it.isNotBlank() && validBoundProvider(it) }
                            ?: part.provider.takeIf(validBoundProvider)
                            ?: bound?.firstOrNull()
                    } else null
                    member.label to accessProfileLink(member, node.ip, port, serverAccessJson(node, provider, bound, stableLink = true,
                        exitCountry = com.mrtt.client.ProfileCountries.exitOf(context, ownProfiles, member.password, node.ip)))
                }
            }
            if (links.isEmpty()) null else runCatching { LegacyMrttLink.shareSubscription(subscription.name, links) }.getOrNull()
        }
        val devices = fragments.orEmpty().values.flatMap { it.devices }.distinct().sorted()
        val allBoundAccounts = remember(fragments, nodeBindings, subscription, memberBindings) {
            val merged = linkedMapOf<String, MutableSet<String>>()
            val source = fragments?.entries?.map { (node, part) ->
                effectiveSubscriptionAccounts(part, nodeBindings[node.id].orEmpty())
            } ?: listOf(effectiveSubscriptionAccounts(subscription, memberBindings))
            source.forEach { map ->
                map.forEach { (provider, ids) -> merged.getOrPut(provider) { linkedSetOf() }.addAll(ids) }
            }
            merged
        }
        val mergedNodeLabels = remember(fragments, allAccountLabels, server.id) {
            buildMap<String, String> {
                val nodeIds = fragments?.keys?.map { it.id } ?: listOf(server.id)
                for (nid in nodeIds) putAll(allAccountLabels[nid].orEmpty())
            }
        }
        val allBoundSummary = formatBoundAccountsSummary(allBoundAccounts, mergedNodeLabels)
        val qr by produceState<android.graphics.Bitmap?>(null, link) {
            value = withContext(Dispatchers.Default) { link?.let { generateQrCode(it, 720) } }
        }
        MrttDialog(
            onDismissRequest = { details = null },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (allBoundAccounts.isNotEmpty()) {
                        ProviderIcons(allBoundAccounts.keys, counts = allBoundAccounts.mapValues { it.value.size })
                    }
                    Text(subscription.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
            text = {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (subscription.enabled) "Подписка включена" else "Подписка отключена")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            if (allBoundSummary.isNotEmpty()) "Привязка: $allBoundSummary"
                            else if (fragments == null) "Привязка: проверка…"
                            else "Привязка: нет",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (allBoundSummary.isNotEmpty()) FontWeight.Medium else FontWeight.Normal,
                            color = if (allBoundSummary.isNotEmpty()) MRTTColors.connected else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    fragments.orEmpty().forEach { (node, fragment) ->
                        if (fragment.members.isNotEmpty()) {
                            val nodeLabels = allAccountLabels[node.id].orEmpty()
                            val perNode = formatBoundAccountsSummary(
                                effectiveSubscriptionAccounts(fragment, nodeBindings[node.id].orEmpty()),
                                nodeLabels,
                            )
                            Text(
                                buildString {
                                    append("${node.name.ifBlank { "VPS" }} · ${node.ip} · ${fragment.members.size}")
                                    if (perNode.isNotEmpty() && perNode != allBoundSummary) append(" ($perNode)")
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val perMember = nodeBindings[node.id].orEmpty()
                            val distinctBindings = fragment.members.map { perMember[it.password].orEmpty() }.distinct()
                            if (distinctBindings.size > 1) {
                                fragment.members.forEach { member ->
                                    val summary = formatBoundAccountsSummary(
                                        perMember[member.password].orEmpty().mapValues { it.value.toSet() },
                                        nodeLabels,
                                    ).ifEmpty { "нет" }
                                    Text(
                                        "${member.label.ifBlank { "Конфиг" }}: $summary",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    Text("Устройства · ${devices.size} / ${subscription.maxDevices.takeIf { it > 0 } ?: "∞"}")
                    // Один телефон может быть на нескольких VPS подписки: берём запись с названием.
                    val phones = fragments.orEmpty().values.flatMap { it.phones }.groupBy { it.id }
                        .mapValues { (_, same) -> same.maxBy { (if (it.name.isNotEmpty()) 1L shl 40 else 0L) + it.lastSeen }
                            .copy(online = same.any { it.online }) }
                    sortedPhones(devices.map { phones[it] ?: AdminApiClient.AdminDevice(it) }).forEach { BoundPhoneRow(it) }
                    if (loadError.isNotBlank()) Text(loadError, color = MaterialTheme.colorScheme.error)
                    else if (fragments == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else if (link == null) Text("Нет доступной ссылки подписки.")
                    else if (qr == null) Text("Если QR-код не появился, скопируйте ссылку.")
                    qr?.let { image ->
                        Image(image.asImageBitmap(), "QR-код подписки", Modifier.size(244.dp).background(Color.White).padding(10.dp))
                    }
                }
            }, confirmButton = {
                if (link != null) Button(onClick = { copyAccessLink(context, link) }) { Text("Копировать ссылку") }
            },
            dismissButton = { TextButton(onClick = { details = null }) { Text("Закрыть") } })
    }
}
