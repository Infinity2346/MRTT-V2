package com.mrtt.client

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.mrtt.client.ui.mrttGlass
import com.mrtt.client.ui.MrttDialog

@Composable
private fun LiveTrafficSpeedWidget(running: Boolean) {
    var rxSpeed by remember { mutableStateOf(0L) }
    var txSpeed by remember { mutableStateOf(0L) }
    val rxHistory = remember { mutableStateListOf<Float>() }
    val txHistory = remember { mutableStateListOf<Float>() }

    LaunchedEffect(running) {
        if (!running) {
            rxSpeed = 0L
            txSpeed = 0L
            rxHistory.clear()
            txHistory.clear()
            return@LaunchedEffect
        }
        var lastRx = android.net.TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        var lastTx = android.net.TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
        while (true) {
            kotlinx.coroutines.delay(1000L)
            val nowRx = android.net.TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            val nowTx = android.net.TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            val dRx = (nowRx - lastRx).coerceAtLeast(0L)
            val dTx = (nowTx - lastTx).coerceAtLeast(0L)
            lastRx = nowRx
            lastTx = nowTx
            rxSpeed = dRx
            txSpeed = dTx
            rxHistory.add(dRx.toFloat())
            txHistory.add(dTx.toFloat())
            if (rxHistory.size > 30) rxHistory.removeAt(0)
            if (txHistory.size > 30) txHistory.removeAt(0)
        }
    }

    if (!running) return

    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.tertiary
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.padding(top = 6.dp).widthIn(max = 260.dp).fillMaxWidth(),
    ) {
        androidx.compose.foundation.Canvas(
            modifier = Modifier.fillMaxWidth().height(36.dp)
        ) {
            val maxVal = maxOf(
                rxHistory.maxOrNull() ?: 1f,
                txHistory.maxOrNull() ?: 1f,
                1024f,
            )
            fun drawLineSeries(series: List<Float>, color: androidx.compose.ui.graphics.Color) {
                if (series.size < 2) return
                val path = androidx.compose.ui.graphics.Path()
                val stepX = size.width / (series.size - 1).coerceAtLeast(1)
                series.forEachIndexed { idx, v ->
                    val x = idx * stepX
                    val y = size.height - (v / maxVal).coerceIn(0f, 1f) * (size.height - 4f) - 2f
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    color = color,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f),
                )
            }
            drawLineSeries(rxHistory, primary)
            drawLineSeries(txHistory, secondary)
        }
        Text(
            text = "↓ ${formatBytesPerSec(rxSpeed)}   ↑ ${formatBytesPerSec(txSpeed)}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatBytesPerSec(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f MB/s", bytes / (1024f * 1024f))
        bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB/s", bytes / 1024f)
        else -> "$bytes B/s"
    }
}

@Composable
internal fun ConnectionHome(
    settingsStore: SettingsStore,
    openProfiles: () -> Unit,
    onConnectRequested: () -> Unit,
) {
    val context = LocalContext.current
    val peer by settingsStore.peer.collectAsStateWithLifecycle(initialValue = null)
    val profileName by settingsStore.currentProfileName.collectAsStateWithLifecycle(initialValue = "")
    val loadedProfileId by settingsStore.currentProfileId.collectAsStateWithLifecycle<String?>(initialValue = null)
    val profileId = loadedProfileId.orEmpty()
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val starting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val busy = starting || reconnecting
    val action = when {
        running || busy -> "Отключить"
        else -> "Подключить"
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val orbSize = minOf(260.dp, maxWidth, (maxHeight - if (running) 140.dp else 55.dp).coerceAtLeast(92.dp))
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ConnectionOrb(running, busy, action, Modifier.size(orbSize)) {
                    when {
                        running || busy -> TunnelControl.stop(context)
                        profileId.isBlank() || peer.isNullOrBlank() ->
                            android.widget.Toast.makeText(context, "Сначала выберите профиль", android.widget.Toast.LENGTH_SHORT).show()
                        else -> MainActivity.currentActivity?.prepareVpnThen {
                            onConnectRequested()
                            TunnelControl.startFromSavedSettings(context)
                        }
                    }
                }
                Text(
                    when {
                        reconnecting -> "Переподключение"
                        starting -> "Подключение"
                        running -> "Подключено"
                        else -> "Отключено"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (running || busy) colors.primary else colors.onSurfaceVariant,
                )
                ConnectionUptime()
                if (running) TrafficRates()
                LiveTrafficSpeedWidget(running = running)
                if (running || busy) {
                    val workers by TunnelManager.activeWorkers.collectAsStateWithLifecycle()
                    Text("Воркеров: $workers", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
        }
        val profileShape = RoundedCornerShape(24.dp)
        val chosen = profileId.isNotBlank() && profileName.isNotBlank()
        Surface(onClick = openProfiles, modifier = Modifier.fillMaxWidth().mrttGlass(profileShape),
            shape = profileShape, color = Color.Transparent, contentColor = colors.onSurface) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                Text(if (chosen) profileName else if (loadedProfileId == null) "" else "Профиль не выбран", style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (chosen) peer.orEmpty() else if (loadedProfileId == null) "" else "Нажмите, чтобы выбрать", style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ConnectionUptime() {
    val since by TunnelManager.connectedSinceMs.collectAsStateWithLifecycle()
    var seconds by remember(since) { mutableStateOf(0L) }
    LaunchedEffect(since) {
        while (since > 0) {
            seconds = ((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0)
            delay(1000)
        }
    }
    Text(String.format(Locale.getDefault(), "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60),
        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .7f))
}

@Composable
internal fun BindingDialog(profileId: String, peer: String, initialProvider: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(initialProvider) }
    var input by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val bindings = remember(context) { TurnBindings(context) }
    var linked by remember(bindings, profileId, peer) { mutableStateOf(false) }
    LaunchedEffect(bindings, profileId, peer) { linked = bindings.hasBinding(profileId, peer) }
    MrttDialog(
        onDismissRequest = onClose,
        title = { Text("Серверная привязка") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = { provider = "vk" }) {
                    Text(if (provider == "vk") "✓ Серверная привязка VK" else "Серверная привязка VK")
                }
                TextButton(onClick = { provider = "max" }) {
                    Text(if (provider == "max") "✓ Серверная привязка MAX" else "Серверная привязка MAX")
                }
                Text("Импортируйте JSON от владельца сервера для выбранного профиля ($peer). Ранее импортированные по адресу привязки нужно импортировать заново.")
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(4096) },
                    label = { Text("Конфигурация привязки") },
                    visualTransformation = PasswordVisualTransformation(),
                    shape = MaterialTheme.shapes.small,
                    maxLines = 4,
                )
                if (message.isNotEmpty()) Text(message)
                if (linked) {
                    TextButton(onClick = {
                        scope.launch {
                            message = withContext(Dispatchers.IO) {
                                runCatching { bindings.remove(profileId, peer) }
                                    .fold({ "Привязка удалена для $peer" }, { "Не удалось удалить привязку" })
                            }
                            linked = bindings.hasBinding(profileId, peer)
                        }
                    }) { Text("Удалить привязку: $peer") }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = input.isNotBlank() && !saving,
                onClick = {
                    saving = true
                    val configText = input
                    val selectedProvider = provider
                    scope.launch {
                        message = withContext(Dispatchers.IO) {
                            runCatching { bindings.save(profileId, peer, configText, selectedProvider) }
                                .fold({ "${it.label} сохранена для ${it.peer}" }, { "Не удалось импортировать конфигурацию выбранного режима" })
                        }
                        linked = bindings.hasBinding(profileId, peer)
                        input = ""
                        saving = false
                    }
                },
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
    )
}

/** Скорость без графика, как в MRTT 1.0. */
@Composable
private fun TrafficRates() {
    val samples by TunnelManager.trafficRates.collectAsStateWithLifecycle()
    val (download, upload) = samples.lastOrNull() ?: (0L to 0L)
    Text(
        String.format(Locale.getDefault(), "↓ %.2f   ↑ %.2f Мбит/с", download * 0.000008, upload * 0.000008),
        style = MaterialTheme.typography.bodyMedium,
    )
}
