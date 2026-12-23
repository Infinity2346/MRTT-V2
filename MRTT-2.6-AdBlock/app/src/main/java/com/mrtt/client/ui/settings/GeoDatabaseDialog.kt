package com.mrtt.client.ui

import androidx.compose.foundation.clickable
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
import com.mrtt.client.BypassRoutes
import com.mrtt.client.DownloadState
import com.mrtt.client.GeoDatabases
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.GeoKind
import com.mrtt.client.GeoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Частые категории с понятными названиями: они стоят первыми в общем списке. */
private val POPULAR_CATEGORIES = linkedMapOf(
    "geosite:category-ru" to "Российские сайты",
    "geoip:ru" to "IP-адреса России",
    "geosite:category-gov-ru" to "Госуслуги и ведомства",
    "geosite:category-bank-ru" to "Банки России",
    "geosite:category-ecommerce-ru" to "Магазины и маркетплейсы",
    "geosite:category-media-ru" to "Российские СМИ",
    "geosite:category-entertainment-ru" to "Кино и развлечения",
    "geosite:yandex" to "Яндекс",
    "geosite:vk" to "ВКонтакте",
    "geosite:mailru" to "Mail.ru",
    "geosite:youtube" to "YouTube",
    "geosite:telegram" to "Telegram",
    "geosite:discord" to "Discord",
    "geosite:instagram" to "Instagram",
    "geosite:tiktok" to "TikTok",
    "geosite:openai" to "ChatGPT",
    "geosite:steam" to "Steam",
    "geosite:google" to "Google",
)

private const val VISIBLE_CATEGORIES = 60

/** Геобазы одним списком: категории всех баз вместе, обновление одной кнопкой. */
@Composable
internal fun GeoDatabaseDialog(
    onClose: () -> Unit,
    existingRules: Set<String> = emptySet(),
    onUseRule: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val databases = remember(context) { GeoDatabases(context) }
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    val downloads by DownloadTasks.entries.collectAsStateWithLifecycle()
    val download = downloads[DownloadTasks.GEO]
    val busy = removing || download?.state is DownloadState.Downloading || download?.state == DownloadState.Cancelling
    val normalizedExisting = remember(existingRules) { existingRules.mapTo(hashSetOf()) { it.lowercase() } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    LaunchedEffect(download?.state) {
        if (download?.state !is DownloadState.Downloading) revision++
    }
    val sources = remember(revision) { databases.sources() }
    val installed = remember(revision) { sources.filter { databases.installed(it) } }
    val categories by produceState<List<String>?>(null, revision, onUseRule != null) {
        value = withContext(Dispatchers.IO) {
            val all = databases.selectors()
            val known = all.toHashSet()
            // Правила, которые маршруты всё равно не принимают, не предлагаем.
            (POPULAR_CATEGORIES.keys.filter { it in known } + all.filter { it !in POPULAR_CATEGORIES })
                .filter { onUseRule == null || BypassRoutes.parseRules(it).isNotEmpty() }
        }
    }
    val found = remember(categories, query) {
        val q = query.trim().lowercase()
        val all = categories.orEmpty()
        if (q.isEmpty()) all else all.filter { q in it || POPULAR_CATEGORIES[it]?.lowercase()?.contains(q) == true }
    }

    fun remove(source: GeoSource) {
        if (busy) return
        removing = true
        message = ""
        scope.launch {
            try { databases.remove(source) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "Не удалось удалить базу" }
            finally { removing = false; revision++ }
        }
    }

    MrttDialog(onDismissRequest = onClose, title = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Геобазы", Modifier.weight(1f))
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Закрыть окно") }
        }
    }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Сайты, сервисы и IP России")
                    val checked = installed.maxOfOrNull { databases.lastChecked(it) } ?: 0L
                    Text(
                        when {
                            installed.isEmpty() -> "Ещё не загружены"
                            installed.size < sources.size -> "Загружены не полностью"
                            else -> formatGeoSize(installed.sumOf { databases.fileSize(it) }) + if (checked > 0L) {
                                " · проверены " + java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale.getDefault()).format(java.util.Date(checked))
                            } else ""
                        },
                        style = MaterialTheme.typography.bodySmall, color = muted,
                    )
                }
                TextButton(enabled = !busy, onClick = {
                    message = ""
                    DownloadTasks.start(DownloadTasks.GEO, "Геобазы") { progress ->
                        databases.updateAll(progress)
                        databases.removeLegacy()
                        null
                    }
                }) { Text(if (installed.isEmpty()) "Загрузить" else "Обновить") }
            }
            when (val state = download?.state) {
                is DownloadState.Downloading -> DownloadProgress(download.title, state.progress) {
                    DownloadTasks.stop(DownloadTasks.GEO)
                }
                is DownloadState.Error -> Text(state.message, color = MaterialTheme.colorScheme.error)
                DownloadState.Cancelling -> Text("Отмена загрузки…", style = MaterialTheme.typography.bodySmall)
                DownloadState.Cancelled -> Text("Загрузка отменена", style = MaterialTheme.typography.bodySmall)
                else -> Unit
            }
            if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
            for (source in sources.filterNot { it.builtIn }) key(source.id) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(source.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${source.kind.label} · ${formatGeoSize(databases.fileSize(source))}",
                        style = MaterialTheme.typography.bodySmall, color = muted)
                    IconButton(enabled = !busy, onClick = { remove(source) }) {
                        Icon(Icons.Filled.DeleteOutline, "Удалить ${source.name}")
                    }
                }
            }
            if (installed.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(64) },
                    label = { Text("Поиск категории") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (found.isEmpty()) {
                    Text(if (categories == null) "Загрузка…" else "Ничего не найдено", color = muted)
                }
                Column {
                    for (selector in found.take(VISIBLE_CATEGORIES)) key(selector) {
                        GeoCategoryRow(selector, selector in normalizedExisting, onUseRule)
                    }
                }
                if (found.size > VISIBLE_CATEGORIES) {
                    Text("Показаны первые $VISIBLE_CATEGORIES из ${found.size} — уточните поиск",
                        style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = { adding = true }) { Text("Своя ссылка") } })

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
private fun GeoCategoryRow(selector: String, used: Boolean, onUseRule: ((String) -> Unit)?) {
    val title = POPULAR_CATEGORIES[selector]
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp)
            .then(if (onUseRule != null && !used) Modifier.clickable { onUseRule(selector) } else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(title ?: selector, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (title != null) Text(selector, style = MaterialTheme.typography.bodySmall, color = muted)
        }
        if (onUseRule != null) {
            Text(if (used) "В списке" else "Добавить", style = MaterialTheme.typography.labelMedium,
                color = if (used) muted else MaterialTheme.colorScheme.primary)
        }
    }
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
