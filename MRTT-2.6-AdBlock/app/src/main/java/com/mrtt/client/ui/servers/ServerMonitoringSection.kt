package com.mrtt.client.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrtt.client.AdminApiClient
import com.mrtt.client.MRTTColors
import com.mrtt.client.ManagedServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class ServerGpuTelemetry(
    val available: Boolean = false,
    val name: String = "",
    val percent: Float = 0f,
    val memUsedMb: Long = 0L,
    val memTotalMb: Long = 0L,
    val memPercent: Float = 0f,
    val tempC: Int = 0,
)

private data class ServerTelemetry(
    val timestamp: Long = 0L,
    val hostname: String = "",
    val uptimeSeconds: Long = 0L,
    val goVersion: String = "",
    val natType: String = "",
    val cpuPercent: Float = 0f,
    val cpuCores: Int = 0,
    val load1m: Double = 0.0,
    val load5m: Double = 0.0,
    val load15m: Double = 0.0,
    val ramTotalBytes: Long = 0L,
    val ramUsedBytes: Long = 0L,
    val ramPercent: Float = 0f,
    val swapTotalBytes: Long = 0L,
    val swapUsedBytes: Long = 0L,
    val diskTotalBytes: Long = 0L,
    val diskUsedBytes: Long = 0L,
    val diskPercent: Float = 0f,
    val gpu: ServerGpuTelemetry = ServerGpuTelemetry(),
    val goHeapBytes: Long = 0L,
    val goSysBytes: Long = 0L,
    val goroutines: Int = 0,
    val openFds: Int = 0,
    val activeWorkers: Int = 0,
    val totalConns: Long = 0L,
    val activeDevices: Int = 0,
    val totalDevices: Int = 0,
    val totalPasswords: Int = 0,
    val activePasswords: Int = 0,
    val netRxTotal: Long = 0L,
    val netTxTotal: Long = 0L,
    val netRxBps: Double = 0.0,
    val netTxBps: Double = 0.0,
    val tunnelUpBytes: Long = 0L,
    val tunnelDownBytes: Long = 0L,
    val tunnelUpBps: Double = 0.0,
    val tunnelDownBps: Double = 0.0,
    val loggingEnabled: Boolean = false,
    val logLinesCount: Int = 0,
    val logDropped: Long = 0L,
)

private fun parseServerTelemetry(o: JSONObject): ServerTelemetry {
    val g = o.optJSONObject("gpu")
    val gpu = if (g != null) {
        ServerGpuTelemetry(
            available = g.optBoolean("available", false),
            name = g.optString("name", ""),
            percent = g.optDouble("percent", 0.0).toFloat(),
            memUsedMb = g.optLong("mem_used_mb", 0L),
            memTotalMb = g.optLong("mem_total_mb", 0L),
            memPercent = g.optDouble("mem_percent", 0.0).toFloat(),
            tempC = g.optInt("temp_c", 0),
        )
    } else ServerGpuTelemetry()
    return ServerTelemetry(
        timestamp = o.optLong("timestamp", 0L),
        hostname = o.optString("hostname", ""),
        uptimeSeconds = o.optLong("uptime_seconds", 0L),
        goVersion = o.optString("go_version", ""),
        natType = o.optString("nat_type", ""),
        cpuPercent = o.optDouble("cpu_percent", 0.0).toFloat().coerceIn(0f, 100f),
        cpuCores = o.optInt("cpu_cores", 0),
        load1m = o.optDouble("load_1m", 0.0),
        load5m = o.optDouble("load_5m", 0.0),
        load15m = o.optDouble("load_15m", 0.0),
        ramTotalBytes = o.optLong("ram_total_bytes", 0L),
        ramUsedBytes = o.optLong("ram_used_bytes", 0L),
        ramPercent = o.optDouble("ram_percent", 0.0).toFloat().coerceIn(0f, 100f),
        swapTotalBytes = o.optLong("swap_total_bytes", 0L),
        swapUsedBytes = o.optLong("swap_used_bytes", 0L),
        diskTotalBytes = o.optLong("disk_total_bytes", 0L),
        diskUsedBytes = o.optLong("disk_used_bytes", 0L),
        diskPercent = o.optDouble("disk_percent", 0.0).toFloat().coerceIn(0f, 100f),
        gpu = gpu,
        goHeapBytes = o.optLong("go_heap_bytes", 0L),
        goSysBytes = o.optLong("go_sys_bytes", 0L),
        goroutines = o.optInt("goroutines", 0),
        openFds = o.optInt("open_fds", 0),
        activeWorkers = o.optInt("active_workers", 0),
        totalConns = o.optLong("total_conns", 0L),
        activeDevices = o.optInt("active_devices", 0),
        totalDevices = o.optInt("total_devices", 0),
        totalPasswords = o.optInt("total_passwords", 0),
        activePasswords = o.optInt("active_passwords", 0),
        netRxTotal = o.optLong("net_rx_total", 0L),
        netTxTotal = o.optLong("net_tx_total", 0L),
        netRxBps = o.optDouble("net_rx_bps", 0.0),
        netTxBps = o.optDouble("net_tx_bps", 0.0),
        tunnelUpBytes = o.optLong("tunnel_up_bytes", 0L),
        tunnelDownBytes = o.optLong("tunnel_down_bytes", 0L),
        tunnelUpBps = o.optDouble("tunnel_up_bps", 0.0),
        tunnelDownBps = o.optDouble("tunnel_down_bps", 0.0),
        loggingEnabled = o.optBoolean("logging_enabled", false),
        logLinesCount = o.optInt("log_lines_count", 0),
        logDropped = o.optLong("log_dropped", 0L),
    )
}

private suspend fun ManagedServer.monitoringApi(
    path: String,
    body: JSONObject? = null,
): AdminApiClient.Result<JSONObject> {
    AdminApiClient.configureServer(ip, apiPort, adminCertPin)
    return AdminApiClient.manage(ip, apiPort, adminApiToken, path, body)
}

@Composable
internal fun ServerMonitoringSection(server: ManagedServer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var telemetry by remember(server.id) { mutableStateOf<ServerTelemetry?>(null) }
    var logs by remember(server.id) { mutableStateOf<List<String>>(emptyList()) }
    var logFilter by remember(server.id) { mutableStateOf("") }
    var liveEnabled by remember(server.id) { mutableStateOf(true) }
    var loading by remember(server.id) { mutableStateOf(true) }
    var togglingLogs by remember(server.id) { mutableStateOf(false) }
    var clearingLogs by remember(server.id) { mutableStateOf(false) }
    var errorMessage by remember(server.id) { mutableStateOf<String?>(null) }
    var statusMessage by remember(server.id) { mutableStateOf<String?>(null) }
    var pendingExportText by remember(server.id) { mutableStateOf<String?>(null) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        val content = pendingExportText
        pendingExportText = null
        if (uri != null && content != null) {
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                }.isSuccess
                withContext(Dispatchers.Main) {
                    statusMessage = if (ok) "Файл успешно сохранён." else "Не удалось записать файл."
                }
            }
        }
    }

    suspend fun fetchOnce(fetchLogs: Boolean) {
        when (val res = server.monitoringApi("/admin/monitoring")) {
            is AdminApiClient.Result.Success -> {
                val parsed = parseServerTelemetry(res.value)
                telemetry = parsed
                errorMessage = null
                if (fetchLogs || parsed.loggingEnabled || parsed.logLinesCount > 0) {
                    when (val logRes = server.monitoringApi("/admin/logs?limit=300")) {
                        is AdminApiClient.Result.Success -> {
                            val arr = logRes.value.optJSONArray("lines")
                            logs = if (arr != null) List(arr.length()) { arr.optString(it) } else emptyList()
                        }
                        is AdminApiClient.Result.Failure -> Unit
                    }
                }
            }
            is AdminApiClient.Result.Failure -> {
                errorMessage = res.message
            }
        }
        loading = false
    }

    LaunchedEffect(server.id, liveEnabled) {
        while (isActive) {
            try {
                fetchOnce(fetchLogs = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorMessage = e.message ?: "Ошибка подключения к серверу"
                loading = false
            }
            if (!liveEnabled) break
            delay(2000L)
        }
    }

    val navReserve = LocalNavBarBottomReserve.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp + navReserve),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Панель управления: реальное время + экспорт
        AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (liveEnabled && errorMessage == null) {
                        BoundAccountDot(size = 12.dp, color = MRTTColors.connected, description = "Обновление в реальном времени")
                    }
                    Column {
                        Text(
                            if (liveEnabled) "Реальное время (2 с)" else "На паузе",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        telemetry?.let { t ->
                            Text(
                                "${t.hostname.ifBlank { server.ip }} · Uptime: ${formatUptime(t.uptimeSeconds)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                IconButton(onClick = { scope.launch { fetchOnce(fetchLogs = true) } }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Обновить")
                }
                FilterChip(
                    selected = liveEnabled,
                    onClick = { liveEnabled = !liveEnabled },
                    label = { Text(if (liveEnabled) "Live" else "Пауза") },
                    shape = CircleShape,
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    modifier = Modifier.weight(1f),
                    shape = CircleShape,
                    enabled = telemetry != null,
                    onClick = {
                        val snap = telemetry ?: return@Button
                        scope.launch {
                            val fullLogs = when (val r = server.monitoringApi("/admin/logs?limit=4000")) {
                                is AdminApiClient.Result.Success -> {
                                    val arr = r.value.optJSONArray("lines")
                                    if (arr != null) List(arr.length()) { arr.optString(it) } else logs
                                }
                                is AdminApiClient.Result.Failure -> logs
                            }
                            pendingExportText = buildServerStatsReport(server, snap, fullLogs)
                            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                            saveFileLauncher.launch("mrtt_server_stats_$stamp.txt")
                        }
                    },
                ) { Text("Скачать статистику", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            statusMessage?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        if (loading && telemetry == null) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }

        errorMessage?.let { msg ->
            AppSectionCard(color = MaterialTheme.colorScheme.errorContainer) {
                Text(
                    "Не удалось получить статистику: $msg\nУбедитесь, что на VPS установлена обновлённая версия mrtt-server.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }

        telemetry?.let { t ->
            // Круговая статистика 2x2: CPU, RAM, Диск, GPU
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Ресурсы сервера", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularMetricGauge(
                        title = "CPU",
                        percent = t.cpuPercent,
                        centerText = "${t.cpuPercent.toInt()}%",
                        subtitle = "${t.cpuCores} ядер · LA %.2f".format(Locale.US, t.load1m),
                        modifier = Modifier.weight(1f),
                    )
                    CircularMetricGauge(
                        title = "Память (RAM)",
                        percent = t.ramPercent,
                        centerText = "${t.ramPercent.toInt()}%",
                        subtitle = "${formatSizeShort(t.ramUsedBytes)} / ${formatSizeShort(t.ramTotalBytes)}",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularMetricGauge(
                        title = "Диск (/)",
                        percent = t.diskPercent,
                        centerText = "${t.diskPercent.toInt()}%",
                        subtitle = "${formatSizeShort(t.diskUsedBytes)} / ${formatSizeShort(t.diskTotalBytes)}",
                        modifier = Modifier.weight(1f),
                    )
                    if (t.gpu.available) {
                        val gpuSub = buildString {
                            if (t.gpu.memTotalMb > 0) append("${t.gpu.memUsedMb}/${t.gpu.memTotalMb} МБ")
                            if (t.gpu.tempC > 0) {
                                if (isNotEmpty()) append(" · ")
                                append("${t.gpu.tempC}°C")
                            }
                            if (isEmpty()) append(t.gpu.name.ifBlank { "GPU" })
                        }
                        CircularMetricGauge(
                            title = "GPU",
                            percent = t.gpu.percent,
                            centerText = "${t.gpu.percent.toInt()}%",
                            subtitle = gpuSub,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        CircularMetricGauge(
                            title = "GPU",
                            percent = 0f,
                            centerText = "Нет",
                            subtitle = "На VPS нет GPU",
                            muted = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (t.gpu.available && t.gpu.name.isNotBlank()) {
                    Text(
                        "GPU: ${t.gpu.name}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (t.swapTotalBytes > 0) {
                    Text(
                        "Swap: ${formatSizeShort(t.swapUsedBytes)} / ${formatSizeShort(t.swapTotalBytes)} · Load Avg: %.2f / %.2f / %.2f"
                            .format(Locale.US, t.load1m, t.load5m, t.load15m),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Воркеры, сессии и рантайм MRTT
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Воркеры и сессии MRTT", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Активных воркеров", value = "${t.activeWorkers}", modifier = Modifier.weight(1f))
                    InfoStat(label = "Всего подключений", value = "${t.totalConns}", modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Активных устройств", value = "${t.activeDevices} / ${t.totalDevices}", modifier = Modifier.weight(1f))
                    InfoStat(label = "Активных конфигов", value = "${t.activePasswords} / ${t.totalPasswords}", modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Go Heap / Sys", value = "${formatSizeShort(t.goHeapBytes)} / ${formatSizeShort(t.goSysBytes)}", modifier = Modifier.weight(1f))
                    InfoStat(label = "Горутины / FD", value = "${t.goroutines} / ${t.openFds}", modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "NAT", value = t.natType.ifBlank { "—" }, modifier = Modifier.weight(1f))
                    InfoStat(label = "Runtime", value = t.goVersion.ifBlank { "—" }, modifier = Modifier.weight(1f))
                }
            }

            // Сеть и скорость
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Сеть и трафик", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Сервер ↓ RX", value = formatSpeed(t.netRxBps), modifier = Modifier.weight(1f))
                    InfoStat(label = "Сервер ↑ TX", value = formatSpeed(t.netTxBps), modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Туннель ↓ Down", value = formatSpeed(t.tunnelDownBps), modifier = Modifier.weight(1f))
                    InfoStat(label = "Туннель ↑ Up", value = formatSpeed(t.tunnelUpBps), modifier = Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth()) {
                    InfoStat(label = "Всего туннель ↓", value = formatSizeShort(t.tunnelDownBytes), modifier = Modifier.weight(1f))
                    InfoStat(label = "Всего туннель ↑", value = formatSizeShort(t.tunnelUpBytes), modifier = Modifier.weight(1f))
                }
            }

            // Серверные логи с переключателем
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            "Подробные логи сервера",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            if (t.loggingEnabled)
                                "Запись ВКЛ · строк в буфере: ${t.logLinesCount}"
                            else
                                "Запись ВЫКЛ · включите, чтобы записывать все события, ошибки, RAWCONF и TURN",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = t.loggingEnabled,
                        enabled = !togglingLogs,
                        onCheckedChange = { enable ->
                            togglingLogs = true
                            scope.launch {
                                try {
                                    when (val r = server.monitoringApi("/admin/logs/toggle", JSONObject().put("enabled", enable))) {
                                        is AdminApiClient.Result.Success -> {
                                            telemetry = telemetry?.copy(
                                                loggingEnabled = r.value.optBoolean("enabled", enable),
                                                logLinesCount = r.value.optInt("total_lines", t.logLinesCount),
                                            )
                                            fetchOnce(fetchLogs = true)
                                        }
                                        is AdminApiClient.Result.Failure -> errorMessage = r.message
                                    }
                                } finally {
                                    togglingLogs = false
                                }
                            }
                        },
                    )
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        shape = CircleShape,
                        enabled = logs.isNotEmpty() || t.logLinesCount > 0,
                        onClick = {
                            scope.launch {
                                val fullLogs = when (val r = server.monitoringApi("/admin/logs?limit=4000")) {
                                    is AdminApiClient.Result.Success -> {
                                        val arr = r.value.optJSONArray("lines")
                                        if (arr != null) List(arr.length()) { arr.optString(it) } else logs
                                    }
                                    is AdminApiClient.Result.Failure -> logs
                                }
                                pendingExportText = fullLogs.joinToString("\n")
                                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                                saveFileLauncher.launch("mrtt_server_logs_$stamp.txt")
                            }
                        },
                    ) { Text("Скачать логи", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    OutlinedButton(
                        shape = CircleShape,
                        enabled = !clearingLogs && (logs.isNotEmpty() || t.logLinesCount > 0),
                        onClick = {
                            clearingLogs = true
                            scope.launch {
                                try {
                                    server.monitoringApi("/admin/logs/clear", JSONObject())
                                    logs = emptyList()
                                    telemetry = telemetry?.copy(logLinesCount = 0, logDropped = 0)
                                } finally {
                                    clearingLogs = false
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Filled.DeleteOutline, contentDescription = "Очистить логи", modifier = Modifier.size(18.dp))
                    }
                }

                if (logs.isNotEmpty()) {
                    OutlinedTextField(
                        value = logFilter,
                        onValueChange = { logFilter = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("Фильтр логов (RAW, TURN, ERROR, VK, MAX…)") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (logFilter.isNotEmpty()) {
                                IconButton(onClick = { logFilter = "" }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Очистить")
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    )
                    val filteredLogs = remember(logs, logFilter) {
                        val q = logFilter.trim()
                        val list = if (q.isEmpty()) logs else logs.filter { it.contains(q, ignoreCase = true) }
                        list.takeLast(120)
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 320.dp)
                            .background(
                                MaterialTheme.colorScheme.surfaceContainerLowest,
                                RoundedCornerShape(12.dp),
                            )
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                    ) {
                        Text(
                            text = if (filteredLogs.isEmpty()) "Совпадений не найдено" else filteredLogs.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } else {
                    Text(
                        if (t.loggingEnabled) "Ожидание новых событий сервера…" else "Логи пока не записаны. Включите переключатель выше.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CircularMetricGauge(
    title: String,
    percent: Float,
    centerText: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    muted: Boolean = false,
) {
    val clamped = percent.coerceIn(0f, 100f)
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val activeColor = when {
        muted -> MaterialTheme.colorScheme.outline
        clamped >= 85f -> MaterialTheme.colorScheme.error
        clamped >= 65f -> Color(0xFFFF9800)
        else -> MRTTColors.connected
    }
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(16.dp))
            .padding(vertical = 12.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        Box(modifier = Modifier.size(86.dp), contentAlignment = Alignment.Center) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 9.dp.toPx()
                val pad = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(pad, pad),
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                )
                if (!muted && clamped > 0f) {
                    drawArc(
                        color = activeColor,
                        startAngle = -90f,
                        sweepAngle = 360f * (clamped / 100f),
                        useCenter = false,
                        topLeft = Offset(pad, pad),
                        size = arcSize,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                    )
                }
            }
            Text(
                centerText,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatSizeShort(bytes: Long): String {
    if (bytes <= 0L) return "0 Б"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> "%.2f ГБ".format(Locale.US, gb)
        mb >= 1.0 -> "%.1f МБ".format(Locale.US, mb)
        kb >= 1.0 -> "%.0f КБ".format(Locale.US, kb)
        else -> "$bytes Б"
    }
}

private fun formatSpeed(bps: Double): String {
    if (bps <= 0.0) return "0 КБ/с"
    val kbps = bps / 1024.0
    val mbps = kbps / 1024.0
    return when {
        mbps >= 1.0 -> "%.2f МБ/с".format(Locale.US, mbps)
        else -> "%.1f КБ/с".format(Locale.US, kbps)
    }
}

private fun formatUptime(seconds: Long): String {
    if (seconds <= 0L) return "0м"
    val days = seconds / 86400
    val hours = (seconds % 86400) / 3600
    val mins = (seconds % 3600) / 60
    return buildString {
        if (days > 0) append("${days}д ")
        if (hours > 0 || days > 0) append("${hours}ч ")
        append("${mins}м")
    }
}

private fun buildServerStatsReport(
    server: ManagedServer,
    t: ServerTelemetry,
    logs: List<String>,
): String = buildString {
    val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    appendLine("=== MRTT Server Monitoring Report ===")
    appendLine("Дата: $date")
    appendLine("Сервер: ${server.name.ifBlank { "VPS" }} (${server.ip})")
    appendLine("Hostname: ${t.hostname}")
    appendLine("Uptime: ${formatUptime(t.uptimeSeconds)} (${t.uptimeSeconds} s)")
    appendLine("Runtime: ${t.goVersion} | NAT: ${t.natType}")
    appendLine()
    appendLine("--- Ресурсы ---")
    appendLine("CPU: %.1f%% (%d ядер) | Load Avg: %.2f / %.2f / %.2f".format(Locale.US, t.cpuPercent, t.cpuCores, t.load1m, t.load5m, t.load15m))
    appendLine("RAM: %.1f%% (%s / %s)".format(Locale.US, t.ramPercent, formatSizeShort(t.ramUsedBytes), formatSizeShort(t.ramTotalBytes)))
    if (t.swapTotalBytes > 0) {
        appendLine("Swap: ${formatSizeShort(t.swapUsedBytes)} / ${formatSizeShort(t.swapTotalBytes)}")
    }
    appendLine("Disk (/): %.1f%% (%s / %s)".format(Locale.US, t.diskPercent, formatSizeShort(t.diskUsedBytes), formatSizeShort(t.diskTotalBytes)))
    if (t.gpu.available) {
        appendLine("GPU: ${t.gpu.name} | %.1f%% | VRAM ${t.gpu.memUsedMb}/${t.gpu.memTotalMb} МБ | ${t.gpu.tempC}°C".format(Locale.US, t.gpu.percent))
    } else {
        appendLine("GPU: отсутствует")
    }
    appendLine()
    appendLine("--- Воркеры и процесс MRTT ---")
    appendLine("Активных воркеров: ${t.activeWorkers} | Всего подключений: ${t.totalConns}")
    appendLine("Активных устройств: ${t.activeDevices} / ${t.totalDevices}")
    appendLine("Активных конфигов: ${t.activePasswords} / ${t.totalPasswords}")
    appendLine("Go Heap: ${formatSizeShort(t.goHeapBytes)} | Go Sys: ${formatSizeShort(t.goSysBytes)}")
    appendLine("Горутины: ${t.goroutines} | Открытые FD: ${t.openFds}")
    appendLine()
    appendLine("--- Сеть ---")
    appendLine("Сервер RX: ${formatSpeed(t.netRxBps)} (всего ${formatSizeShort(t.netRxTotal)})")
    appendLine("Сервер TX: ${formatSpeed(t.netTxBps)} (всего ${formatSizeShort(t.netTxTotal)})")
    appendLine("Туннель Down: ${formatSpeed(t.tunnelDownBps)} (всего ${formatSizeShort(t.tunnelDownBytes)})")
    appendLine("Туннель Up: ${formatSpeed(t.tunnelUpBps)} (всего ${formatSizeShort(t.tunnelUpBytes)})")
    appendLine()
    appendLine("=== Серверные логи (сбор: ${if (t.loggingEnabled) "ВКЛ" else "ВЫКЛ"}, строк: ${logs.size}) ===")
    if (logs.isEmpty()) {
        appendLine("(нет записанных строк)")
    } else {
        logs.forEach { appendLine(it) }
    }
}
