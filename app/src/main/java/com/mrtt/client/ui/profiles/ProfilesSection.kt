package com.mrtt.client.ui.profiles

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.SettingsStore
import com.mrtt.client.TunnelManager
import com.mrtt.client.TunnelService
import com.mrtt.client.profiles.ConnectionProfile
import com.mrtt.client.profiles.ProfileRepository
import com.mrtt.client.showRaisedToast
import com.mrtt.client.tunnelPowerIsOn
import com.mrtt.client.ui.AppSectionCard
import com.mrtt.client.ui.CompactDropdownSetting
import com.mrtt.client.ui.common.ConfirmDialog
import com.mrtt.client.ui.common.FormField
import com.mrtt.client.ui.common.LinkShareDialog
import com.mrtt.client.ui.common.MrttFormDialog
import com.mrtt.client.ui.common.VkHashesButton
import com.mrtt.client.ui.common.rememberActionRunner
import com.mrtt.client.ui.common.splitVkHashes
import com.mrtt.client.ui.components.MrttScreen
import com.mrtt.client.ui.design.MrttStyleShapes
import com.mrtt.client.ui.dialogs.QrScannerDialog
import com.mrtt.client.ui.utils.formatMrttLink
import com.mrtt.client.ui.utils.isValidMaxGroupId
import com.mrtt.client.ui.utils.parseJitsiRoomInput
import com.mrtt.client.ui.utils.parseMrttLink
import java.io.ByteArrayOutputStream
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

@Composable
internal fun ProfilesTab(
    onOpenConnection: () -> Unit,
    onOpenTransport: () -> Unit = onOpenConnection,
) {
    MrttScreen {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProfilesSection(
                onOpenConnection = onOpenConnection,
                onOpenTransport = onOpenTransport,
            )
        }
    }
}

private fun pingTarget(url: String): Pair<String, Int>? = runCatching {
    val parsed = URL(url.trim())
    parsed.host.takeIf { it.isNotBlank() }?.let { it to if (parsed.port > 0) parsed.port else parsed.defaultPort }
}.getOrNull()

private fun readClipboardText(context: android.content.Context): String =
    context.getSystemService(ClipboardManager::class.java)
        ?.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()
        ?.trim()
        .orEmpty()

@Composable
internal fun ProfilesSection(
    onOpenConnection: () -> Unit = {},
    onOpenTransport: () -> Unit = {},
) {
    val uiContext = LocalContext.current
    val context = uiContext.applicationContext
    val repository = remember { ProfileRepository(context) }
    val profiles by repository.profiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeId by repository.activeId.collectAsStateWithLifecycle(initialValue = "")
    val tunnelRunning by TunnelManager.running.collectAsStateWithLifecycle()
    val tunnelStarting by TunnelManager.starting.collectAsStateWithLifecycle()
    val autoPausedForWifi by TunnelManager.autoPausedForWifi.collectAsStateWithLifecycle()
    val runner = rememberActionRunner()
    var adding by rememberSaveable { mutableStateOf(false) }
    var sharing by remember { mutableStateOf<Pair<String, String>?>(null) }
    var renaming by remember { mutableStateOf<ConnectionProfile?>(null) }
    var deleting by remember { mutableStateOf<ConnectionProfile?>(null) }
    // id профиля -> RTT в мс, -1 — не ответил; нет ключа — ещё не мерили.
    val pings = remember { mutableStateMapOf<String, Int>() }
    var pinging by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ConnectionProfile?>(null) }
    var pingSettings by remember { mutableStateOf(false) }
    var scanningQr by rememberSaveable { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val settingsStore = remember { SettingsStore(context) }
    val pingUrl by settingsStore.pingUrl.collectAsStateWithLifecycle(initialValue = SettingsStore.DEFAULT_PING_URL)
    val scope = rememberCoroutineScope()

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            scanningQr = true
        } else {
            context.showRaisedToast("Нужно разрешение на камеру для сканирования QR-кода")
        }
    }

    fun requestQrScan() {
        val granted = ContextCompat.checkSelfPermission(
            uiContext,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            scanningQr = true
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val importFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val readResult = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val size = input.read(buffer)
                            if (size < 0) break
                            total += size
                            require(total <= 2 * 1024 * 1024) { "Файл больше 2 МБ" }
                            output.write(buffer, 0, size)
                        }
                        output.toByteArray().toString(Charsets.UTF_8)
                    }
                }
            }
            readResult
                .onFailure { error ->
                    context.showRaisedToast(error.message ?: "Не удалось прочитать файл")
                }
                .onSuccess { content ->
                    if (content.isNullOrBlank()) {
                        context.showRaisedToast("Файл пуст или не удалось прочитать")
                    } else {
                        when (val added = repository.import(content)) {
                            null -> context.showRaisedToast("В файле не найдено профилей MRTT")
                            0 -> {
                                adding = false
                                context.showRaisedToast("Эти профили MRTT уже добавлены")
                            }
                            else -> {
                                adding = false
                                context.showRaisedToast("Добавлено профилей MRTT: $added")
                            }
                        }
                    }
                }
        }
    }

    LaunchedEffect(Unit) { repository.migrateLegacy() }

    val hasSubscriptions = remember(profiles) { profiles.any { it.subscriptionUrl.isNotBlank() } }

    AppSectionCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Профили", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (profiles.isNotEmpty()) {
                TextButton(
                    enabled = !pinging,
                    onClick = {
                        pinging = true
                        pings.clear()
                        scope.launch {
                            val target = pingTarget(pingUrl)
                            val slots = Semaphore(8)
                            profiles.map { profile ->
                                async {
                                    slots.withPermit {
                                        val ms = if (profile.id == activeId && tunnelRunning) {
                                            target?.let { TunnelManager.probeThroughTunnel(it.first, it.second) }
                                        } else {
                                            parseMrttLink(profile.link)?.let { TunnelManager.probeDirect(context, it.host, it.port) }
                                        }
                                        pings[profile.id] = ms ?: -1
                                    }
                                }
                            }.awaitAll()
                            pinging = false
                        }
                    },
                ) { Text(if (pinging) "Пинг..." else "Пинг") }
                IconButton(onClick = { pingSettings = true }) {
                    Icon(Icons.Filled.Settings, contentDescription = "Адрес проверки пинга")
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { adding = true },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MrttStyleShapes.control,
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Добавить", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                enabled = !refreshing,
                onClick = {
                    if (!hasSubscriptions) {
                        context.showRaisedToast("Нет HTTP/HTTPS-подписок для обновления")
                        return@OutlinedButton
                    }
                    refreshing = true
                    scope.launch {
                        val (ok, failed) = runCatching { repository.refreshSubscriptions() }.getOrDefault(0 to 1)
                        refreshing = false
                        context.showRaisedToast(
                            when {
                                ok == 0 && failed == 0 -> "Нет HTTP/HTTPS-подписок для обновления"
                                failed == 0 -> "Подписок обновлено: $ok"
                                ok == 0 -> "Не удалось обновить подписки: $failed"
                                else -> "Обновлено: $ok, ошибки: $failed"
                            },
                        )
                    }
                },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                shape = MrttStyleShapes.control,
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (refreshing) "Обновление..." else "Обновить", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (profiles.isEmpty()) {
            Text(
                "Добавьте конфиг mrtt://, подписку mrttsub:// или HTTP(S)-ссылку подписки — из буфера, файла или QR-кода. Из смешанных подписок сохраняются только профили MRTT.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        profiles.groupBy { it.group }.forEach { (group, items) ->
            if (group.isNotEmpty()) {
                Text(group, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items.forEach { profile ->
                ProfileRow(
                    profile = profile,
                    active = profile.id == activeId,
                    ping = pings[profile.id],
                    onSelect = {
                        when {
                            profile.id == activeId -> onOpenConnection()
                            tunnelRunning -> context.showRaisedToast("Отключитесь, чтобы сменить профиль")
                            else -> runner.run(after = onOpenConnection) { repository.activate(profile) }
                        }
                    },
                    onOpenTransport = {
                        when {
                            profile.id == activeId -> onOpenTransport()
                            tunnelRunning -> context.showRaisedToast("Отключитесь, чтобы сменить профиль")
                            else -> runner.run(after = onOpenTransport) { repository.activate(profile) }
                        }
                    },
                    onShare = { sharing = profile.name to profile.link },
                    onEdit = { editing = profile },
                    onRename = { renaming = profile },
                    onDelete = { deleting = profile },
                )
            }
        }
    }

    if (adding) {
        var text by rememberSaveable { mutableStateOf("") }
        MrttFormDialog(
            title = "Добавить профиль или подписку",
            onDismiss = { adding = false },
            confirmText = "Добавить",
            confirmEnabled = text.isNotBlank(),
            onConfirm = {
                runner.run {
                    when (val added = repository.import(text)) {
                        null -> context.showRaisedToast("Не найдено профилей MRTT или подписка недоступна")
                        0 -> {
                            adding = false
                            context.showRaisedToast("Эти профили MRTT уже добавлены")
                        }
                        else -> {
                            adding = false
                            context.showRaisedToast("Добавлено профилей MRTT: $added")
                        }
                    }
                }
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        val clip = readClipboardText(context)
                        if (clip.isBlank()) {
                            context.showRaisedToast("Буфер обмена пуст")
                        } else {
                            runner.run {
                                when (val added = repository.import(clip)) {
                                    null -> {
                                        text = clip
                                        context.showRaisedToast("Текст вставлен — проверьте ссылку")
                                    }
                                    0 -> {
                                        adding = false
                                        context.showRaisedToast("Эти профили MRTT уже добавлены")
                                    }
                                    else -> {
                                        adding = false
                                        context.showRaisedToast("Добавлено профилей MRTT: $added")
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                    shape = MrttStyleShapes.control,
                ) { Text("Буфер", maxLines = 1) }
                OutlinedButton(
                    onClick = { importFileLauncher.launch("*/*") },
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                    shape = MrttStyleShapes.control,
                ) { Text("Файл", maxLines = 1) }
                OutlinedButton(
                    onClick = ::requestQrScan,
                    modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                    shape = MrttStyleShapes.control,
                ) { Text("QR", maxLines = 1) }
            }
            FormField(
                value = text,
                onValueChange = { text = it.trim() },
                label = "Ссылка mrtt://, mrttsub:// или HTTP(S)",
                singleLine = false,
                minLines = 2,
            )
            Text(
                "Поддерживаются HTTP/HTTPS-ссылки подписок, буфер обмена, файлы и QR-код. Из смешанных подписок сохраняются только профили MRTT.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (scanningQr) {
        QrScannerDialog(
            onDismissRequest = { scanningQr = false },
            onQrCodeScanned = { raw ->
                scanningQr = false
                scope.launch {
                    when (val added = repository.import(raw)) {
                        null -> context.showRaisedToast("QR-код не содержит профилей MRTT или подписки")
                        0 -> {
                            adding = false
                            context.showRaisedToast("Эти профили MRTT уже добавлены")
                        }
                        else -> {
                            adding = false
                            context.showRaisedToast("Добавлено профилей MRTT: $added")
                        }
                    }
                }
            },
        )
    }
    sharing?.let { (title, link) -> LinkShareDialog(title = title, link = link, onDismiss = { sharing = null }) }
    editing?.let { profile ->
        ProfileEditDialog(
            profile = profile,
            onDismiss = { editing = null },
            onSave = { link -> editing = null; runner.run("Сохранено") { repository.updateLink(profile.id, link) } },
        )
    }
    if (pingSettings) {
        var url by remember { mutableStateOf(pingUrl) }
        val valid = url.trim().let { it.startsWith("https://") || it.startsWith("http://") }
        MrttFormDialog(
            title = "Адрес проверки",
            onDismiss = { pingSettings = false },
            confirmEnabled = valid && url.trim() != pingUrl,
            onConfirm = { pingSettings = false; runner.run { settingsStore.savePingUrl(url) } },
        ) {
            FormField(url, { url = it }, "URL для пинга")
            Text(
                "Подключённый профиль: TCP-соединение с этим адресом через туннель. Остальные: DTLS-рукопожатие с сервером напрямую по UDP.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    renaming?.let { profile ->
        var name by remember(profile) { mutableStateOf(profile.name) }
        MrttFormDialog(
            title = "Переименовать",
            onDismiss = { renaming = null },
            confirmEnabled = name.isNotBlank(),
            onConfirm = { renaming = null; runner.run { repository.rename(profile.id, name) } },
        ) { FormField(name, { name = it.take(64) }, "Название") }
    }
    deleting?.let { profile ->
        ConfirmDialog(
            title = "Удалить профиль",
            text = "Удалить «${profile.name}» из приложения? На сервере конфиг останется.",
            confirmText = "Удалить",
            onConfirm = {
                val deletingActive = profile.id == activeId
                deleting = null
                runner.run {
                    if (deletingActive && tunnelPowerIsOn(tunnelRunning, tunnelStarting, autoPausedForWifi)) {
                        runCatching {
                            context.startService(Intent(context, TunnelService::class.java).apply { action = "STOP" })
                        }
                    }
                    repository.delete(profile.id)
                }
            },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun ProfileRow(
    profile: ConnectionProfile,
    active: Boolean,
    ping: Int?,
    onSelect: () -> Unit,
    onOpenTransport: () -> Unit,
    onShare: () -> Unit,
    onEdit: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val link = remember(profile.link) { parseMrttLink(profile.link) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onSelect)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (active) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                contentDescription = if (active) "Активный профиль" else null,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f).padding(start = 10.dp)) {
                Text(
                    profile.name,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    link?.let { "${it.host}:${it.port}" }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (ping != null) {
                Text(
                    if (ping < 0) "нет ответа" else "$ping мс",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(start = 6.dp),
                    color = when {
                        ping < 0 -> MaterialTheme.colorScheme.error
                        ping < 150 -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        IconButton(onClick = onOpenTransport) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = "Открыть транспорт профиля ${profile.name}",
            )
        }
        IconButton(onClick = { menu = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Действия с профилем")
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Поделиться: ссылка и QR") }, onClick = { menu = false; onShare() })
                DropdownMenuItem(text = { Text("Изменить хеши и данные") }, onClick = { menu = false; onEdit() })
                DropdownMenuItem(text = { Text("Переименовать") }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun ProfileEditDialog(profile: ConnectionProfile, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val link = remember(profile.link) { parseMrttLink(profile.link) } ?: run { onDismiss(); return }
    var hashes by remember { mutableStateOf(link.hashes.joinToString(",")) }
    var maxGroup by remember { mutableStateOf(link.maxGroupId) }
    var jitsiRoom by remember { mutableStateOf(link.jitsiRoom.takeIf { it.isNotBlank() }?.let { "https://$it" }.orEmpty()) }
    var transport by remember { mutableStateOf(link.transport) }
    val hashList = splitVkHashes(hashes)
    val room = if (jitsiRoom.isBlank()) "" else parseJitsiRoomInput(jitsiRoom)
    val error = when {
        hashList.size > 6 -> "Не больше 6 хешей"
        hashList.any { it.length < 16 } -> "Хеш короче 16 символов"
        maxGroup.isNotBlank() && !isValidMaxGroupId(maxGroup.trim()) -> "Неверный ID группы MAX"
        room == null -> "Неверная ссылка на комнату Jitsi"
        else -> null
    }
    val rebuilt = if (error == null) {
        runCatching {
            formatMrttLink(
                host = link.host,
                peer = link.port,
                password = link.password,
                hashes = hashList,
                // Свои хеши заменяют VK-аккаунт сервера из ссылки, без хешей он остаётся.
                token = if (hashList.isEmpty()) link.vkAccessToken else "",
                maxGroupId = maxGroup.trim(),
                jitsiRoom = room.orEmpty(),
                jitsiSeats = if (room == link.jitsiRoom) link.jitsiSeats else 0,
                transport = transport,
            )
        }.getOrNull()
    } else {
        null
    }
    MrttFormDialog(
        title = profile.name,
        onDismiss = onDismiss,
        confirmEnabled = rebuilt != null && parseMrttLink(rebuilt) != link,
        onConfirm = { rebuilt?.let(onSave) },
    ) {
        CompactDropdownSetting(
            title = "Транспорт в ссылке",
            selectedKey = transport,
            options = listOf("" to "Не задан", "vk" to "VK", "jitsi" to "Jitsi"),
            enabled = true,
            onSelected = { transport = it },
        )
        VkHashesButton(hashes) { hashes = it }
        FormField(maxGroup, { maxGroup = it.trim() }, "ID группы MAX")
        FormField(jitsiRoom, { jitsiRoom = it }, "Ссылка на комнату Jitsi")
        Text(
            error ?: "Сервер и пароль не меняются. MAX в ссылку не попадает: его данные приватные.",
            style = MaterialTheme.typography.bodySmall,
            color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
