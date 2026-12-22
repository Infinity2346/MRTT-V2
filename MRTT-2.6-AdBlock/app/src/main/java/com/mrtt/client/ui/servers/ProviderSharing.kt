package com.mrtt.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jcraft.jsch.JSchException
import com.mrtt.client.*
import com.mrtt.client.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

private const val accountCommand = "/usr/local/bin/mrtt-server --provider-accounts-dir /etc/mrtt/max-accounts --provider-key-file /etc/mrtt/max.key"
private const val ACCOUNT_LABELS_FILE = "/etc/mrtt/account-labels.json"

/**
 * Кеш понятных названий серверных аккаунтов (например «1 аккаунт», «второй аккаунт»),
 * хранящихся в /etc/mrtt/account-labels.json рядом с max.key (не требует обновления mrtt-server).
 */
internal object ServerAccountLabels {
    private val state = MutableStateFlow<Map<String, Map<String, String>>>(emptyMap())

    fun flow(): StateFlow<Map<String, Map<String, String>>> = state.asStateFlow()

    fun forServer(serverId: String): Map<String, String> = state.value[serverId].orEmpty()

    fun update(serverId: String, labels: Map<String, String>) {
        if (state.value[serverId] != labels) {
            state.value = state.value + (serverId to labels)
        }
    }
}

/**
 * Кеш списка серверных аккаунтов VK/MAX (ID -> провайдер), чтобы окно редактирования
 * конфига открывалось мгновенно без 2–4 секундного ожидания SSH.
 */
internal object ServerAccountsCache {
    private const val FRESH_TTL_MS = 60_000L
    private data class Entry(val accounts: Map<String, String>, val updatedAtMs: Long)
    private val state = MutableStateFlow<Map<String, Entry>>(emptyMap())

    fun forServer(serverId: String): Map<String, String>? = state.value[serverId]?.accounts

    fun isFresh(serverId: String): Boolean {
        val entry = state.value[serverId] ?: return false
        return android.os.SystemClock.elapsedRealtime() - entry.updatedAtMs < FRESH_TTL_MS
    }

    fun update(serverId: String, accounts: Map<String, String>) {
        state.value = state.value + (serverId to Entry(accounts, android.os.SystemClock.elapsedRealtime()))
    }

    fun invalidate(serverId: String) {
        state.value = state.value - serverId
    }
}

private class ServerBinaryMissing : IllegalStateException()

private fun accountReadError(error: Exception): String = when (error) {
    is ServerBinaryMissing -> "MRTT не установлен на VPS или его бинарник недоступен. Проверьте деплой."
    is JSchException -> "Не удалось прочитать аккаунты по SSH (${error.message.orEmpty()})."
    is JSONException -> "Сервер вернул некорректный список аккаунтов. Проверьте версию MRTT на VPS."
    else -> "Не удалось прочитать аккаунты на VPS. Проверьте права sudo и хранилище аккаунтов."
}

private fun readAccountLabelsWithSsh(ssh: ManagedServerSSH): Map<String, String> {
    val raw = ssh.runRoot(
        "if [ -f $ACCOUNT_LABELS_FILE ] && [ ! -L $ACCOUNT_LABELS_FILE ]; then head -c 65536 $ACCOUNT_LABELS_FILE; fi"
    )
    return parseAccountLabelsJson(raw)
}

internal fun writeAccountLabelsWithSsh(ssh: ManagedServerSSH, serverId: String, id: String, rawLabel: String?) {
    require(PROVIDER_ACCOUNT_ID_REGEX.matches(id))
    val current = runCatching { readAccountLabelsWithSsh(ssh) }.getOrDefault(ServerAccountLabels.forServer(serverId))
    val next = current.toMutableMap()
    val clean = rawLabel?.let(::sanitizeAccountLabel).orEmpty()
    if (clean.isEmpty() || clean == id) {
        next.remove(id)
    } else {
        next[id] = clean
    }
    val payload = buildAccountLabelsJson(next).toByteArray(Charsets.UTF_8)
    val script = """
        set -eu
        umask 077
        exec 9>/run/lock/mrtt-max-owner
        flock -x 9
        [ -d /etc/mrtt ] || mkdir -m 0755 -p /etc/mrtt
        tmp=${'$'}(mktemp /etc/mrtt/.account-labels.XXXXXXXX)
        trap 'rm -f -- "${'$'}tmp"' EXIT
        cat > "${'$'}tmp"
        chmod 0600 "${'$'}tmp"
        mv -T -- "${'$'}tmp" $ACCOUNT_LABELS_FILE
    """.trimIndent()
    ssh.runRoot(script, payload)
    ServerAccountLabels.update(serverId, next)
}

internal suspend fun loadServerAccountLabels(context: Context, server: ManagedServer): Map<String, String> =
    withContext(Dispatchers.IO) {
        ManagedServerSSH.connect(context, server).use { ssh ->
            readAccountLabelsWithSsh(ssh).also { ServerAccountLabels.update(server.id, it) }
        }
    }

internal suspend fun saveServerAccountLabel(context: Context, server: ManagedServer, id: String, rawLabel: String?) {
    withContext(Dispatchers.IO) {
        ManagedServerSSH.connect(context, server).use { ssh ->
            writeAccountLabelsWithSsh(ssh, server.id, id, rawLabel)
        }
    }
}

@Composable
internal fun VkOwnerDialog(
    server: ManagedServer,
    existingId: String? = null,
    existingAccounts: Map<String, String> = emptyMap(),
    existingLabels: Map<String, String> = emptyMap(),
    onSaved: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hasCurrentVk = remember { VkAuthWebViewManager.hasVkSessionCookie() }
    val currentVkUid = remember { VkAuthWebViewManager.accountId() }
    val existingVkCount = remember(existingAccounts) { existingAccounts.values.count { it == "vk" } }
    val isolatedSupported = remember { supportsIsolatedAuthWebView() }
    var label by remember(existingId) {
        mutableStateOf(
            if (existingId != null) displayAccountName(existingId, existingLabels)
            else suggestNextAccountLabel("vk", existingAccounts, existingLabels)
        )
    }
    var useFreshLogin by remember(existingId, hasCurrentVk, existingVkCount) {
        mutableStateOf(existingId != null || existingVkCount > 0 || !hasCurrentVk)
    }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    val cleanLabel = sanitizeAccountLabel(label)
    val isDuplicate = existingId == null && hasDuplicateAccountLabel("vk", cleanLabel, existingAccounts, existingLabels)
    val previewId = existingId ?: if (cleanLabel.isNotEmpty() && !isDuplicate) {
        deriveServerAccountId("vk", cleanLabel, existingAccounts.keys)
    } else ""

    MrttDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = {
            Text(
                if (existingId == null) "Добавить аккаунт VK"
                else "Обновить VK · ${displayAccountName(existingId, existingLabels)}",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existingId == null) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it.take(MAX_ACCOUNT_LABEL_LENGTH) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Название аккаунта") },
                        placeholder = { Text("Например: 1 аккаунт, рабочий") },
                        singleLine = true,
                        enabled = !busy,
                        isError = isDuplicate,
                        supportingText = {
                            when {
                                isDuplicate -> Text("Имя «$cleanLabel» уже используется для VK")
                                previewId.isNotEmpty() && previewId != cleanLabel -> Text("ID на сервере: $previewId")
                                else -> Text("Можно писать на русском и с пробелами")
                            }
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                }
                if (hasCurrentVk) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = useFreshLogin,
                            enabled = !busy,
                            onClick = { useFreshLogin = true },
                            label = { Text("Новый вход", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = !useFreshLogin,
                            enabled = !busy,
                            onClick = { useFreshLogin = false },
                            label = {
                                Text(
                                    currentVkUid?.let { "Текущий (id$it)" } ?: "Текущий",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Text(
                    when {
                        useFreshLogin && isolatedSupported ->
                            "Откроется чистое окно входа VK — текущий аккаунт в MRTT не сбросится. После сохранения его можно назначить на любой конфиг или подписку."
                        useFreshLogin ->
                            "Откроется окно входа VK. На этой версии WebView временная сессия VK будет очищена, чтобы войти в другой аккаунт."
                        else ->
                            "Будет использована текущая сессия VK из настроек MRTT. После сохранения аккаунт можно выбрать в конфиге или подписке."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (message.isNotBlank()) {
                    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (existingId != null || (cleanLabel.isNotEmpty() && !isDuplicate)),
                onClick = {
                    val idToSave = existingId ?: deriveServerAccountId("vk", cleanLabel, existingAccounts.keys)
                    val labelToSave = cleanLabel
                    scope.launch {
                        busy = true
                        message = ""
                        try {
                            val session = if (useFreshLogin) {
                                val title = "VK · ${if (existingId != null) displayAccountName(existingId, existingLabels) else labelToSave}"
                                VkAuthWebViewManager.loginIsolatedForSession(context, title).getOrThrow()
                            } else {
                                if (!VkAuthWebViewManager.hasVkSessionCookie()) {
                                    VkAuthWebViewManager.loginOnly(context).getOrThrow()
                                }
                                VkCallHashGenerator.webSession(context)
                                    ?: throw IllegalStateException("VK не выдал доступ для текущей сессии. Проверьте вход в VK и повторите.")
                            }
                            val (token, cookies) = session
                            // The VPS gets its own IP-bound token from the same VK session.
                            val bytes = JSONObject().put("transport", "vk").put("token", token)
                                .put("device_id", UUID.randomUUID().toString())
                                .put("cookies", cookies).toString().toByteArray()
                            try {
                                withContext(Dispatchers.IO) {
                                    ManagedServerSSH.connect(context, server).use { ssh ->
                                        ssh.runRoot(providerImportCommand(idToSave), bytes)
                                        if (existingId == null) {
                                            runCatching { writeAccountLabelsWithSsh(ssh, server.id, idToSave, labelToSave) }
                                        }
                                    }
                                }
                            } finally {
                                bytes.fill(0)
                            }
                            onSaved()
                            onClose()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message = when {
                                e.message == "Cancelled" -> "Вход отменён."
                                e is IllegalStateException && !e.message.isNullOrBlank() -> e.message.orEmpty()
                                e is JSchException -> "Вход выполнен, но не удалось сохранить на VPS по SSH (${e.message.orEmpty()})."
                                else -> "Не удалось сохранить аккаунт. Проверьте вход в VK и SSH-доступ."
                            }
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Сохранение…" else if (useFreshLogin || !hasCurrentVk) "Войти и сохранить" else "Сохранить") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("Закрыть") } },
    )
}

@Composable
internal fun ProviderAccountFields(
    server: ManagedServer,
    selected: Map<String, String>,
    preferred: String,
    enabled: Boolean,
    onSelected: (Map<String, String>) -> Unit,
    onPreferred: (String) -> Unit,
    manage: Boolean = false,
    usageCounts: Map<String, Int> = emptyMap(),
    usageKnown: Boolean = false,
    onChanged: () -> Unit = {},
    onAccountList: (Result<Map<String, String>>?) -> Unit,
    onAddToAllConfigs: ((id: String, provider: String) -> Unit)? = null,
    bulkBusy: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val allLabels by ServerAccountLabels.flow().collectAsState()
    val labels = allLabels[server.id].orEmpty()
    var accounts by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var refreshAccount by remember { mutableStateOf<Pair<String, String>?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var tab by remember { mutableStateOf("vk") }
    var pendingRemove by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }

    LaunchedEffect(server.id, revision) {
        busy = true
        message = ""
        onAccountList(null)
        try {
            accounts = listServerAccounts(context, server)
            onAccountList(Result.success(accounts))
            if (accounts.isEmpty()) message = "На VPS пока нет аккаунтов. Добавьте VK или MAX."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            accounts = emptyMap()
            message = accountReadError(e)
            onAccountList(Result.failure(e))
        } finally {
            busy = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (manage) {
            Text(
                "Аккаунты VK, MAX и OK (Beta) для конфигов и подписок.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (provider in listOf("vk", "max", "ok")) {
                    val count = accounts.values.count { it == provider }
                    val baseLabel = if (provider == "ok") "OK (Beta)" else provider.uppercase()
                    val chipText = if (!busy && (count > 0 || accounts.isNotEmpty())) "$baseLabel ($count)" else baseLabel
                    FilterChip(
                        selected = tab == provider,
                        onClick = { tab = provider },
                        modifier = Modifier.weight(1f),
                        shape = CircleShape,
                        leadingIcon = if (provider == "ok") null else ({
                            Icon(painterResource(if (provider == "vk") R.drawable.ic_provider_vk else R.drawable.ic_provider_max), null, tint = androidx.compose.ui.graphics.Color.Unspecified)
                        }),
                        label = { Text(chipText, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        } else {
            Text("Аккаунты транспорта", style = MaterialTheme.typography.titleSmall)
        }

        val visibleAccounts = remember(accounts, labels, manage, tab) {
            accounts.entries
                .filter { !manage || it.value == tab }
                .sortedWith(
                    compareBy<Map.Entry<String, String>> { displayAccountName(it.key, labels).lowercase(Locale.getDefault()) }
                        .thenBy { it.key }
                )
        }
        visibleAccounts.forEach { (id, provider) ->
            val shownName = displayAccountName(id, labels)
            if (manage) AppSectionCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (provider == "ok") {
                        Text("OK", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(24.dp))
                    } else {
                        Icon(painterResource(if (provider == "vk") R.drawable.ic_provider_vk else R.drawable.ic_provider_max), null, tint = androidx.compose.ui.graphics.Color.Unspecified)
                    }
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(shownName, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val meta = buildList {
                            if (shownName != id) add("ID: $id")
                            if (usageKnown) {
                                val used = usageCounts[id] ?: 0
                                add(if (used > 0) "В конфигах: $used" else "Пока не назначен")
                            }
                        }.joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(
                                meta,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(enabled = enabled && !busy && !removing && !renaming, onClick = { renameTarget = id }) {
                        Icon(Icons.Filled.Edit, "Переименовать аккаунт")
                    }
                    IconButton(enabled = enabled && !busy && !removing && !renaming, onClick = { pendingRemove = id }) {
                        Icon(Icons.Filled.DeleteOutline, "Удалить аккаунт")
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = enabled && !busy && !removing && !renaming && !bulkBusy,
                        onClick = { refreshAccount = provider to id },
                    ) { Text("Обновить вход", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    if (onAddToAllConfigs != null) {
                        FilledTonalButton(
                            modifier = Modifier.weight(1f),
                            enabled = enabled && !busy && !removing && !renaming && !bulkBusy,
                            onClick = { onAddToAllConfigs(id, provider) },
                        ) { Text("Ко всем конфигам", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            } else Row {
                val chipLabel = "${provider.uppercase()} · $shownName"
                FilterChip(
                    selected = selected[provider] == id,
                    enabled = enabled && !busy,
                    onClick = {
                        onSelected(if (selected[provider] == id) selected - provider else selected + (provider to id))
                    },
                    label = { Text(chipLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (manage) {
            val tabCount = accounts.values.count { it == tab }
            val tabLabel = formatProviderLabel(tab)
            if (!busy && tabCount == 0 && message.isBlank()) {
                Text("Аккаунтов $tabLabel пока нет", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(
                enabled = enabled && !busy && !removing && !renaming,
                onClick = { refreshAccount = tab to "" },
                modifier = Modifier.fillMaxWidth(),
                shape = CircleShape,
            ) {
                Text(if (tabCount > 0) "Добавить ещё аккаунт $tabLabel" else "Добавить аккаунт $tabLabel")
            }
        }
        if (selected.size > 1) {
            Text("Транспорт при импорте")
            ConnectionModeSwitch(
                listOf(ConnectionModeOption("vk", "VK"), ConnectionModeOption("max", "MAX")),
                preferred,
                enabled && !busy,
                onPreferred,
            )
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotEmpty()) Text(
            if (!manage && accounts.isEmpty()) "На VPS нет привязанных аккаунтов: конфиг будет без серверной привязки, её можно добавить позже. Раздел «Аккаунты» находится на экране сервера."
            else message,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    refreshAccount?.let { (provider, id) ->
        val close: () -> Unit = { refreshAccount = null }
        val existingId = id.takeIf(String::isNotBlank)
        when (provider) {
            "max" -> MaxOwnerDialog(
                server = server,
                existingId = existingId,
                existingAccounts = accounts,
                existingLabels = labels,
                onSaved = {
                    revision++
                    onChanged()
                },
                onClose = close,
            )
            "ok" -> OkOwnerDialog(
                server = server,
                existingId = existingId,
                existingAccounts = accounts,
                existingLabels = labels,
                onSaved = {
                    revision++
                    onChanged()
                },
                onClose = close,
            )
            else -> VkOwnerDialog(
                server = server,
                existingId = existingId,
                existingAccounts = accounts,
                existingLabels = labels,
                onSaved = {
                    revision++
                    onChanged()
                },
                onClose = close,
            )
        }
    }

    renameTarget?.let { id ->
        val provider = accounts[id].orEmpty()
        var newLabel by remember(id) { mutableStateOf(displayAccountName(id, labels)) }
        var renameError by remember(id) { mutableStateOf("") }
        val cleanNew = sanitizeAccountLabel(newLabel)
        val duplicate = hasDuplicateAccountLabel(provider, cleanNew, accounts, labels, excludeId = id)
        MrttDialog(
            onDismissRequest = { if (!renaming) renameTarget = null },
            title = { Text("Переименовать аккаунт") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it.take(MAX_ACCOUNT_LABEL_LENGTH); renameError = "" },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Название аккаунта") },
                        singleLine = true,
                        enabled = !renaming,
                        isError = duplicate,
                        supportingText = {
                            if (duplicate) Text("Имя «$cleanNew» уже используется")
                            else Text("ID на сервере ($id) и привязки конфигов не изменятся.")
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                    if (renameError.isNotEmpty()) {
                        Text(renameError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !renaming && cleanNew.isNotEmpty() && !duplicate,
                    onClick = {
                        renaming = true
                        renameError = ""
                        scope.launch {
                            try {
                                saveServerAccountLabel(context, server, id, cleanNew)
                                renameTarget = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                renameError = "Не удалось сохранить название. Проверьте SSH."
                            } finally {
                                renaming = false
                            }
                        }
                    },
                ) { Text(if (renaming) "Сохранение…" else "Сохранить") }
            },
            dismissButton = { TextButton(enabled = !renaming, onClick = { renameTarget = null }) { Text("Отмена") } },
        )
    }

    pendingRemove?.let { id ->
        val shownName = displayAccountName(id, labels)
        MrttDialog(
            onDismissRequest = { if (!removing) pendingRemove = null },
            title = { Text("Удалить аккаунт?") },
            text = {
                Text("«$shownName» будет удалён с сервера. Выданные для него привязки перестанут работать.")
            },
            confirmButton = {
                TextButton(
                    enabled = !removing,
                    onClick = {
                        removing = true
                        scope.launch {
                            try {
                                require(PROVIDER_ACCOUNT_ID_REGEX.matches(id))
                                withContext(Dispatchers.IO) {
                                    ManagedServerSSH.connect(context, server).use { ssh ->
                                        ssh.runRoot("$accountCommand --turn-bindings /etc/mrtt/turn-bindings.json --provider-remove '$id'")
                                        runCatching { writeAccountLabelsWithSsh(ssh, server.id, id, null) }
                                    }
                                }
                                revision++
                                onChanged()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                message = "Аккаунт не удалён. Проверьте SSH и обновите MRTT на VPS."
                            } finally {
                                removing = false
                                pendingRemove = null
                            }
                        }
                    },
                ) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(enabled = !removing, onClick = { pendingRemove = null }) { Text("Отмена") } },
        )
    }
}

internal fun normalizeAccountBindings(raw: Map<String, List<String>>): Map<String, List<String>> =
    buildMap {
        for ((provider, ids) in raw) {
            if (provider != "vk" && provider != "max" && provider != "ok") continue
            val clean = ids.filter(String::isNotBlank).distinct()
            if (clean.isNotEmpty()) put(provider, clean)
        }
    }

internal fun resolveChosenProvider(provider: String, accounts: Map<String, List<String>>): String {
    val norm = normalizeAccountBindings(accounts)
    if (norm.isEmpty()) return "vk"
    val hasVk = norm["vk"].orEmpty().isNotEmpty()
    val hasMax = norm["max"].orEmpty().isNotEmpty()
    val hasOk = norm["ok"].orEmpty().isNotEmpty()
    return when {
        provider == "both" && hasVk && hasMax -> "both"
        provider == "vk" && hasVk -> "vk"
        provider == "max" && hasMax -> "max"
        provider == "ok" && hasOk -> "ok"
        hasVk && hasMax -> "both"
        hasVk -> "vk"
        hasMax -> "max"
        else -> "ok"
    }
}

internal fun formatProviderLabel(provider: String): String = when (provider) {
    "both" -> "VK + MAX"
    "max" -> "MAX"
    "vk" -> "VK"
    "ok" -> "OK (Beta)"
    else -> provider.uppercase()
}

internal data class ConfigBindingBatchItem(
    val password: String,
    val label: String,
    val accounts: Map<String, List<String>>,
    val days: Int,
    val defaultProvider: String?,
    val clearDefault: Boolean,
)

/**
 * Применяет привязки и сервис по умолчанию сразу ко многим конфигам за ОДНО SSH-подключение
 * (вместо N отдельных SSH-рукопожатий — в 10–30 раз быстрее на большом списке конфигов).
 * Возвращает список имён конфигов, которые не удалось обновить.
 */
internal suspend fun applyConfigBindingsBatch(
    context: Context,
    server: ManagedServer,
    items: List<ConfigBindingBatchItem>,
): List<String> {
    if (items.isEmpty()) return emptyList()
    val host = PeerAddress.host(server.ip).removeSurrounding("[", "]")
    val address = if (':' in host) "[$host]" else host
    val peer = "$address:${if (server.manualPortsEnabled) server.dtlsPort else 56000}"
    return withContext(Dispatchers.IO) {
        val failed = mutableListOf<String>()
        ManagedServerSSH.connect(context, server).use { ssh ->
            for (item in items) {
                try {
                    val flatIds = normalizeAccountBindings(item.accounts).values.flatten().distinct()
                    val body = JSONObject().put("accounts", JSONArray(flatIds)).put("peer", peer)
                        .put("days", if (item.days <= 0) 365 else item.days.coerceAtMost(365))
                        .put("password", item.password)
                    val payload = body.toString().toByteArray()
                    try {
                        ssh.runRoot(issueBindingCommand(flatIds.isEmpty()), payload)
                    } finally {
                        payload.fill(0)
                    }
                    if (item.defaultProvider != null || item.clearDefault) {
                        val provValue = if (item.clearDefault) "" else item.defaultProvider.orEmpty()
                        val defBody = JSONObject().put("op", "default").put("password", item.password).put("provider", provValue)
                        val defPayload = defBody.toString().toByteArray()
                        try {
                            ssh.runRoot("/usr/local/bin/mrtt-server --worker-limits", defPayload)
                        } finally {
                            defPayload.fill(0)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed += item.label.ifBlank { item.password.take(6) + "…" }
                }
            }
        }
        failed
    }
}

/**
 * Применяет привязки аккаунтов VK/MAX (любое число аккаунтов) и сервис по умолчанию за ОДНО SSH-подключение,
 * вместо двух раздельных SSH-рукопожатий (ускоряет сохранение конфига в 2–3 раза).
 */
internal suspend fun applyConfigBindingsAndDefault(
    context: Context,
    server: ManagedServer,
    password: String,
    accounts: Map<String, List<String>>?,
    days: Int,
    defaultProvider: String?,
    clearDefault: Boolean,
) {
    val needAccounts = accounts != null
    val needDefault = defaultProvider != null || clearDefault
    if (!needAccounts && !needDefault) return
    val host = PeerAddress.host(server.ip).removeSurrounding("[", "]")
    val address = if (':' in host) "[$host]" else host
    val peer = "$address:${if (server.manualPortsEnabled) server.dtlsPort else 56000}"
    withContext(Dispatchers.IO) {
        ManagedServerSSH.connect(context, server).use { ssh ->
            if (accounts != null) {
                val flatIds = normalizeAccountBindings(accounts).values.flatten().distinct()
                val body = JSONObject().put("accounts", JSONArray(flatIds)).put("peer", peer)
                    .put("days", if (days <= 0) 365 else days.coerceAtMost(365)).put("password", password)
                val payload = body.toString().toByteArray()
                try {
                    ssh.runRoot(issueBindingCommand(flatIds.isEmpty()), payload)
                } finally {
                    payload.fill(0)
                }
            }
            if (needDefault) {
                val provValue = if (clearDefault) "" else defaultProvider.orEmpty()
                val body = JSONObject().put("op", "default").put("password", password).put("provider", provValue)
                val payload = body.toString().toByteArray()
                try {
                    ssh.runRoot("/usr/local/bin/mrtt-server --worker-limits", payload)
                } finally {
                    payload.fill(0)
                }
            }
        }
    }
}

/**
 * Привязывает к конфигу аккаунты VK/MAX только на сервере: ссылка конфига не меняется,
 * клиент выводит ключ привязки из пароля. Пустой список отвязывает конфиг.
 */
internal suspend fun bindConfigAccounts(
    context: Context,
    server: ManagedServer,
    accounts: Map<String, List<String>>,
    days: Int,
    password: String,
) {
    val host = PeerAddress.host(server.ip).removeSurrounding("[", "]")
    val address = if (':' in host) "[$host]" else host
    val peer = "$address:${if (server.manualPortsEnabled) server.dtlsPort else 56000}"
    val flatIds = normalizeAccountBindings(accounts).values.flatten().distinct()
    withContext(Dispatchers.IO) {
        val body = JSONObject().put("accounts", JSONArray(flatIds)).put("peer", peer)
            .put("days", if (days <= 0) 365 else days.coerceAtMost(365)).put("password", password)
        ManagedServerSSH.connect(context, server).use { ssh ->
            val payload = body.toString().toByteArray()
            try {
                ssh.runRoot(issueBindingCommand(flatIds.isEmpty()), payload)
            } finally {
                payload.fill(0)
            }
        }
    }
}

/**
 * Без аккаунтов на сервере нет хранилища (/etc/mrtt/max-accounts), и mrtt-server
 * падает ещё до разбора запроса. Пустой список только отвязывает конфиг: без
 * хранилища отвязывать нечего, поэтому команда сразу выходит.
 */
internal fun issueBindingCommand(noAccounts: Boolean): String {
    val issue = "$accountCommand --turn-bindings /etc/mrtt/turn-bindings.json --issue-turn-binding"
    return if (noAccounts) "if [ ! -d /etc/mrtt/max-accounts ] || [ ! -e /etc/mrtt/max.key ]; then echo '{}'; exit 0; fi; $issue" else issue
}

/** Какие аккаунты VK/MAX сервер выдаёт каждому конфигу; порядок совпадает с [passwords]. */
internal suspend fun configBindings(context: Context, server: ManagedServer, passwords: List<String>): List<Map<String, List<String>>> =
    withContext(Dispatchers.IO) {
        if (passwords.isEmpty()) return@withContext emptyList()
        ManagedServerSSH.connect(context, server).use { ssh ->
            val payload = JSONObject().put("passwords", JSONArray(passwords)).toString().toByteArray()
            val reply = try {
                JSONArray(ssh.runRoot("/usr/local/bin/mrtt-server --turn-bindings /etc/mrtt/turn-bindings.json --list-turn-bindings", payload))
            } finally {
                payload.fill(0)
            }
            List(reply.length()) { i ->
                val item = reply.getJSONObject(i)
                buildMap<String, List<String>> {
                    val keys = item.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val arr = item.optJSONArray(key)
                        if (arr != null) {
                            val ids = buildList {
                                for (j in 0 until arr.length()) {
                                    val v = arr.optString(j, "")
                                    if (v.isNotBlank()) add(v)
                                }
                            }.distinct()
                            if (ids.isNotEmpty()) put(key, ids)
                        } else {
                            val v = item.optString(key, "")
                            if (v.isNotBlank()) put(key, listOf(v))
                        }
                    }
                }
            }
        }
    }

internal fun copyAccessLink(context: Context, link: String) {
    val clip = ClipData.newPlainText("MRTT", link)
    if (android.os.Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

/** Аккаунты VK и MAX этого сервера: ID → провайдер. Заодно обновляет кеш [ServerAccountLabels]. */
internal suspend fun listServerAccounts(context: Context, server: ManagedServer): Map<String, String> = withContext(Dispatchers.IO) {
    ManagedServerSSH.connect(context, server).use { ssh ->
        // The first import provisions the store. A partially created store still goes through server validation.
        val response = ssh.runRoot("""
            if [ ! -x /usr/local/bin/mrtt-server ]; then
                printf '%s\n' MRTT_SERVER_BINARY_MISSING
            elif [ ! -e /etc/mrtt/max-accounts ] && [ ! -L /etc/mrtt/max-accounts ] &&
                 [ ! -e /etc/mrtt/max.key ] && [ ! -L /etc/mrtt/max.key ]; then
                printf '%s\n' '{}'
            else
                $accountCommand --provider-list
            fi
            printf '\n%s\n' '$ACCOUNT_LABELS_SEPARATOR'
            if [ -f $ACCOUNT_LABELS_FILE ] && [ ! -L $ACCOUNT_LABELS_FILE ]; then
                head -c 65536 $ACCOUNT_LABELS_FILE
            fi
        """.trimIndent())
        val (providersRaw, labels) = parseAccountListOutput(response)
        if (providersRaw == "MRTT_SERVER_BINARY_MISSING") throw ServerBinaryMissing()
        val result = JSONObject(providersRaw)
        ServerAccountLabels.update(server.id, labels)
        val sorted = result.keys().asSequence().associateWith(result::getString).toSortedMap()
        ServerAccountsCache.update(server.id, sorted)
        sorted
    }
}

/**
 * Мультивыбор аккаунтов VK и MAX для конфига/подписки и режим транспорта
 * (VK, MAX или одновременный VK + MAX). [selected] — провайдер → список ID аккаунтов.
 */
@Composable
internal fun AccountSlots(
    server: ManagedServer,
    selected: Map<String, List<String>>,
    defaultProvider: String,
    enabled: Boolean,
    onSelected: (Map<String, List<String>>) -> Unit,
    onDefaultProvider: (String) -> Unit,
) {
    val context = LocalContext.current
    val allLabels by ServerAccountLabels.flow().collectAsState()
    val labels = allLabels[server.id].orEmpty()
    // Мгновенно показываем закэшированный список аккаунтов, не блокируя открытие окна редактирования.
    var accounts by remember(server.id) { mutableStateOf(ServerAccountsCache.forServer(server.id)) }
    var error by remember(server.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(server.id) {
        if (accounts != null && ServerAccountsCache.isFresh(server.id)) return@LaunchedEffect
        try {
            accounts = listServerAccounts(context, server)
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (accounts == null) error = accountReadError(e)
        }
    }
    AccountSlotFields(accounts, error, selected, defaultProvider, enabled, onSelected, onDefaultProvider, labels = labels)
}

@Composable
internal fun AccountSlotFields(
    loaded: Map<String, String>?,
    error: String?,
    selected: Map<String, List<String>>,
    defaultProvider: String,
    enabled: Boolean,
    onSelected: (Map<String, List<String>>) -> Unit,
    onDefaultProvider: (String) -> Unit,
    labels: Map<String, String> = emptyMap(),
) {
    val normSelected = remember(selected) { normalizeAccountBindings(selected) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (loaded != null && loaded.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    onClick = {
                        val allByProvider = buildMap<String, List<String>> {
                            for (provider in listOf("vk", "max", "ok")) {
                                val ids = loaded.filterValues { it == provider }
                                    .keys
                                    .sortedWith(compareBy<String> { displayAccountName(it, labels).lowercase(Locale.getDefault()) }.thenBy { it })
                                if (ids.isNotEmpty()) put(provider, ids)
                            }
                        }
                        onSelected(allByProvider)
                        if ("vk" in allByProvider && "max" in allByProvider) {
                            onDefaultProvider("both")
                        } else if ("vk" in allByProvider) {
                            onDefaultProvider("vk")
                        } else if ("max" in allByProvider) {
                            onDefaultProvider("max")
                        } else if ("ok" in allByProvider) {
                            onDefaultProvider("ok")
                        }
                    },
                ) { Text("Выбрать все", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                if (normSelected.isNotEmpty()) {
                    TextButton(
                        enabled = enabled,
                        onClick = { onSelected(emptyMap()) },
                    ) { Text("Сбросить") }
                }
            }
        }
        for ((provider, title) in listOf("vk" to "Аккаунты VK", "max" to "Аккаунты MAX", "ok" to "Аккаунты OK (Beta)")) {
            val providerIds = loaded.orEmpty()
                .filterValues { it == provider }
                .keys
                .sortedWith(compareBy<String> { displayAccountName(it, labels).lowercase(Locale.getDefault()) }.thenBy { it })
            val currentIds = normSelected[provider].orEmpty()
            val missingIds = if (loaded != null) currentIds.filter { it !in providerIds } else emptyList()
            val allShown = providerIds.map { it to displayAccountName(it, labels) } +
                missingIds.map { it to "${displayAccountName(it, labels)} (нет на сервере)" }

            Text(
                if (currentIds.isNotEmpty()) "$title (${currentIds.size})" else title,
                style = MaterialTheme.typography.titleSmall,
            )
            if (allShown.isEmpty()) {
                Text(
                    if (loaded == null) "Загрузка…" else "Нет аккаунтов ${provider.uppercase()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    allShown.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { (id, shownLabel) ->
                                val isSelected = id in currentIds
                                FilterChip(
                                    selected = isSelected,
                                    enabled = enabled && loaded != null,
                                    onClick = {
                                        val nextList = if (isSelected) currentIds - id else currentIds + id
                                        val nextMap = if (nextList.isEmpty()) {
                                            normSelected - provider
                                        } else {
                                            normSelected + (provider to nextList)
                                        }
                                        onSelected(nextMap)
                                    },
                                    leadingIcon = if (isSelected) ({
                                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                                    }) else null,
                                    label = { Text(shownLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
        val providerOptions = listOf(
            "vk" to "VK",
            "max" to "MAX",
            "ok" to "OK (Beta)",
            "both" to "VK + MAX",
        )
        MrttChoice("Транспорт", defaultProvider, providerOptions, enabled, onSelect = onDefaultProvider)
        if (defaultProvider == "both") {
            Text(
                "VK и MAX работают одновременно с авторезервом.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (error != null || loaded?.isEmpty() == true) {
            Text(
                error ?: "Аккаунтов на сервере пока нет. Добавьте их во вкладке «Аккаунты».",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
