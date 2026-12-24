package com.mrtt.client.ui

import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.AiAdAction
import com.mrtt.client.AiApiProviderConfig
import com.mrtt.client.AiContentKind
import com.mrtt.client.AiDecisionRecord
import com.mrtt.client.AiDomainMemory
import com.mrtt.client.AiLogCategory
import com.mrtt.client.AiModelPhase
import com.mrtt.client.AiProposalKind
import com.mrtt.client.AiProposalState
import com.mrtt.client.AiRegion
import com.mrtt.client.AiResourceMonitor
import com.mrtt.client.AiRouteAction
import com.mrtt.client.SettingsStore
import com.mrtt.client.SmartAiApiClient
import com.mrtt.client.SmartAiEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val fixKinds = setOf(AiProposalKind.RECONNECT, AiProposalKind.SEND_JOURNAL)

@Composable
fun AiTab() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bottomReserve = LocalNavBarBottomReserve.current

    LaunchedEffect(Unit) { SmartAiEngine.ensureInitialized(context) }

    val settings by SmartAiEngine.settings.collectAsStateWithLifecycle()
    val modelStatus by SmartAiEngine.modelStatus.collectAsStateWithLifecycle()
    val stats by SmartAiEngine.stats.collectAsStateWithLifecycle()
    val memory by SmartAiEngine.memory.collectAsStateWithLifecycle()
    val history by SmartAiEngine.history.collectAsStateWithLifecycle()
    val logs by SmartAiEngine.logs.collectAsStateWithLifecycle()
    val dnsBenchmark by SmartAiEngine.dnsBenchmark.collectAsStateWithLifecycle()
    val busy by SmartAiEngine.busy.collectAsStateWithLifecycle()
    val apiProviders by SmartAiEngine.apiProviders.collectAsStateWithLifecycle()
    var selectedApiPresetId by rememberSaveable { mutableStateOf("") }
    var showJsonImport by rememberSaveable { mutableStateOf(false) }
    var apiNameInput by rememberSaveable { mutableStateOf("") }
    var apiUrlInput by rememberSaveable { mutableStateOf("") }
    var apiKeyInput by rememberSaveable { mutableStateOf("") }
    var apiModelInput by rememberSaveable { mutableStateOf("") }
    var apiJsonInput by rememberSaveable { mutableStateOf("") }
    val chatMessages by SmartAiEngine.chatMessages.collectAsStateWithLifecycle()

    var section by rememberSaveable { mutableIntStateOf(0) } // 0=Обзор, 4=Чат, 1=Решения, 2=Настройки, 3=Логи
    var domainInput by rememberSaveable { mutableStateOf("") }
    var chatInput by rememberSaveable { mutableStateOf("") }
    var decisionSearch by rememberSaveable { mutableStateOf("") }
    var decisionCategory by rememberSaveable { mutableStateOf("ALL") }
    var logSearch by rememberSaveable { mutableStateOf("") }
    var logFilter by rememberSaveable { mutableStateOf<String?>(null) }

    var inspectMemory by remember { mutableStateOf<AiDomainMemory?>(null) }
    var inspectDecision by remember { mutableStateOf<AiDecisionRecord?>(null) }
    var editTarget by remember { mutableStateOf<AiDomainMemory?>(null) }
    var confirmClearMemory by remember { mutableStateOf(false) }
    var showCustomModelDialog by remember { mutableStateOf(false) }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    var resSnap by remember {
        mutableStateOf(AiResourceMonitor.sample(modelStatus.ramUsageMb, settings.maxRamMb, settings.cpuThreads))
    }
    LaunchedEffect(modelStatus.ramUsageMb, settings.maxRamMb, settings.cpuThreads) {
        while (true) {
            resSnap = AiResourceMonitor.sample(modelStatus.ramUsageMb, settings.maxRamMb, settings.cpuThreads)
            delay(1500L)
        }
    }

    val listState = rememberLazyListState()
    // Следим за последним сообщением, пока пользователь сам не отлистал вверх.
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }.collect { (moving, more) -> if (moving) follow = !more }
    }
    LaunchedEffect(section, listState) {
        if (section == 4) snapshotFlow { Triple(listState.layoutInfo.viewportSize.height, chatMessages.size, chatMessages.lastOrNull()?.text?.length) }
            .collect {
                val count = listState.layoutInfo.totalItemsCount
                if (follow && chatMessages.isNotEmpty() && count > 0) listState.scrollToItem(count - 1, 100_000)
            }
    }
    fun send() {
        val message = chatInput.trim()
        if (message.isEmpty() || busy) return
        chatInput = ""
        follow = true
        scope.launch { SmartAiEngine.sendChatMessage(context, message) }
    }

    Column(Modifier.fillMaxSize()) {
    LazyColumn(
        state = listState,
        modifier = Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = if (section == 4) 8.dp else bottomReserve + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Главный переключатель AI
        item(key = "master") {
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = null,
                            tint = if (settings.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column {
                            Text("MRTT Smart AI", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                if (settings.enabled) "Локальный AI активен (без облака)" else "Выключен — обычный режим MRTT",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = settings.enabled,
                        onCheckedChange = { on -> SmartAiEngine.updateSettings(context) { it.copy(enabled = on) } },
                    )
                }

                // Навигация по разделам вкладки AI
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        0 to "Обзор",
                        4 to "Чат",
                        1 to "Решения (${memory.size})",
                        2 to "Настройки",
                        3 to "Логи (${logs.size})",
                    ).forEach { (idx, title) ->
                        FilterChip(
                            selected = section == idx,
                            onClick = { section = idx },
                            label = { Text(title) },
                        )
                    }
                }
            }
        }

        when (section) {
            0 -> {
                // 2 & 3. Статус локальной модели Qwen3 0.6B GGUF + загрузка / остановка / выгрузка / удаление
                item(key = "model") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Filled.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("Локальная модель: ${modelStatus.modelId}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            buildString {
                                append("Статус: ${modelStatus.phase.label}")
                                if (modelStatus.ramUsageMb > 0) append(" · RAM: ~${modelStatus.ramUsageMb} МБ")
                                modelStatus.metadata?.let { m ->
                                    append(" · GGUF v${m.version} (${m.tensorCount} тензоров)")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Локальный нейроклассификатор OnDeviceDomainNet работает офлайн всегда (обучение SGD: шаг #${stats.trainingStepsCount}); GGUF-модель Qwen3 0.6B загружается локально на устройство.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (modelStatus.phase == AiModelPhase.DOWNLOADING) {
                            LinearProgressIndicator(
                                progress = { modelStatus.progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val dlMb = modelStatus.downloadedBytes / (1024 * 1024)
                            val totalMb = modelStatus.totalBytes / (1024 * 1024)
                            val speedKb = modelStatus.speedBytesPerSec / 1024
                            Text(
                                "Скачано: $dlMb / ${if (totalMb > 0) "$totalMb" else "?"} МБ · ${speedKb} КБ/с",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (modelStatus.error.isNotBlank()) {
                            Text(modelStatus.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (modelStatus.phase == AiModelPhase.NOT_DOWNLOADED || modelStatus.phase == AiModelPhase.STOPPED || modelStatus.phase == AiModelPhase.ERROR) {
                                Button(onClick = { SmartAiEngine.downloadModel(context) }) {
                                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Скачать")
                                }
                            }
                            if (modelStatus.phase == AiModelPhase.DOWNLOADING) {
                                OutlinedButton(onClick = { SmartAiEngine.stopModelDownload(context) }) {
                                    Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Остановить")
                                }
                            }
                            if (modelStatus.phase == AiModelPhase.DOWNLOADED) {
                                Button(onClick = { SmartAiEngine.loadModel(context) }) {
                                    Text("Загрузить в RAM")
                                }
                            }
                            if (modelStatus.phase == AiModelPhase.ACTIVE || modelStatus.phase == AiModelPhase.LOADING) {
                                OutlinedButton(onClick = { SmartAiEngine.unloadModel(context) }) {
                                    Text("Выгрузить")
                                }
                            }
                            if (modelStatus.downloadedBytes > 0L && modelStatus.phase != AiModelPhase.DOWNLOADING) {
                                OutlinedButton(onClick = { SmartAiEngine.deleteModel(context) }) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Удалить")
                                }
                            }
                            OutlinedButton(onClick = { showCustomModelDialog = true }) {
                                Text(if (settings.customModelUrl.isBlank()) "Своя модель (ссылка)" else "Изменить ссылку")
                            }
                        }
                        if (settings.customModelUrl.isNotBlank()) {
                            Text(
                                "Источник: ${settings.customModelUrl}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 3b. Облачные API-провайдеры (NVIDIA NIM, OpenMinds, Китай: DeepSeek/Qwen/GLM/Kimi/SiliconFlow, Свой)
                item(key = "api_providers_card") {
                    val activeApi = apiProviders.firstOrNull { it.id == settings.activeApiProviderId }
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Облачные API нейросети", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (activeApi != null) "Активен API: ${activeApi.name} · ${activeApi.model}"
                                    else "Сейчас активна: Локальная модель (GGUF)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            if (activeApi != null) {
                                TextButton(onClick = { SmartAiEngine.selectApiProvider(context, "") }) {
                                    Text("На локальную")
                                }
                            }
                        }

                        // Кнопки выбора пресетов (NVIDIA, OpenMinds, китайские API, Свой, Импорт JSON)
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(
                                selected = showJsonImport,
                                onClick = {
                                    showJsonImport = !showJsonImport
                                    if (showJsonImport) selectedApiPresetId = ""
                                },
                                label = { Text("Импорт JSON") },
                            )
                            SmartAiApiClient.PRESETS.forEach { preset ->
                                FilterChip(
                                    selected = selectedApiPresetId == preset.id,
                                    onClick = {
                                        showJsonImport = false
                                        if (selectedApiPresetId == preset.id) {
                                            selectedApiPresetId = ""
                                        } else {
                                            selectedApiPresetId = preset.id
                                            apiNameInput = preset.title
                                            apiUrlInput = preset.baseUrl
                                            apiModelInput = preset.defaultModels.firstOrNull().orEmpty()
                                            apiKeyInput = ""
                                        }
                                    },
                                    label = { Text(preset.title) },
                                )
                            }
                        }

                        // Вставка JSON-конфига (OpenCode / OpenMinds / OpenAI JSON)
                        if (showJsonImport) {
                            OutlinedTextField(
                                value = apiJsonInput,
                                onValueChange = { apiJsonInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                                maxLines = 6,
                                label = { Text("Вставьте JSON конфиг провайдера") },
                                placeholder = { Text("{\"provider\":{\"openai\":{\"options\":{\"baseURL\":...,\"apiKey\":...}}}}") },
                                shape = RoundedCornerShape(14.dp),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = apiJsonInput.isNotBlank(),
                                    onClick = {
                                        val parsed = SmartAiApiClient.parseConfigJson(apiJsonInput)
                                        if (parsed != null) {
                                            SmartAiEngine.addOrUpdateApiProvider(context, parsed, selectNow = true)
                                            apiJsonInput = ""
                                            showJsonImport = false
                                            Toast.makeText(context, "Импортирован ${parsed.name} (${parsed.availableModels.size} моделей)", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, "Не удалось разобрать JSON (нужны baseURL и apiKey)", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                ) { Text("Импортировать и выбрать") }
                                OutlinedButton(onClick = { showJsonImport = false }) { Text("Отмена") }
                            }
                        }

                        // Форма добавления выбранного пресета (Имя + Ключ + Base URL + Модель)
                        val activePreset = SmartAiApiClient.PRESETS.firstOrNull { it.id == selectedApiPresetId }
                        if (activePreset != null) {
                            OutlinedTextField(
                                value = apiNameInput,
                                onValueChange = { apiNameInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Имя провайдера") },
                                shape = RoundedCornerShape(14.dp),
                            )
                            OutlinedTextField(
                                value = apiKeyInput,
                                onValueChange = { apiKeyInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("API ключ (sk-... / nvapi-...)") },
                                shape = RoundedCornerShape(14.dp),
                            )
                            OutlinedTextField(
                                value = apiUrlInput,
                                onValueChange = { apiUrlInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Base URL") },
                                shape = RoundedCornerShape(14.dp),
                            )
                            OutlinedTextField(
                                value = apiModelInput,
                                onValueChange = { apiModelInput = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Модель") },
                                shape = RoundedCornerShape(14.dp),
                            )
                            if (activePreset.defaultModels.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    activePreset.defaultModels.forEach { m ->
                                        FilterChip(
                                            selected = apiModelInput == m,
                                            onClick = { apiModelInput = m },
                                            label = { Text(m, maxLines = 1) },
                                        )
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = apiNameInput.isNotBlank() && apiKeyInput.isNotBlank() && apiUrlInput.isNotBlank() && apiModelInput.isNotBlank(),
                                    onClick = {
                                        val cfg = AiApiProviderConfig(
                                            name = apiNameInput.trim(),
                                            presetId = activePreset.id,
                                            baseUrl = apiUrlInput.trim().trimEnd('/'),
                                            apiKey = apiKeyInput.trim(),
                                            model = apiModelInput.trim(),
                                            availableModels = (listOf(apiModelInput.trim()) + activePreset.defaultModels).distinct(),
                                        )
                                        SmartAiEngine.addOrUpdateApiProvider(context, cfg, selectNow = true)
                                        selectedApiPresetId = ""
                                        apiKeyInput = ""
                                        Toast.makeText(context, "API «${cfg.name}» добавлен и выбран", Toast.LENGTH_SHORT).show()
                                    },
                                ) { Text("Сохранить и выбрать") }
                                OutlinedButton(onClick = { selectedApiPresetId = "" }) { Text("Отмена") }
                            }
                        }

                        // Список сохранённых API-провайдеров
                        if (apiProviders.isNotEmpty()) {
                            HorizontalDivider()
                            apiProviders.forEach { prov ->
                                val isSelected = prov.id == settings.activeApiProviderId
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                "${prov.name}${if (isSelected) " (активен)" else ""}",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                "${prov.model} · ${prov.baseUrl}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (!isSelected) {
                                            TextButton(onClick = { SmartAiEngine.selectApiProvider(context, prov.id) }) {
                                                Text("Выбрать")
                                            }
                                        }
                                        TextButton(onClick = {
                                            scope.launch {
                                                val msg = SmartAiEngine.refreshApiProviderModels(context, prov.id)
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }
                                        }) {
                                            Text("Модели")
                                        }
                                        IconButton(onClick = { SmartAiEngine.deleteApiProvider(context, prov.id) }) {
                                            Icon(Icons.Filled.DeleteOutline, contentDescription = "Удалить API", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    if (isSelected && prov.availableModels.size > 1) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            prov.availableModels.forEach { m ->
                                                FilterChip(
                                                    selected = prov.model == m,
                                                    onClick = {
                                                        SmartAiEngine.addOrUpdateApiProvider(context, prov.copy(model = m), selectNow = true)
                                                    },
                                                    label = { Text(m, maxLines = 1) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Dashboard со статистикой работы AI + круговые индикаторы RAM / CPU в реальном времени
                item(key = "dashboard") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Dashboard Smart AI (Live)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AiCircularGauge(
                                progress = resSnap.ramRatio,
                                centerValue = "${resSnap.ramUsedMb} МБ",
                                label = "RAM / ${resSnap.ramLimitMb}",
                                accent = MaterialTheme.colorScheme.primary,
                            )
                            AiCircularGauge(
                                progress = (resSnap.cpuPercent / 100f).coerceIn(0f, 1f),
                                centerValue = "${resSnap.cpuPercent.toInt()}%",
                                label = "CPU (${resSnap.cpuThreads} пот.)",
                                accent = MaterialTheme.colorScheme.tertiary,
                            )
                            AiCircularGauge(
                                progress = stats.avgConfidence.coerceIn(0f, 1f),
                                centerValue = "${(stats.avgConfidence * 100).toInt()}%",
                                label = "Уверенность",
                                accent = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AiStatPill("В памяти", "${stats.memorizedDomains}", Modifier.weight(1f))
                            AiStatPill("Решений", "${stats.totalAnalyzed}", Modifier.weight(1f))
                            AiStatPill("Уверенность", "${(stats.avgConfidence * 100).toInt()}%", Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AiStatPill("РФ / Заруб.", "${stats.russianCount} / ${stats.foreignCount}", Modifier.weight(1f))
                            AiStatPill("Прямо / VPN", "${stats.directRoutesCount} / ${stats.vpnRoutesCount}", Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AiStatPill("Реклама", "${stats.adsDetectedCount}", Modifier.weight(1f))
                            AiStatPill("Медиа защищено", "${stats.mediaProtectedCount}", Modifier.weight(1f))
                            AiStatPill("Откатов", "${stats.rollbacksCount}", Modifier.weight(1f))
                        }
                        Text(
                            "Переключений DNS: ${stats.dnsSwitchesCount} · Ручных правок: ${stats.manualCorrectionsCount} · Шагов обучения: ${stats.trainingStepsCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (stats.lastDnsReason.isNotBlank()) {
                            Text(
                                "Последний выбор DNS: ${stats.lastDnsReason}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // 5. Быстрая проверка домена / сайта + Smart DNS бенчмарк + откат
                item(key = "quick_actions") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Анализ сайта и Smart DNS", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = domainInput,
                            onValueChange = { domainInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Сайт или домен (например gosuslugi.ru, an.yandex.ru)") },
                            shape = RoundedCornerShape(14.dp),
                            trailingIcon = {
                                if (domainInput.isNotEmpty()) {
                                    IconButton(onClick = { domainInput = "" }) {
                                        Icon(Icons.Filled.Close, contentDescription = "Очистить")
                                    }
                                }
                            },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                modifier = Modifier.weight(1f),
                                enabled = domainInput.isNotBlank(),
                                onClick = {
                                    val query = domainInput.trim()
                                    scope.launch {
                                        val rec = SmartAiEngine.analyzeDomain(context, query, allowAutoApply = settings.enabled)
                                        if (rec == null) {
                                            Toast.makeText(context, "Введите корректный домен или URL", Toast.LENGTH_SHORT).show()
                                        } else {
                                            inspectDecision = rec
                                        }
                                    }
                                },
                            ) {
                                Text("Анализировать")
                            }
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        val best = SmartAiEngine.runSmartDnsBenchmarkAndSelect(context)
                                        val msg = best?.let { "Лучший DNS: ${it.title} (${it.latencyMs} мс)" } ?: "Доступных DNS не найдено"
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    }
                                },
                            ) {
                                if (busy) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Filled.Speed, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text("Smart DNS")
                            }
                        }
                        if (dnsBenchmark.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Результаты проверки DNS MRTT:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                                dnsBenchmark.take(5).forEach { score ->
                                    Text(
                                        "${if (score.reachable) "✓" else "✕"} ${score.title} — ${if (score.reachable) "${score.latencyMs} мс (рейтинг ${score.score.toInt()})" else "недоступен"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (score.reachable) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    val msg = SmartAiEngine.rollbackLastChange(context)
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) {
                            Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Откатить последнее изменение AI")
                        }
                    }
                }
            }

            4 -> {
                // Чат с нейросетью: сообщения идут сверху вниз (сначала ваш вопрос, снизу ответ AI),
                // поле ввода находится внизу чата.
                item(key = "chat_header") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Чат с MRTT Smart AI", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "Пишите в свободной форме: AI понимает обычные вопросы, названия сайтов (Gemini, Озон, Ютуб…) и ищет рекламу на страницах.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (chatMessages.isNotEmpty()) {
                                TextButton(onClick = { SmartAiEngine.clearChat() }) { Text("Очистить") }
                            }
                        }
                        // Быстрый переключатель движка прямо в чате: Локальная GGUF или любой добавленный API
                        if (apiProviders.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = settings.activeApiProviderId.isBlank(),
                                    onClick = { SmartAiEngine.selectApiProvider(context, "") },
                                    label = { Text("Локальная GGUF") },
                                )
                                apiProviders.forEach { prov ->
                                    FilterChip(
                                        selected = settings.activeApiProviderId == prov.id,
                                        onClick = { SmartAiEngine.selectApiProvider(context, prov.id) },
                                        label = { Text("${prov.name} (${prov.model})", maxLines = 1) },
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(
                                "Почему не подключается?",
                                "Проверь сервер VPS",
                                "Зайди на Яндекс Диск",
                                "Зайди на сайт Gemini",
                                "Проверь лучший DNS",
                                "Расскажи шутку",
                            ).forEach { prompt ->
                                FilterChip(
                                    selected = false,
                                    onClick = {
                                        scope.launch { SmartAiEngine.sendChatMessage(context, prompt) }
                                    },
                                    label = { Text(prompt, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                )
                            }
                        }
                    }
                }

                if (chatMessages.isEmpty()) {
                    item(key = "chat_empty") {
                        AppSectionCard {
                            Text(
                                "Напишите что угодно ниже — например «Как тебя зовут?», «Зайди на сайт Gemini» или «Сделай Озон напрямую». Ваши сообщения будут сверху, а ответы AI — под ними.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(chatMessages, key = { "chat_${it.id}" }) { msg ->
                        AppSectionCard(
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            color = if (msg.fromUser) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else null,
                        ) {
                            Text(
                                "${if (msg.fromUser) "Вы" else "MRTT Smart AI"} · ${timeFmt.format(Date(msg.timestampMs))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (msg.siteSummary.isNotBlank()) {
                                Text(
                                    msg.siteSummary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(msg.text, style = MaterialTheme.typography.bodySmall)
                            msg.proposal?.let { prop ->
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                Text(
                                    if (prop.kind in fixKinds) "Можно ${prop.summary}" else "Предлагаемое правило: ${prop.summary}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                when (msg.proposalState) {
                                    AiProposalState.PENDING -> {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Button(
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    scope.launch {
                                                        val res = SmartAiEngine.confirmChatProposal(context, msg.id, accept = true)
                                                        Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                            ) {
                                                Text(when (prop.kind) {
                                                    AiProposalKind.SEND_JOURNAL -> "Отправить"
                                                    AiProposalKind.RECONNECT -> "Исправить"
                                                    else -> if (msg.siteSummary.startsWith("Строка журнала")) "Исправить" else "Добавить это правило"
                                                })
                                            }
                                            OutlinedButton(
                                                onClick = {
                                                    scope.launch {
                                                        val res = SmartAiEngine.confirmChatProposal(context, msg.id, accept = false)
                                                        Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                            ) {
                                                Text("Отклонить")
                                            }
                                        }
                                    }
                                    AiProposalState.APPLIED -> {
                                        Text(
                                            if (prop.kind in fixKinds) "Сделано ✓" else "Правило добавлено и применено ✓",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    AiProposalState.DISMISSED -> {
                                        Text(
                                            if (prop.kind in fixKinds) "Отклонено" else "Правило отклонено",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                // 5, 8, 11, 12. Решения по категориям, поиск, удаление по одному, причины и исправление
                val categories = listOf(
                    "ALL" to "Все (${memory.size})",
                    "RU" to "РФ (${memory.count { it.region == AiRegion.RUSSIAN }})",
                    "FOREIGN" to "Зарубеж. (${memory.count { it.region == AiRegion.FOREIGN }})",
                    "AD" to "Реклама (${memory.count { it.contentKind == AiContentKind.AD_TRACKER }})",
                    "MEDIA" to "Медиа (${memory.count { it.contentKind == AiContentKind.MEDIA }})",
                    "DIRECT" to "Напрямую (${memory.count { it.route == AiRouteAction.DIRECT }})",
                    "VPN" to "VPN (${memory.count { it.route == AiRouteAction.VPN }})",
                    "EDITED" to "Исправлено (${memory.count { it.userCorrected }})",
                )
                val filteredMemory = memory.filter { item ->
                    val catOk = when (decisionCategory) {
                        "RU" -> item.region == AiRegion.RUSSIAN
                        "FOREIGN" -> item.region == AiRegion.FOREIGN
                        "AD" -> item.contentKind == AiContentKind.AD_TRACKER
                        "MEDIA" -> item.contentKind == AiContentKind.MEDIA
                        "DIRECT" -> item.route == AiRouteAction.DIRECT
                        "VPN" -> item.route == AiRouteAction.VPN
                        "EDITED" -> item.userCorrected
                        else -> true
                    }
                    val q = decisionSearch.trim()
                    val qOk = q.isEmpty() || item.domain.contains(q, ignoreCase = true) || item.reason.contains(q, ignoreCase = true)
                    catOk && qOk
                }

                item(key = "mem_header") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Запомненные решения (${filteredMemory.size} из ${memory.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = decisionSearch,
                            onValueChange = { decisionSearch = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("Поиск сайта или решения") },
                            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                            trailingIcon = {
                                if (decisionSearch.isNotEmpty()) {
                                    IconButton(onClick = { decisionSearch = "" }) {
                                        Icon(Icons.Filled.Close, contentDescription = "Очистить")
                                    }
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            categories.forEach { (key, label) ->
                                FilterChip(
                                    selected = decisionCategory == key,
                                    onClick = { decisionCategory = key },
                                    label = { Text(label) },
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val (_, intent) = SmartAiEngine.exportMemoryAndShareIntent(context)
                                    context.startActivity(intent)
                                },
                            ) {
                                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Экспорт памяти")
                            }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = { confirmClearMemory = true },
                            ) {
                                Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Очистить всё")
                            }
                        }
                    }
                }

                if (filteredMemory.isEmpty()) {
                    item(key = "mem_empty") {
                        AppSectionCard {
                            Text(
                                if (memory.isEmpty()) "Память пока пуста. Включите Smart AI или проверьте домен во вкладке «Обзор» или «Чат»."
                                else "Нет сайтов в выбранной категории.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(filteredMemory.take(100), key = { "mem_${it.domain}" }) { item ->
                        AppSectionCard(
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.domain, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${item.region.label} · ${item.route.label} · ${item.contentKind.label} · DNS: ${SettingsStore.goDnsDisplay(item.preferredDnsPreset).title}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        "Уверенность: ${(item.confidence * 100).toInt()}% · Проверок: ${item.hitCount}${if (item.userCorrected) " · Исправлено вручную" else ""}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { inspectMemory = item }) { Text("Причины") }
                                    IconButton(onClick = { editTarget = item }) {
                                        Icon(Icons.Filled.Edit, contentDescription = "Исправить решение")
                                    }
                                    IconButton(onClick = {
                                        SmartAiEngine.deleteDomainMemory(context, item.domain)
                                        Toast.makeText(context, "Удалено: ${item.domain}", Toast.LENGTH_SHORT).show()
                                    }) {
                                        Icon(Icons.Filled.DeleteOutline, contentDescription = "Удалить решение")
                                    }
                                }
                            }
                        }
                    }
                }

                // 8. История решений AI с удалением по одному
                item(key = "history_header") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Filled.History, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("История решений (${history.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        }
                        if (history.isEmpty()) {
                            Text("Решений пока нет.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            history.take(30).forEach { rec ->
                                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("${timeFmt.format(Date(rec.timestampMs))} · ${rec.domain}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${rec.route.label} · ${rec.region.label} · ${rec.adAction.label} · ${rec.outcome}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(onClick = { inspectDecision = rec }) { Text("Детали") }
                                        IconButton(onClick = { SmartAiEngine.deleteDecisionHistory(context, rec.id) }) {
                                            Icon(Icons.Filled.DeleteOutline, contentDescription = "Удалить запись", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            2 -> {
                // 6. Настройки Smart DNS, Smart Routing, Ad Detection и защиты
                item(key = "settings_modules") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Модули Smart AI", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        AiToggleRow("Smart DNS (подсказывает DNS сайту)", settings.smartDnsEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(smartDnsEnabled = v) }
                        }
                        HorizontalDivider()
                        AiToggleRow("Smart Routing (РФ напрямую / зарубежные VPN)", settings.smartRoutingEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(smartRoutingEnabled = v) }
                        }
                        AiToggleRow("Автодобавление РФ-доменов в BypassRoutes", settings.smartRoutingAutoApply, enabled = settings.smartRoutingEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(smartRoutingAutoApply = v) }
                        }
                        HorizontalDivider()
                        AiToggleRow("Ad Detection (отличает рекламу от медиа)", settings.adDetectionEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(adDetectionEnabled = v) }
                        }
                        AiToggleRow("Автодобавление рекламы в AdBlock MRTT", settings.adDetectionAutoApply, enabled = settings.adDetectionEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(adDetectionAutoApply = v) }
                        }
                        HorizontalDivider()
                        AiToggleRow("Автооткат при ошибках и потере сети", settings.autoRollbackEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(autoRollbackEnabled = v) }
                        }
                        Text("Порог уверенности для автоприменения: ${(settings.minAutoApplyConfidence * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = settings.minAutoApplyConfidence,
                            onValueChange = { v -> SmartAiEngine.updateSettings(context) { it.copy(minAutoApplyConfidence = v) } },
                            valueRange = 0.55f..0.98f,
                        )
                    }
                }

                // 7. Настройки самостоятельного обучения
                item(key = "settings_learning") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Самостоятельное обучение", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        AiToggleRow("Онлайн-обучение на результатах проверок", settings.selfLearningEnabled) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(selfLearningEnabled = v) }
                        }
                        Text("Скорость обучения (learning rate): ${"%.2f".format(settings.learningRate)}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = settings.learningRate,
                            onValueChange = { v -> SmartAiEngine.updateSettings(context) { it.copy(learningRate = v) } },
                            valueRange = 0.01f..0.25f,
                        )
                        Text(
                            "Пройдено шагов дообучения: ${stats.trainingStepsCount}. Ручные исправления обучают нейросеть с повышенным приоритетом.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // 14. Настройки RAM, CPU и экономии батареи
                item(key = "settings_resources") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Ресурсы: RAM, CPU и батарея", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("Лимит RAM для локальной модели: ${settings.maxRamMb} МБ", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = settings.maxRamMb.toFloat(),
                            onValueChange = { v -> SmartAiEngine.updateSettings(context) { it.copy(maxRamMb = v.toInt()) } },
                            valueRange = 256f..1536f,
                            steps = 9,
                        )
                        Text("Потоков CPU для AI: ${settings.cpuThreads}", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = settings.cpuThreads.toFloat(),
                            onValueChange = { v -> SmartAiEngine.updateSettings(context) { it.copy(cpuThreads = v.toInt()) } },
                            valueRange = 1f..6f,
                            steps = 4,
                        )
                        AiToggleRow("Экономия батареи (пауза при Power Saver / <= 15%)", settings.batterySaverMode) { v ->
                            SmartAiEngine.updateSettings(context) { it.copy(batterySaverMode = v) }
                        }
                    }
                }
            }

            3 -> {
                // 9 & 10. Подробные логи с поиском, фильтрами и экспортом в TXT, JSON, CSV
                item(key = "logs_controls") {
                    AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Подробные логи AI", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            if (logs.isNotEmpty()) {
                                TextButton(onClick = {
                                    SmartAiEngine.clearLogs(context)
                                    Toast.makeText(context, "Логи AI очищены", Toast.LENGTH_SHORT).show()
                                }) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Очистить")
                                }
                            }
                        }
                        OutlinedTextField(
                            value = logSearch,
                            onValueChange = { logSearch = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text("Поиск по домену, DNS или сообщению") },
                            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                            trailingIcon = {
                                if (logSearch.isNotEmpty()) {
                                    IconButton(onClick = { logSearch = "" }) {
                                        Icon(Icons.Filled.Close, contentDescription = "Очистить")
                                    }
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            FilterChip(selected = logFilter == null, onClick = { logFilter = null }, label = { Text("Все") })
                            AiLogCategory.entries.forEach { cat ->
                                FilterChip(
                                    selected = logFilter == cat.name,
                                    onClick = { logFilter = if (logFilter == cat.name) null else cat.name },
                                    label = { Text(cat.label) },
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("txt" to "TXT", "json" to "JSON", "csv" to "CSV").forEach { (fmt, label) ->
                                OutlinedButton(
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val (file, intent) = SmartAiEngine.exportLogsAndShareIntent(context, fmt)
                                        Toast.makeText(context, "Сохранено: ${file.name}", Toast.LENGTH_SHORT).show()
                                        context.startActivity(intent)
                                    },
                                ) {
                                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(label)
                                }
                            }
                        }
                    }
                }

                val filteredLogs = logs.filter { entry ->
                    val catOk = logFilter == null || entry.category.name == logFilter
                    val q = logSearch.trim()
                    val qOk = q.isEmpty() ||
                        entry.domain.contains(q, ignoreCase = true) ||
                        entry.message.contains(q, ignoreCase = true) ||
                        entry.details.contains(q, ignoreCase = true)
                    catOk && qOk
                }
                if (filteredLogs.isEmpty()) {
                    item(key = "logs_empty") {
                        AppSectionCard {
                            Text("Нет записей по выбранному фильтру.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    items(filteredLogs.take(150), key = { "log_${it.timestampMs}_${it.hashCode()}" }) { entry ->
                        AppSectionCard(
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                "${timeFmt.format(Date(entry.timestampMs))} · [${entry.category.label}]${if (entry.domain.isNotBlank()) " ${entry.domain}" else ""}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(entry.message, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            if (entry.details.isNotBlank()) {
                                Text(entry.details, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
    // Поле ввода закреплено: с клавиатурой оно стоит прямо над ней, без неё — над меню.
    if (section == 4) Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = bottomReserve + 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = chatInput,
            onValueChange = { chatInput = it },
            modifier = Modifier.weight(1f),
            singleLine = true,
            placeholder = { Text("Напишите сообщение или сайт…", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
        )
        Button(modifier = Modifier.heightIn(min = 48.dp), enabled = chatInput.isNotBlank() && !busy, onClick = { send() }) {
            if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            else Icon(Icons.Filled.Send, contentDescription = "Отправить", modifier = Modifier.size(18.dp))
        }
    }
    }

    // 11. Диалог просмотра причин решения AI
    inspectMemory?.let { item ->
        MrttDialog(
            onDismissRequest = { inspectMemory = null },
            title = { Text(item.domain) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Регион: ${item.region.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Тип контента: ${item.contentKind.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Маршрут: ${item.route.label}", style = MaterialTheme.typography.bodySmall)
                    Text("AdBlock: ${item.adAction.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Рекомендованный DNS: ${SettingsStore.goDnsDisplay(item.preferredDnsPreset).title}", style = MaterialTheme.typography.bodySmall)
                    Text("Уверенность: ${(item.confidence * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Text("Причина:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Text(item.reason, style = MaterialTheme.typography.bodySmall)
                    if (item.signals.isNotEmpty()) {
                        Text("Сигналы и базы MRTT:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        item.signals.forEach { sig -> Text("• $sig", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    inspectMemory = null
                    editTarget = target
                }) { Text("Исправить") }
            },
            dismissButton = {
                TextButton(onClick = { inspectMemory = null }) { Text("Закрыть") }
            },
        )
    }

    inspectDecision?.let { rec ->
        MrttDialog(
            onDismissRequest = { inspectDecision = null },
            title = { Text("Решение AI: ${rec.domain}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Регион: ${rec.region.label} · Контент: ${rec.contentKind.label}", style = MaterialTheme.typography.bodySmall)
                    Text("Маршрут: ${rec.route.label} · AdBlock: ${rec.adAction.label}", style = MaterialTheme.typography.bodySmall)
                    Text("DNS: ${SettingsStore.goDnsDisplay(rec.dnsPreset).title} · Уверенность: ${(rec.confidence * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                    Text("Результат: ${rec.outcome}", style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Text(rec.reason, style = MaterialTheme.typography.bodySmall)
                    rec.signals.forEach { sig -> Text("• $sig", style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val mem = memory.firstOrNull { it.domain == rec.domain } ?: AiDomainMemory(
                        domain = rec.domain,
                        region = rec.region,
                        contentKind = rec.contentKind,
                        route = rec.route,
                        adAction = rec.adAction,
                        preferredDnsPreset = rec.dnsPreset,
                        confidence = rec.confidence,
                        reason = rec.reason,
                        signals = rec.signals,
                    )
                    inspectDecision = null
                    editTarget = mem
                }) { Text("Исправить") }
            },
            dismissButton = {
                TextButton(onClick = { inspectDecision = null }) { Text("Закрыть") }
            },
        )
    }

    // 12. Диалог ручного исправления решения AI + дообучение нейросети
    editTarget?.let { item ->
        var region by remember(item.domain) { mutableStateOf(item.region) }
        var contentKind by remember(item.domain) { mutableStateOf(item.contentKind) }
        var route by remember(item.domain) { mutableStateOf(item.route) }
        var adAction by remember(item.domain) { mutableStateOf(item.adAction) }
        var dnsPreset by remember(item.domain) { mutableStateOf(item.preferredDnsPreset) }
        var applyNow by remember(item.domain) { mutableStateOf(true) }

        MrttDialog(
            onDismissRequest = { editTarget = null },
            title = { Text("Исправить: ${item.domain}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Регион:", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AiRegion.entries.forEach { r ->
                            FilterChip(selected = region == r, onClick = { region = r }, label = { Text(r.label) })
                        }
                    }
                    Text("Тип контента:", style = MaterialTheme.typography.labelMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AiContentKind.entries.forEach { k ->
                            FilterChip(selected = contentKind == k, onClick = { contentKind = k }, label = { Text(k.label) })
                        }
                    }
                    Text("Маршрут:", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AiRouteAction.entries.forEach { rt ->
                            FilterChip(selected = route == rt, onClick = { route = rt }, label = { Text(rt.label) })
                        }
                    }
                    Text("AdBlock:", style = MaterialTheme.typography.labelMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AiAdAction.entries.forEach { a ->
                            FilterChip(selected = adAction == a, onClick = { adAction = a }, label = { Text(a.label) })
                        }
                    }
                    Text("DNS-пресет MRTT:", style = MaterialTheme.typography.labelMedium)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("auto", "yandex", "cloudflare", "google", "adguard", "doh-yandex", "doh-cloudflare").forEach { id ->
                            FilterChip(
                                selected = dnsPreset == id,
                                onClick = { dnsPreset = id },
                                label = { Text(SettingsStore.goDnsDisplay(id).title) },
                            )
                        }
                    }
                    AiToggleRow("Применить в MRTT сразу", applyNow) { applyNow = it }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val targetDomain = item.domain
                    editTarget = null
                    scope.launch {
                        SmartAiEngine.applyManualCorrection(
                            context = context,
                            rawDomain = targetDomain,
                            region = region,
                            contentKind = contentKind,
                            route = route,
                            adAction = adAction,
                            dnsPreset = dnsPreset,
                            applyToMrttNow = applyNow,
                        )
                        Toast.makeText(context, "Исправление сохранено и нейросеть дообучена", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Сохранить и обучить") }
            },
            dismissButton = {
                TextButton(onClick = { editTarget = null }) { Text("Отмена") }
            },
        )
    }

    // 13. Подтверждение очистки памяти AI
    if (confirmClearMemory) {
        var resetWeights by remember { mutableStateOf(false) }
        MrttDialog(
            onDismissRequest = { confirmClearMemory = false },
            title = { Text("Очистить память AI?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Будут удалены запомненные сайты и история решений.", style = MaterialTheme.typography.bodySmall)
                    AiToggleRow("Также сбросить обученные веса нейросети", resetWeights) { resetWeights = it }
                }
            },
            confirmButton = {
                Button(onClick = {
                    SmartAiEngine.clearMemory(context, resetNeuralWeights = resetWeights)
                    confirmClearMemory = false
                    Toast.makeText(context, "Память AI очищена", Toast.LENGTH_SHORT).show()
                }) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearMemory = false }) { Text("Отмена") }
            },
        )
    }

    if (showCustomModelDialog) {
        var urlInput by remember { mutableStateOf(settings.customModelUrl) }
        var nameInput by remember { mutableStateOf(settings.customModelName) }
        MrttDialog(
            onDismissRequest = { showCustomModelDialog = false },
            title = { Text("Своя модель (GGUF по ссылке)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Вставьте прямую ссылку на любой .gguf файл (например с HuggingFace). Если оставить пустым — используется модель по умолчанию Qwen3-0.6B-Q4_K_M.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Ссылка на .gguf (https://...)") },
                        shape = RoundedCornerShape(14.dp),
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Название модели (необязательно)") },
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val msg = SmartAiEngine.setCustomModel(
                        context = context,
                        rawUrl = urlInput,
                        customName = nameInput,
                        startDownloadNow = urlInput.isNotBlank(),
                    )
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    if (!msg.startsWith("Ссылка должна")) showCustomModelDialog = false
                }) { Text(if (urlInput.isBlank()) "По умолчанию" else "Скачать модель") }
            },
            dismissButton = {
                if (settings.customModelUrl.isNotBlank()) {
                    TextButton(onClick = {
                        val msg = SmartAiEngine.setCustomModel(context, "", "", startDownloadNow = false)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        showCustomModelDialog = false
                    }) { Text("Сбросить на Qwen3") }
                } else {
                    TextButton(onClick = { showCustomModelDialog = false }) { Text("Отмена") }
                }
            },
        )
    }
}

@Composable
private fun AiCircularGauge(
    progress: Float,
    centerValue: String,
    label: String,
    accent: Color,
) {
    val animated by animateFloatAsState(targetValue = progress.coerceIn(0f, 1f), label = "ai_gauge")
    val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier.size(78.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeWidth = 7.dp.toPx()
                val pad = strokeWidth / 2f
                val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                val topLeft = Offset(pad, pad)
                drawArc(
                    color = trackColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                )
                drawArc(
                    color = accent,
                    startAngle = -90f,
                    sweepAngle = (animated * 360f).coerceAtLeast(if (animated > 0f) 6f else 0f),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                )
            }
            Text(
                centerValue,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AiStatPill(label: String, value: String, modifier: Modifier = Modifier) {
    AppSectionCard(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        shape = RoundedCornerShape(16.dp),
    ) {
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AiToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}
