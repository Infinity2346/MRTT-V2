package com.mrtt.client.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mrtt.client.RuDomainLists
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Диалог выбора строго российских списков доменов (100% РФ — без зарубежных доменов,
 * общих иностранных CDN и рекламных трекеров). Добавляет выбранные домены в ЧС
 * (напрямую, мимо VPN).
 */
@Composable
internal fun RuDomainsDialog(
    available: Int,
    onClose: () -> Unit,
    onAdd: (List<String>) -> Unit,
) {
    val defaultPreset = remember { RuDomainLists.presets.first() }
    var presetId by remember { mutableStateOf(defaultPreset.id) }
    var domains by remember {
        mutableStateOf(RuDomainLists.filterRussianDomains(defaultPreset.seedDomains))
    }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var offlineFallback by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshToken by remember { mutableIntStateOf(0) }

    val preset = RuDomainLists.byId(presetId) ?: RuDomainLists.presets.first()

    LaunchedEffect(presetId, refreshToken) {
        query = ""
        error = null
        offlineFallback = false
        val forceRefresh = refreshToken > 0
        if (!preset.supportsRefresh) {
            domains = RuDomainLists.filterRussianDomains(preset.seedDomains)
            busy = false
            return@LaunchedEffect
        }
        // Сразу показываем базовые домены пресета, чтобы список не мигал пустотой во время загрузки.
        domains = RuDomainLists.filterRussianDomains(preset.seedDomains)
        busy = true
        try {
            val result = withContext(Dispatchers.IO) {
                RuDomainLists.download(preset.id, forceRefresh = forceRefresh)
            }
            domains = result.domains
            offlineFallback = result.offlineFallback
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (domains.isEmpty()) {
                error = e.localizedMessage ?: "Не удалось скачать список"
            } else {
                offlineFallback = true
            }
        } finally {
            busy = false
        }
    }

    val filtered = remember(domains, query) {
        val needle = query.trim()
        if (needle.isEmpty()) domains else domains.filter { it.contains(needle, ignoreCase = true) }
    }
    val toAdd = filtered.take(available.coerceAtLeast(0))

    MrttDialog(
        onDismissRequest = onClose,
        title = { Text("Российские домены") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RuDomainLists.presets.forEach { item ->
                        FilterChip(
                            selected = item.id == preset.id,
                            onClick = {
                                if (item.id != presetId) {
                                    presetId = item.id
                                    refreshToken = 0
                                }
                            },
                            label = { Text(item.name) },
                        )
                    }
                }
                Text(
                    preset.description + "\nТолько 100% российские сайты (.ru/.рф и сервисы РФ), без зарубежных и рекламы.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (offlineFallback) {
                    Text(
                        "Сервер списков недоступен — показан встроенный проверенный список РФ.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (preset.supportsRefresh) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { if (!busy) refreshToken++ }, enabled = !busy) {
                            Text("Обновить список")
                        }
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("  Загрузка…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Поиск в списке") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (error == null) {
                    Text(
                        "Найдено ${filtered.size} · будет добавлено в ЧС ${toAdd.size}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    LazyColumn(Modifier.heightIn(max = 200.dp)) {
                        items(toAdd.take(100), key = { it }) { domain ->
                            Text(
                                domain,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onAdd(toAdd)
                    onClose()
                },
                enabled = !busy && error == null && toAdd.isNotEmpty(),
            ) {
                Text("Добавить ${toAdd.size}")
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
    )
}
