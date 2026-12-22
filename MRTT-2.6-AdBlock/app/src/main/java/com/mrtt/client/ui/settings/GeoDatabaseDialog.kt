package com.mrtt.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mrtt.client.DownloadState
import com.mrtt.client.GeoDatabases
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.GeoKind
import com.mrtt.client.GeoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GeoDatabaseDialog(
    onClose: () -> Unit,
    existingRules: Set<String> = emptySet(),
    onUseRule: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val databases = remember(context) { GeoDatabases(context) }
    val scope = rememberCoroutineScope()
    var sources by remember { mutableStateOf(databases.sources()) }
    var installedIds by remember { mutableStateOf(sources.filter { databases.installed(it) }.mapTo(hashSetOf()) { it.id }) }
    var sizes by remember { mutableStateOf(sources.associate { it.id to databases.fileSize(it) }) }
    var selected by remember { mutableStateOf<GeoSource?>(null) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val downloads by DownloadTasks.entries.collectAsStateWithLifecycle()
    val download = downloads[DownloadTasks.GEO]
    val busy = removing || download?.state is DownloadState.Downloading || download?.state == DownloadState.Cancelling
    val normalizedExisting = remember(existingRules) { existingRules.mapTo(hashSetOf()) { it.lowercase() } }

    fun refreshState() {
        val list = databases.sources()
        sources = list
        installedIds = list.filter { databases.installed(it) }.mapTo(hashSetOf()) { it.id }
        sizes = list.associate { it.id to databases.fileSize(it) }
    }

    LaunchedEffect(download?.state) {
        if (download?.state is DownloadState.Finished || download?.state == null) {
            refreshState()
        }
    }
    var message by remember { mutableStateOf("") }

    fun perform(block: suspend () -> Unit) {
        if (busy) return
        removing = true
        message = ""
        scope.launch {
            try { block(); refreshState() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "Не удалось обновить геобазу" }
            finally { removing = false }
        }
    }

    MrttDialog(onDismissRequest = onClose, title = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Базы GeoIP и GeoSite", Modifier.weight(1f))
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Закрыть окно") }
        }
    }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
            when (val state = download?.state) {
                is DownloadState.Downloading -> DownloadProgress(download.title, state.progress) {
                    DownloadTasks.stop(DownloadTasks.GEO)
                }
                is DownloadState.Error -> Text(state.message, color = MaterialTheme.colorScheme.error)
                DownloadState.Cancelling -> Text("Отмена загрузки…", style = MaterialTheme.typography.bodySmall)
                DownloadState.Cancelled -> Text("Загрузка отменена", style = MaterialTheme.typography.bodySmall)
                else -> Unit
            }
            sources.forEachIndexed { index, source ->
                val installed = source.id in installedIds
                val singleTag = source.singleTag
                val title = if (singleTag != null) source.name else "${source.name} · ${source.kind.label}"
                key(source.id) {
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (source.description.isNotBlank()) {
                                Text(
                                    source.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (installed) {
                                val size = sizes.getOrDefault(source.id, 0L)
                                val label = if (size > 0L) "Установлена · ${formatGeoSize(size)}" else "Установлена"
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (singleTag != null) {
                                val selector = "${source.kind.prefix}:$singleTag"
                                if (installed && onUseRule != null) {
                                    val already = selector.lowercase() in normalizedExisting
                                    TextButton(
                                        enabled = !busy && !already,
                                        contentPadding = PaddingValues(0.dp),
                                        onClick = { onUseRule(selector) },
                                    ) {
                                        Text(if (already) "Уже в списке" else "Добавить $selector")
                                    }
                                } else if (!installed) {
                                    Text(
                                        "Не установлена",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                TextButton(
                                    enabled = installed && !busy,
                                    contentPadding = PaddingValues(0.dp),
                                    onClick = { selected = source },
                                ) {
                                    Text(if (installed) "Категории" else "Не установлена")
                                }
                            }
                        }
                        TextButton(enabled = !busy, onClick = {
                            DownloadTasks.start(DownloadTasks.GEO, source.name) { progress ->
                                databases.update(source, progress)
                                null
                            }
                        }) {
                            Text(if (installed) "Обновить" else "Установить")
                        }
                        if (!source.builtIn) IconButton(enabled = !busy, onClick = { perform { databases.remove(source) } }) {
                            Icon(Icons.Filled.DeleteOutline, "Удалить ${source.name}")
                        }
                    }
                }
            }
        }
    }, confirmButton = { Button(enabled = !busy, onClick = { adding = true }) { Text("Своя ссылка") } })

    selected?.let { source ->
        val tags by produceState<List<String>>(emptyList(), source) {
            value = withContext(Dispatchers.IO) { databases.tags(source).sorted() }
        }
        var query by remember(source) { mutableStateOf("") }
        val filtered = remember(tags, query) {
            val q = query.trim().lowercase()
            if (q.isEmpty()) tags else tags.filter { q in it }
        }
        val visible = remember(filtered) { filtered.take(200) }
        MrttDialog(onDismissRequest = { selected = null }, title = { Text("${source.name} · ${source.kind.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (tags.size > 15) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it.take(64) },
                            label = { Text("Поиск (${tags.size})") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (visible.isEmpty()) {
                        Text(
                            if (tags.isEmpty()) "Загрузка…" else "Ничего не найдено",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (onUseRule != null) {
                        for (tag in visible) {
                            val selector = "${source.kind.prefix}:$tag"
                            val already = selector.lowercase() in normalizedExisting
                            TextButton(
                                enabled = !already,
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                onClick = { onUseRule(selector) },
                            ) {
                                Text(if (already) "$selector (в списке)" else selector)
                            }
                        }
                    } else {
                        Text(visible.joinToString("\n"))
                    }
                    if (filtered.size > visible.size) {
                        Text(
                            "Показаны первые ${visible.size} из ${filtered.size} — уточните поиск",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("Готово") } })
    }

    if (adding) {
        var name by remember { mutableStateOf("") }
        var link by remember { mutableStateOf("") }
        var kind by remember { mutableStateOf(GeoKind.IP) }
        MrttDialog(onDismissRequest = { if (!busy) adding = false }, title = { Text("Новая геобаза") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it.take(80) }, label = { Text("Название") }, singleLine = true)
                    OutlinedTextField(link, { link = it.take(2048) }, label = { Text("Ссылка на .dat или .list (GitHub / jsDelivr)") }, singleLine = true)
                    MrttChoice("Тип", kind.name, GeoKind.entries.map { it.name to it.label }) { kind = GeoKind.valueOf(it) }
                    if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
                }
            }, confirmButton = {
                Button(enabled = !busy && name.isNotBlank() && link.isNotBlank(), onClick = {
                    val sourceName = name
                    val sourceKind = kind
                    val sourceLink = link
                    DownloadTasks.start(DownloadTasks.GEO, sourceName) { progress ->
                        databases.add(sourceName, sourceKind, sourceLink, progress)
                        null
                    }
                    adding = false
                }) { Text("Установить") }
            }, dismissButton = { TextButton(enabled = !busy, onClick = { adding = false }) { Text("Отмена") } })
    }
}

private fun formatGeoSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> {
        val tenths = (bytes * 10L) / (1024L * 1024L)
        "${tenths / 10},${tenths % 10} МБ"
    }
    bytes >= 1024L -> "${bytes / 1024L} КБ"
    else -> "$bytes Б"
}

@Composable
internal fun GeoRuleSuggestions(input: String, onSelect: (String) -> Unit) {
    val prefix = input.trim().lowercase()
    if (prefix.isEmpty() || !prefix.startsWith("geo")) return
    val context = LocalContext.current
    val suggestions by produceState<List<String>>(emptyList(), prefix, context) {
        value = withContext(Dispatchers.IO) { GeoDatabases(context).suggestions(prefix) }
    }
    if (suggestions.isEmpty()) return
    key(prefix) {
        val state = rememberLazyListState()
        val rowHeight = 48.dp
        val track = MaterialTheme.colorScheme.outlineVariant
        val thumb = MaterialTheme.colorScheme.outline
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        LazyColumn(
            state = state,
            contentPadding = PaddingValues(end = 14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(max = rowHeight * 4).drawBehind {
                val contentHeight = rowHeight.toPx() * suggestions.size
                val viewport = size.height
                if (contentHeight <= viewport) return@drawBehind
                val position = state.firstVisibleItemIndex * rowHeight.toPx() + state.firstVisibleItemScrollOffset
                val inset = 3.dp.toPx()
                val trackHeight = (viewport - 2 * inset).coerceAtLeast(0f)
                val thumbHeight = (trackHeight * viewport / contentHeight).coerceIn(minOf(18.dp.toPx(), trackHeight), trackHeight)
                val top = inset + (trackHeight - thumbHeight) * (position / (contentHeight - viewport)).coerceIn(0f, 1f)
                val x = if (rtl) inset else size.width - inset
                drawLine(track, Offset(x, inset), Offset(x, inset + trackHeight), 2.dp.toPx(), StrokeCap.Round)
                drawLine(thumb, Offset(x, top), Offset(x, top + thumbHeight), 3.dp.toPx(), StrokeCap.Round)
            },
        ) {
            items(suggestions, key = { it }) { selector ->
                TextButton(onClick = { onSelect(selector) }, modifier = Modifier.height(rowHeight)) {
                    Text(selector, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
