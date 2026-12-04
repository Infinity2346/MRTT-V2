package com.mrtt.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.MrttConstants
import com.mrtt.client.SettingsStore
import com.mrtt.client.TelemostApi
import com.mrtt.client.servers.ServerControl
import com.mrtt.client.servers.ServerRepository
import com.mrtt.client.showRaisedToast
import com.mrtt.client.ui.components.MrttGlassButton as Button
import com.mrtt.client.ui.design.MrttStyleShapes
import kotlinx.coroutines.launch

@Composable
internal fun TelemostRoomField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String = "Ссылка на встречу Телемост",
) {
    val context = LocalContext.current
    val parsedId = TelemostApi.parseRoomId(value)
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.trim()) },
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        placeholder = { Text("https://telemost.yandex.ru/j/...", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        isError = value.isNotBlank() && parsedId == null,
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 4.dp)) {
                if (parsedId != null) {
                    IconButton(
                        onClick = {
                            val url = TelemostApi.formatRoomUrl(parsedId)
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("Telemost", url))
                            context.showRaisedToast("Ссылка скопирована", Toast.LENGTH_SHORT)
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            Icons.Outlined.ContentCopy,
                            "Скопировать ссылку",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.primaryClip
                            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                            ?.takeIf { it.isNotBlank() }?.let { onValueChange(it.trim()) }
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        Icons.Outlined.ContentPaste,
                        "Вставить из буфера",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(
                    onClick = { onValueChange("") },
                    enabled = value.isNotEmpty(),
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        Icons.Filled.Delete,
                        "Очистить",
                        tint = MaterialTheme.colorScheme.error.copy(alpha = if (value.isNotEmpty()) 1f else 0.38f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        },
        modifier = Modifier.fillMaxWidth(),
        shape = MrttStyleShapes.control,
    )
}

@Composable
internal fun TelemostTransportSettings(
    settingsStore: SettingsStore,
    linkTelemostRoom: String,
    onLoginRequested: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val storedCookies by settingsStore.telemostCookies.collectAsStateWithLifecycle(initialValue = "")
    val storedRoom by settingsStore.telemostRoomOverride.collectAsStateWithLifecycle(initialValue = "")
    val storedWorkers by settingsStore.telemostWorkers.collectAsStateWithLifecycle(
        initialValue = MrttConstants.Tunnel.DEFAULT_TELEMOST_WORKERS,
    )
    val serversRepo = remember(context) { ServerRepository(context.applicationContext) }
    val servers by serversRepo.servers.collectAsStateWithLifecycle(initialValue = emptyList())

    val yandexLoggedIn = TelemostApi.hasSessionCookie(storedCookies)
    val effectiveRoomId = TelemostApi.parseRoomId(storedRoom) ?: TelemostApi.parseRoomId(linkTelemostRoom)
    var roomInput by remember { mutableStateOf("") }
    var busyCreating by remember { mutableStateOf(false) }
    var busySyncing by remember { mutableStateOf(false) }

    LaunchedEffect(storedRoom) {
        val formatted = TelemostApi.parseRoomId(storedRoom)?.let(TelemostApi::formatRoomUrl) ?: storedRoom
        if (roomInput != formatted) {
            roomInput = formatted
        }
    }

    AppSectionCard(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Яндекс Телемост", style = MaterialTheme.typography.titleMedium)
        Text(
            when {
                effectiveRoomId != null && yandexLoggedIn ->
                    "Яндекс привязан · активная встреча: ${TelemostApi.formatRoomUrl(effectiveRoomId)}"
                effectiveRoomId != null ->
                    "Встреча задана: ${TelemostApi.formatRoomUrl(effectiveRoomId)}. Убедитесь, что сервер MRTT тоже подключён к этой встрече."
                yandexLoggedIn ->
                    "Яндекс привязан. Нажмите «Создать новый звонок», чтобы получить свежую встречу на 24 часа."
                else ->
                    "Войдите в Яндекс для автоматического создания встреч (звонок остаётся активным без завершения) или вставьте готовую ссылку."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        TelemostRoomField(
            value = roomInput,
            onValueChange = { raw ->
                roomInput = raw
                val parsed = TelemostApi.parseRoomId(raw)
                scope.launch {
                    settingsStore.saveTelemostRoomOverride(parsed ?: raw.trim())
                }
            },
        )

        Button(
            onClick = onLoginRequested,
            enabled = !busyCreating && !busySyncing,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (yandexLoggedIn) "Перепривязать Яндекс" else "Войти в Яндекс и создать звонок")
        }

        if (yandexLoggedIn) {
            Button(
                onClick = {
                    busyCreating = true
                    scope.launch {
                        runCatching { TelemostApi.createConference(storedCookies) }
                            .onSuccess { conf ->
                                settingsStore.saveTelemostRoomOverride(conf.id)
                                roomInput = conf.uri
                                context.showRaisedToast(
                                    "Встреча создана: ${conf.id}",
                                    Toast.LENGTH_SHORT,
                                )
                            }
                            .onFailure { err ->
                                context.showRaisedToast(
                                    "Не удалось создать встречу: ${err.message ?: "ошибка"}",
                                    Toast.LENGTH_LONG,
                                )
                            }
                        busyCreating = false
                    }
                },
                enabled = !busyCreating && !busySyncing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (busyCreating) "Создаём встречу…" else "Создать новый звонок (24 ч)")
            }
        }

        val targetServer = servers.firstOrNull { it.hasSshAuth }
        if (effectiveRoomId != null && targetServer != null) {
            Button(
                onClick = {
                    busySyncing = true
                    scope.launch {
                        runCatching {
                            val control = ServerControl(context.applicationContext, targetServer)
                            val current = control.loadSettings()
                            control.saveSettings(
                                current.copy(telemostRoom = TelemostApi.formatRoomUrl(effectiveRoomId)),
                            )
                        }.onSuccess {
                            context.showRaisedToast(
                                "Комната применена на сервере ${targetServer.title}",
                                Toast.LENGTH_SHORT,
                            )
                        }.onFailure { err ->
                            context.showRaisedToast(
                                "Сервер: ${err.message ?: "не удалось применить"}",
                                Toast.LENGTH_LONG,
                            )
                        }
                        busySyncing = false
                    }
                },
                enabled = !busyCreating && !busySyncing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (busySyncing) "Применяем на сервере…"
                    else "Отправить комнату на сервер (${targetServer.title})",
                )
            }
        }

        CompactDropdownSetting(
            title = "Потоков Телемоста",
            selectedKey = storedWorkers.toString(),
            options = listOf(1, 2, 3, 4, 6).map { it.toString() to it.toString() },
            enabled = true,
            onSelected = { value ->
                val count = value.toIntOrNull() ?: MrttConstants.Tunnel.DEFAULT_TELEMOST_WORKERS
                scope.launch { settingsStore.saveTelemostWorkers(count) }
            },
        )

        if (yandexLoggedIn) {
            TextButton(
                onClick = {
                    scope.launch {
                        settingsStore.clearTelemostSession()
                        context.showRaisedToast("Сессия Яндекса очищена", Toast.LENGTH_SHORT)
                    }
                },
                modifier = Modifier.align(Alignment.End),
            ) {
                Text("Выйти из Яндекса")
            }
        }
    }
}
