package com.mrtt.client.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MrttProfiles(
    onOpened: () -> Unit,
    onOpenTransport: () -> Unit = onOpened,
    link: String?,
    onLinkHandled: () -> Unit,
    file: Uri?,
    onFileHandled: () -> Unit,
    requestImport: Boolean,
    onImportHandled: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { ProfilesStore(context) }
    val settings = remember(context) { SettingsStore(context) }
    val loadedProfiles by store.profiles.collectAsStateWithLifecycle<List<ConnectionProfile>?>(null)
    val profiles = loadedProfiles.orEmpty()
    val groups by store.groups.collectAsStateWithLifecycle(emptyList())
    val subscriptions by store.subscriptions.collectAsStateWithLifecycle(emptyList())
    val active by settings.currentProfileId.collectAsStateWithLifecycle("")
    val servers by remember(context) { ServersStore(context).servers }.collectAsStateWithLifecycle(emptyList())
    // Главный профиль — подключение с паролем владельца своего сервера.
    val ownerProfiles = remember(profiles, servers) {
        profiles.filter { profile -> servers.any { it.adminPassword.isNotBlank() && it.adminPassword == profile.password &&
            PeerAddress.host(profile.peer) == PeerAddress.host(it.ip) } }.map { it.id }.toSet()
    }
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val pings = remember { mutableStateMapOf<String, Long>() }
    var pinging by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<ConnectionProfile?>(null) }
    var rename by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ConnectionProfile?>(null) }
    var deletingSubscription by remember { mutableStateOf<ProfileSubscription?>(null) }
    var sharing by remember { mutableStateOf<ConnectionProfile?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { pickedUri ->
        if (pickedUri != null) {
            scope.launch {
                val readText = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(pickedUri)?.bufferedReader()?.use { reader ->
                            val buffer = CharArray(4096)
                            val result = StringBuilder()
                            while (result.length <= 512_000) {
                                val n = reader.read(buffer)
                                if (n < 0) break
                                result.append(buffer, 0, n)
                            }
                            result.toString().takeIf { it.length <= 512_000 }
                        }
                    }.getOrNull().orEmpty()
                }
                if (readText.isBlank()) {
                    error = "Не удалось прочитать файл."
                } else {
                    input = readText
                    error = ""
                }
            }
        }
    }
    val scanQr = rememberQrScanner { scanned ->
        input = scanned
        error = ""
        adding = true
    }

    LaunchedEffect(link, file, requestImport) {
        when {
            link != null -> { input = link; adding = true; onLinkHandled() }
            file != null -> {
                input = withContext(Dispatchers.IO) { runCatching {
                    context.contentResolver.openInputStream(file)?.bufferedReader()?.use { reader ->
                        val buffer = CharArray(4096)
                        val result = StringBuilder()
                        while (result.length <= 512_000) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            result.append(buffer, 0, n)
                        }
                        result.toString().takeIf { it.length <= 512_000 }
                    }
                }.getOrNull().orEmpty() }
                if (input.isBlank()) error = "Не удалось прочитать конфиг."
                adding = true
                onFileHandled()
            }
            requestImport -> { adding = true; onImportHandled() }
        }
    }

    val shape = MaterialTheme.shapes.large
    val colors = MaterialTheme.colorScheme
    val listFill = colors.surfaceContainerLow
    Box(Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp)) {
            item(key = "heading") {
                val panel = if (profiles.isEmpty()) Modifier.mrttGlass(shape)
                    else Modifier.background(listFill, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                Column(Modifier.fillMaxWidth().then(panel).padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Профили", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (profiles.isNotEmpty()) TextButton(enabled = !pinging, onClick = {
                            val snapshot = profiles
                            scope.launch {
                                pinging = true
                                pings.clear()
                                try { for (profile in snapshot) pings[profile.id] = PingHelper.measurePing(context, profile) }
                                finally { pinging = false }
                            }
                        }) { Text(if (pinging) "Пинг…" else "Пинг") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { adding = true; error = "" },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = CircleShape,
                        ) { Text("Добавить", maxLines = 1) }
                        OutlinedButton(
                            enabled = !refreshing,
                            onClick = {
                                scope.launch {
                                    if (subscriptions.isEmpty()) {
                                        snack.showSnackbar("Нет HTTP/HTTPS-подписок для обновления")
                                        return@launch
                                    }
                                    refreshing = true
                                    try {
                                        val res = store.refreshAllSubscriptions()
                                        snack.showSnackbar(
                                            if (res.failed == 0) "Обновлено подписок: ${res.refreshedOk}"
                                            else "Обновлено: ${res.refreshedOk}, ошибок: ${res.failed}"
                                        )
                                    } finally {
                                        refreshing = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            shape = CircleShape,
                        ) { Text(if (refreshing) "Обновление…" else "Обновить", maxLines = 1) }
                    }
                    if (loadedProfiles != null && profiles.isEmpty()) Text(
                        "Добавьте конфиг mrtt:// или подписку http(s):// / mrttsub://: вставьте из буфера, выберите файл или отсканируйте QR.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            profiles.groupBy { it.groupId }.forEach { (id, entries) ->
                val label = groups.firstOrNull { it.id == id }?.name
                val sub = subscriptions.firstOrNull { it.groupId == id && id.isNotBlank() }
                if (!label.isNullOrBlank()) item(key = "group:$id") {
                    Row(
                        Modifier.fillMaxWidth().background(listFill).padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (sub != null) {
                            TextButton(onClick = { deletingSubscription = sub }) {
                                Text("Удалить подписку", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                items(entries, key = { "profile:${it.id}" }) { profile ->
                    MrttProfileRow(profile, profile.id == active, profile.id in ownerProfiles, pings[profile.id], Modifier.background(listFill), onSelect = {
                        scope.launch {
                            if (active == profile.id) onOpened()
                            else if (running || connecting || reconnecting) snack.showSnackbar("Отключитесь, чтобы сменить профиль")
                            else { store.applyProfile(context, profile.id); onOpened() }
                        }
                    }, onOpenTransport = {
                        scope.launch {
                            if (active == profile.id) onOpenTransport()
                            else if (running || connecting || reconnecting) snack.showSnackbar("Отключитесь, чтобы сменить профиль")
                            else { store.applyProfile(context, profile.id); onOpenTransport() }
                        }
                    }, onShare = { sharing = profile }, onRename = { rename = true; edit = profile },
                        onEdit = { rename = false; edit = profile }, onDelete = { deleting = profile })
                }
            }
            if (profiles.isNotEmpty()) item(key = "profiles-bottom") {
                Spacer(Modifier.fillMaxWidth().height(16.dp)
                    .background(listFill, RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp)))
            }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }

    if (adding) MrttDialog(onDismissRequest = { if (!saving) { adding = false; error = "" } },
        title = { Text("Добавить профиль или подписку", fontWeight = FontWeight.Bold) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(input, { input = it.take(512_000); error = "" }, Modifier.fillMaxWidth(),
                    label = { Text("mrtt://, mrttsub:// или http(s):// подписка", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    minLines = 2, maxLines = 5, shape = MaterialTheme.shapes.small)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        enabled = !saving,
                        onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = cb?.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim()
                            if (clip.isEmpty()) error = "Буфер обмена пуст."
                            else { input = clip.take(512_000); error = "" }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("Буфер", maxLines = 1) }
                    OutlinedButton(
                        enabled = !saving,
                        onClick = { filePicker.launch("*/*") },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("Файл", maxLines = 1) }
                    OutlinedButton(
                        enabled = !saving,
                        onClick = { scanQr() },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) { Text("QR", maxLines = 1) }
                }
                Text("Поддерживаются любые подписки (HTTP/HTTPS, Base64, смешанные списки): импортируются только конфиги MRTT.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (error.isNotBlank()) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }, confirmButton = {
            Button(enabled = !saving && input.isNotBlank(), onClick = {
                val text = input.trim()
                scope.launch {
                    saving = true
                    try {
                        val httpUrls = SubscriptionImport.extractHttpSubscriptionUrls(text)
                        if (httpUrls.isNotEmpty()) {
                            var addedSubs = 0
                            var lastError: String? = null
                            for (u in httpUrls) {
                                store.addSubscription(u).fold(
                                    onSuccess = { addedSubs++ },
                                    onFailure = { lastError = it.message ?: "Не удалось загрузить подписку" }
                                )
                            }
                            if (addedSubs == 0) {
                                error = lastError ?: "Не удалось добавить подписку."
                            } else {
                                input = ""
                                adding = false
                                if (!running && !connecting && !reconnecting && active.isBlank()) {
                                    val first = store.profiles.first().firstOrNull()
                                    if (first != null) store.applyProfile(context, first.id)
                                }
                                snack.showSnackbar("Добавлено подписок: $addedSubs")
                            }
                        } else {
                            val imported = withContext(Dispatchers.IO) { SubscriptionImport.parsePayload(text) }
                            if (imported == null || imported.profiles.isEmpty()) {
                                error = "В тексте не найдено конфигов MRTT."
                            } else {
                                val group = if (text.startsWith(LegacyMrttLink.SUBSCRIPTION_SCHEME, true) || imported.profiles.size > 1)
                                    store.resolveGroupIdForImport(imported.subscriptionName?.takeIf(String::isNotBlank) ?: "Подписка MRTT") else ""
                                imported.profiles.forEach { store.saveProfile(it.copy(groupId = group)) }
                                input = ""
                                adding = false
                                if (!running && !connecting && !reconnecting && imported.profiles.size == 1) {
                                    store.applyProfile(context, imported.profiles.first().id)
                                    onOpened()
                                } else snack.showSnackbar("Добавлено профилей: ${imported.profiles.size}")
                            }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: "Не удалось сохранить профиль." }
                    finally { saving = false }
                }
            }) { Text(if (saving) "Загрузка…" else "Добавить") }
        }, dismissButton = { OutlinedButton(enabled = !saving, onClick = { adding = false; error = "" }) { Text("Отмена") } })

    edit?.let { profile ->
        var name by remember(profile.id) { mutableStateOf(profile.name) }
        var peer by remember(profile.id) { mutableStateOf(profile.peer) }
        var password by remember(profile.id) { mutableStateOf(profile.password) }
        var canChangePeer by remember(profile.id) { mutableStateOf(false) }
        LaunchedEffect(profile.id) { canChangePeer = !TurnBindings(context).hasBinding(profile.id, profile.peer) }
        MrttDialog(onDismissRequest = { edit = null }, title = { Text(if (rename) "Переименовать" else "Данные профиля") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(100) }, label = { Text("Название") }, singleLine = true, shape = CircleShape)
                if (!rename) {
                    OutlinedTextField(peer, { peer = it.filterNot(Char::isWhitespace).take(270) }, enabled = canChangePeer,
                        label = { Text("Адрес сервера") }, singleLine = true, shape = CircleShape)
                    OutlinedTextField(password, { password = it.take(256) }, label = { Text("Пароль подключения") }, singleLine = true,
                        shape = CircleShape, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                }
            }
        }, confirmButton = {
            Button(enabled = name.isNotBlank() && peer.isNotBlank() && password.none { it == '|' || it.isISOControl() }, onClick = {
                scope.launch {
                    store.saveProfile(profile.copy(name = name.trim(), peer = peer, password = password))
                    if (profile.id == active && !running && !connecting) store.applyProfile(context, profile.id)
                    edit = null
                }
            }) { Text("Сохранить") }
        }, dismissButton = { OutlinedButton(onClick = { edit = null }) { Text("Отмена") } })
    }
    deleting?.let { profile ->
        MrttDialog(onDismissRequest = { deleting = null }, title = { Text("Удалить профиль") },
            text = { Text("Удалить «${profile.name}» из приложения? На сервере конфиг останется.") },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        if (profile.id == active && (running || connecting || reconnecting)) {
                            TunnelControl.stop(context)
                        }
                        store.deleteProfile(profile.id)
                        deleting = null
                    }
                }) { Text("Удалить") }
            },
            dismissButton = { OutlinedButton(onClick = { deleting = null }) { Text("Отмена") } })
    }
    deletingSubscription?.let { sub ->
        MrttDialog(onDismissRequest = { deletingSubscription = null }, title = { Text("Удалить подписку") },
            text = { Text("Удалить подписку «${sub.name}» и все её профили из приложения?") },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        val activeInSub = profiles.any { it.id == active && it.groupId == sub.groupId }
                        if (activeInSub && (running || connecting || reconnecting)) {
                            TunnelControl.stop(context)
                        }
                        store.deleteSubscription(sub.id)
                        deletingSubscription = null
                    }
                }) { Text("Удалить") }
            },
            dismissButton = { OutlinedButton(onClick = { deletingSubscription = null }) { Text("Отмена") } })
    }
    sharing?.let { ExportProfileSheet(it, onDismissRequest = { sharing = null }) }
}

@Composable
private fun MrttProfileRow(profile: ConnectionProfile, active: Boolean, owner: Boolean, ping: Long?, modifier: Modifier, onSelect: () -> Unit,
    onOpenTransport: () -> Unit, onShare: () -> Unit, onRename: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().clickable(onClick = onSelect).padding(start = 18.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (active) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
            contentDescription = if (active) "Активный профиль" else null,
            tint = if (active) colors.primary else colors.onSurfaceVariant, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(profile.name, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (owner) "Главный профиль · ${profile.peer}" else profile.peer, style = MaterialTheme.typography.bodySmall,
                color = if (owner) colors.primary else colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (ping != null) Text(if (ping < 0) "нет ответа" else "$ping мс", style = MaterialTheme.typography.labelMedium,
            color = if (ping < 0) colors.error else colors.onSurfaceVariant)
        IconButton(onClick = onOpenTransport) {
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Открыть настройки транспорта")
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Действия с профилем") }
            MrttMenu(expanded = menu, onDismissRequest = { menu = false }) {
                listOf("Поделиться: ссылка и QR" to onShare, "Изменить данные" to onEdit,
                    "Переименовать" to onRename, "Удалить" to onDelete).forEach { (label, action) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; action() })
                }
            }
        }
    }
}
