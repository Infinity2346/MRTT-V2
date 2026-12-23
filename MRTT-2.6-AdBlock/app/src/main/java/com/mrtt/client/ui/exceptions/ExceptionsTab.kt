package com.mrtt.client.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Language
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.Stable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.AdBlock
import com.mrtt.client.AppModes
import com.mrtt.client.AppRouting
import com.mrtt.client.BypassRoutes
import com.mrtt.client.GeoDatabases
import com.mrtt.client.BypassShare
import com.mrtt.client.LocalAdBlock
import com.mrtt.client.SettingsStore
import com.mrtt.client.TunnelManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

@Stable
data class AppItem(
    val name: String,
    val packageName: String,
    val icon: ImageBitmap? = null,
    val isSystem: Boolean = false,
    val nameLower: String = name.lowercase(Locale.getDefault()),
)

object AppCache {
    @Volatile
    var cachedUserList: List<AppItem>? = null

    @Volatile
    var cachedList: List<AppItem>? = null

    @Volatile
    var migrationDone: Boolean = false

    private val iconCache = LruCache<String, ImageBitmap>(256)
    private val missingIcons = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val sourceDirs = ConcurrentHashMap<String, String>()
    private val iconSemaphore = Semaphore(4)
    private val refreshMutex = Mutex()

    @Volatile
    private var lastLocaleTag: String = ""

    fun invalidatePackage(packageName: String) {
        iconCache.remove(packageName)
        missingIcons.remove(packageName)
        sourceDirs.remove(packageName)
    }

    /**
     * Быстро обновляет список установленных приложений без перезапуска MRTT:
     * переиспользует [AppItem] неизменившихся пакетов (без лишних вызовов loadLabel),
     * подхватывает новые/удалённые/обновлённые приложения и чистит кеш иконок для них.
     */
    suspend fun refresh(context: Context, includeSystem: Boolean, force: Boolean = false): List<AppItem> =
        withContext(Dispatchers.IO) {
            refreshMutex.withLock {
                val appContext = context.applicationContext
                val pm = appContext.packageManager
                val selfPkg = appContext.packageName
                val loadSystem = includeSystem || cachedList != null
                val launchable = pm.queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
                ).mapTo(hashSetOf()) { it.activityInfo.packageName }
                val installed = pm.getInstalledApplications(0)
                val locale = Locale.getDefault()
                val localeTag = locale.toLanguageTag()
                val localeChanged = lastLocaleTag.isNotEmpty() && lastLocaleTag != localeTag

                val existingByPkg = HashMap<String, AppItem>(installed.size)
                cachedList?.forEach { existingByPkg[it.packageName] = it }
                cachedUserList?.forEach { existingByPkg[it.packageName] = it }
                val previous = if (loadSystem) cachedList else cachedUserList

                val seenInstalled = HashSet<String>(installed.size)
                val list = ArrayList<AppItem>(if (loadSystem) installed.size else launchable.size + 16)
                var anyChanged = force || localeChanged || previous == null

                for (app in installed) {
                    val pkg = app.packageName
                    if (pkg == selfPkg) continue
                    seenInstalled.add(pkg)
                    val isSystem = pkg !in launchable &&
                        (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    if (!loadSystem && isSystem) continue
                    val dir = app.sourceDir.orEmpty()
                    val reused = existingByPkg[pkg]
                    val unchanged = !force && !localeChanged &&
                        reused != null &&
                        reused.isSystem == isSystem &&
                        sourceDirs[pkg] == dir
                    if (unchanged && reused != null) {
                        list.add(reused)
                    } else {
                        val label = app.loadLabel(pm).toString()
                        sourceDirs[pkg] = dir
                        missingIcons.remove(pkg)
                        if (reused != null || force) {
                            iconCache.remove(pkg)
                        }
                        list.add(
                            AppItem(
                                name = label,
                                packageName = pkg,
                                isSystem = isSystem,
                                nameLower = label.lowercase(locale),
                            )
                        )
                        anyChanged = true
                    }
                }

                list.sortWith(compareBy<AppItem> { it.nameLower }.thenBy { it.packageName })

                val removedKeys = sourceDirs.keys.filter { it !in seenInstalled }
                for (removed in removedKeys) {
                    invalidatePackage(removed)
                    anyChanged = true
                }

                lastLocaleTag = localeTag
                if (!anyChanged && previous != null && previous.size == list.size &&
                    previous.indices.all { previous[it] === list[it] }
                ) {
                    return@withLock previous
                }

                if (loadSystem) {
                    cachedList = list
                    cachedUserList = list.filter { !it.isSystem }
                } else {
                    cachedUserList = list
                }
                list
            }
        }

    fun cachedIcon(packageName: String): ImageBitmap? = iconCache.get(packageName)

    suspend fun loadIcon(context: Context, packageName: String, sizePx: Int): ImageBitmap? {
        iconCache.get(packageName)?.let { return it }
        if (packageName in missingIcons) return null
        return withContext(Dispatchers.IO) {
            iconSemaphore.withPermit {
                iconCache.get(packageName)?.let { return@withPermit it }
                if (packageName in missingIcons) return@withPermit null
                val decoded = runCatching {
                    val drawable = context.packageManager.getApplicationIcon(packageName)
                    val target = sizePx.coerceIn(48, 128)
                    val iw = drawable.intrinsicWidth
                    val ih = drawable.intrinsicHeight
                    val (w, h) = if (iw > 0 && ih > 0 && iw != ih) {
                        val scale = target.toFloat() / maxOf(iw, ih).toFloat()
                        (iw * scale).toInt().coerceAtLeast(1) to (ih * scale).toInt().coerceAtLeast(1)
                    } else {
                        target to target
                    }
                    drawable.toBitmap(w, h).asImageBitmap()
                }.getOrNull()
                if (decoded != null) {
                    iconCache.put(packageName, decoded)
                } else {
                    missingIcons.add(packageName)
                }
                decoded
            }
        }
    }
}

private enum class ExceptionsPane { Overview, Routes, Addresses, Apps }

private const val RUSSIAN_IPS_RULE = "geoip:ru"

private val BypassCardShape = RoundedCornerShape(24.dp)
private val BypassControlShape = RoundedCornerShape(14.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExceptionsTab(openAppsRequest: Long = 0L) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val settingsStore = remember { SettingsStore(context) }
    val colors = MaterialTheme.colorScheme

    var pane by rememberSaveable { mutableStateOf(ExceptionsPane.Overview) }
    var handledOpenAppsRequest by rememberSaveable { mutableLongStateOf(0L) }
    LaunchedEffect(openAppsRequest) {
        if (openAppsRequest > handledOpenAppsRequest) {
            handledOpenAppsRequest = openAppsRequest
            pane = ExceptionsPane.Apps
        }
    }
    BackHandler(enabled = pane != ExceptionsPane.Overview) { pane = ExceptionsPane.Overview }

    val savedExcluded by settingsStore.excludedApps.collectAsStateWithLifecycle(initialValue = "")
    val selectedPackages = remember(savedExcluded) {
        savedExcluded.split(",").filter { it.isNotEmpty() }.toSet()
    }
    val rawAppModes by settingsStore.appModes.collectAsStateWithLifecycle(initialValue = "")
    val appModes = remember(rawAppModes) { AppModes.parse(rawAppModes) }
    var modeApp by remember { mutableStateOf<AppItem?>(null) }
    var modeFilter by rememberSaveable { mutableStateOf<String?>(null) }

    val initialApps = AppCache.cachedList ?: AppCache.cachedUserList
    var appsList by remember { mutableStateOf<List<AppItem>>(initialApps ?: emptyList()) }
    var isLoading by remember { mutableStateOf(initialApps == null) }
    var isLoadingSystem by remember { mutableStateOf(false) }
    var isRefreshingApps by remember { mutableStateOf(false) }
    var appsRefreshNonce by remember { mutableIntStateOf(0) }
    var appsForceRefreshNonce by remember { mutableIntStateOf(0) }
    var handledForceRefreshNonce by remember { mutableIntStateOf(0) }
    var isMigrationReady by remember { mutableStateOf(AppCache.migrationDone) }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current

    val isWhitelist by settingsStore.isWhitelist.collectAsStateWithLifecycle(initialValue = true)
    val routeWhitelist by settingsStore.routeWhitelist.collectAsStateWithLifecycle(initialValue = false)
    val addressWhitelist by settingsStore.addressWhitelist.collectAsStateWithLifecycle(initialValue = false)
    val savedBypass by settingsStore.bypassRoutes.collectAsStateWithLifecycle(initialValue = "")
    val savedDomainBlacklist by settingsStore.domainBypassBlacklist.collectAsStateWithLifecycle(initialValue = "")
    val savedDomainWhitelist by settingsStore.domainBypassWhitelist.collectAsStateWithLifecycle(initialValue = "")
    val isRawTunMode = true
    val tunnelRunning by TunnelManager.running.collectAsStateWithLifecycle(initialValue = false)
    val adBlockVersion by AdBlock.changes.collectAsStateWithLifecycle()
    var adBlockEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(adBlockVersion) {
        adBlockEnabled = withContext(Dispatchers.IO) {
            runCatching { AdBlock(context.filesDir).isMasterEnabled() }.getOrDefault(false)
        }
    }
    val bypassRules = remember(savedBypass, savedDomainBlacklist, savedDomainWhitelist, routeWhitelist) {
        val addresses = BypassRoutes.parseRules(savedBypass).filter(BypassRoutes::isAddressRule)
        val domains = BypassRoutes.parseRules(if (routeWhitelist) savedDomainWhitelist else savedDomainBlacklist)
        BypassRoutes.limitRules(addresses + domains)
    }
    var bypassBusy by remember { mutableStateOf(false) }
    val addressPane = pane == ExceptionsPane.Addresses
    val paneRules = remember(bypassRules, addressPane) {
        bypassRules.filter { BypassRoutes.isAddressRule(it) == addressPane }
    }
    val hasRussianIps = remember(bypassRules) { bypassRules.any { it.equals(RUSSIAN_IPS_RULE, ignoreCase = true) } }
    var russianSubnets by remember { mutableIntStateOf(0) }
    LaunchedEffect(hasRussianIps, addressPane, bypassBusy) {
        if (hasRussianIps && addressPane && !bypassBusy) {
            russianSubnets = withContext(Dispatchers.IO) {
                runCatching { GeoDatabases(context).entries(RUSSIAN_IPS_RULE, 65_536, truncate = true).size }.getOrDefault(0)
            }
        }
    }
    var newRule by remember { mutableStateOf("") }
    var bypassHint by remember { mutableStateOf<String?>(null) }
    var shareBusy by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showRuDialog by remember { mutableStateOf(false) }
    var showGeoDialog by remember { mutableStateOf(false) }

    var showExportDialog by remember { mutableStateOf(false) }
    var exportScope by remember { mutableStateOf(BypassShare.Scope.All) }
    var pendingExportScope by remember { mutableStateOf<BypassShare.Scope?>(null) }

    var showImportDialog by remember { mutableStateOf(false) }
    var pendingImportJson by remember { mutableStateOf<String?>(null) }
    var importPeek by remember { mutableStateOf<BypassShare.PeekResult?>(null) }
    var importScope by remember { mutableStateOf(BypassShare.Scope.All) }

    fun persistBypass(rules: List<String>, limitNote: String? = null) {
        scope.launch {
            bypassBusy = true
            bypassHint = null
            try {
                val capped = BypassRoutes.limitRules(rules)
                val raw = capped.joinToString("\n")
                val addresses = capped.filter(BypassRoutes::isAddressRule)
                val domains = capped.filterNot(BypassRoutes::isAddressRule)
                settingsStore.saveBypassRoutes(addresses.joinToString("\n"))
                if (routeWhitelist) settingsStore.saveDomainBypassWhitelist(domains.joinToString("\n"))
                else settingsStore.saveDomainBypassBlacklist(domains.joinToString("\n"))
                // Не резолвим весь список на экране сохранения: DNS-разрешение тысяч доменов
                // делается при создании TUN, а установленный RAW TUN всё равно нельзя
                // перенастроить на лету. Сохраняем недавние DNS-результаты для неизменённых
                // доменов — cache miss сам разрешит только новые правила.
                bypassHint = when {
                    capped.isEmpty() -> null
                    limitNote != null -> limitNote
                    isRawTunMode && tunnelRunning -> "Сохранено. Применится при следующем подключении"
                    else -> "Сохранено"
                }
            } catch (e: Exception) {
                bypassHint = "Ошибка: ${e.message}"
            } finally {
                bypassBusy = false
            }
        }
    }

    fun addBypassRule() {
        val rule = newRule.trim()
        if (rule.isEmpty() || bypassBusy) return
        if (bypassRules.any { it.equals(rule, ignoreCase = true) }) {
            bypassHint = "Уже в списке"
            newRule = ""
            return
        }
        if (bypassRules.size >= BypassRoutes.MAX_RULES) {
            bypassHint = "Лимит ${BypassRoutes.MAX_RULES} сайтов"
            return
        }
        newRule = ""
        persistBypass(bypassRules + rule)
    }

    /** Скачивает свежую базу российских IP и ставит её в список «мимо VPN». */
    fun addRussianIps() {
        if (bypassBusy) return
        scope.launch {
            bypassBusy = true
            bypassHint = "Скачиваю IP российских сайтов…"
            try {
                val count = withContext(Dispatchers.IO) {
                    val geo = GeoDatabases(context)
                    val source = geo.sources().first { it.id == GeoDatabases.RUSSIAN_IPS_ID }
                    // Нет сети, но база уже скачана — работаем с ней.
                    runCatching { geo.update(source) }.onFailure { error ->
                        if (error is kotlinx.coroutines.CancellationException || !geo.installed(source)) throw error
                    }
                    geo.entries(RUSSIAN_IPS_RULE, 65_536, truncate = true).size
                }
                val saved = BypassRoutes.parseRules(settingsStore.bypassRoutes.first())
                if (saved.none { it.equals(RUSSIAN_IPS_RULE, ignoreCase = true) }) {
                    settingsStore.saveBypassRoutes((listOf(RUSSIAN_IPS_RULE) + saved).joinToString("\n"))
                }
                if (addressWhitelist) settingsStore.saveAddressWhitelist(false)
                russianSubnets = count
                bypassHint = "IP России скачаны: подсетей $count. Идут мимо VPN" +
                    if (tunnelRunning) " после переподключения" else ""
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                bypassHint = "Не удалось скачать IP России: ${e.message}"
            } finally {
                bypassBusy = false
            }
        }
    }

    fun removeBypassRule(rule: String) {
        if (bypassBusy) return
        persistBypass(bypassRules.filterNot { it == rule })
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val chosen = pendingExportScope
        pendingExportScope = null
        if (uri == null || chosen == null) return@rememberLauncherForActivityResult
        scope.launch {
            shareBusy = true
            try {
                val json = BypassShare.exportJson(settingsStore, chosen)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("Не удалось сохранить файл")
                }
                val what = when (chosen) {
                    BypassShare.Scope.All -> "всё"
                    BypassShare.Scope.Routes -> "сайты"
                    BypassShare.Scope.Apps -> "приложения"
                }
                Toast.makeText(context, "Экспорт ($what) готов", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(context, "Ошибка экспорта: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                shareBusy = false
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            shareBusy = true
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        it.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Не удалось прочитать файл")
                }
                val peek = BypassShare.peek(text)
                if (!peek.hasRoutes && !peek.hasApps) {
                    Toast.makeText(context, "В файле нет данных обхода", Toast.LENGTH_LONG).show()
                    return@launch
                }
                pendingImportJson = text
                importPeek = peek
                importScope = when {
                    peek.hasRoutes && peek.hasApps -> BypassShare.Scope.All
                    peek.hasRoutes -> BypassShare.Scope.Routes
                    else -> BypassShare.Scope.Apps
                }
                showImportDialog = true
            } catch (e: Exception) {
                Toast.makeText(context, "Ошибка чтения: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                shareBusy = false
            }
        }
    }

    // Разрешение VPN для локального DNS-фильтра («Только AdBlock без VPN-туннеля»).
    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            scope.launch {
                when (val outcome = LocalAdBlock.start(context)) {
                    LocalAdBlock.Outcome.Started ->
                        Toast.makeText(context, "Локальный AdBlock запущен", Toast.LENGTH_SHORT).show()
                    is LocalAdBlock.Outcome.Failed ->
                        Toast.makeText(context, "AdBlock: ${outcome.message}", Toast.LENGTH_LONG).show()
                    else -> Unit
                }
            }
        } else {
            Toast.makeText(context, "Разрешение VPN не выдано — локальный AdBlock не запущен", Toast.LENGTH_LONG).show()
        }
    }

    fun handleLocalAdBlock(outcome: LocalAdBlock.Outcome) {
        when (outcome) {
            LocalAdBlock.Outcome.Started -> Unit
            is LocalAdBlock.Outcome.NeedPermission -> vpnPermissionLauncher.launch(outcome.intent)
            LocalAdBlock.Outcome.TunnelRunning ->
                Toast.makeText(
                    context,
                    "VPN-туннель работает: локальный AdBlock включится сразу после отключения",
                    Toast.LENGTH_LONG,
                ).show()
            LocalAdBlock.Outcome.NoApps ->
                Toast.makeText(context, AppRouting.NO_ADBLOCK_APPS_SELECTED_MESSAGE, Toast.LENGTH_LONG).show()
            is LocalAdBlock.Outcome.Failed ->
                Toast.makeText(context, "AdBlock: ${outcome.message}", Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(Unit) {
        if (!AppCache.migrationDone) {
            withContext(Dispatchers.IO) {
                settingsStore.migrateLegacyWhitelistMode()
            }
            AppCache.migrationDone = true
        }
        isMigrationReady = true
    }

    DisposableEffect(context) {
        val appContext = context.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart
                if (!pkg.isNullOrEmpty() && pkg != appContext.packageName) {
                    AppCache.invalidatePackage(pkg)
                }
                appsRefreshNonce++
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        onDispose {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME &&
                (AppCache.cachedUserList != null || AppCache.cachedList != null)
            ) {
                appsRefreshNonce++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(pane) {
        if (pane == ExceptionsPane.Apps &&
            (AppCache.cachedUserList != null || AppCache.cachedList != null)
        ) {
            appsRefreshNonce++
        }
    }

    LaunchedEffect(showSystemApps, appsRefreshNonce, appsForceRefreshNonce) {
        val force = appsForceRefreshNonce > handledForceRefreshNonce
        if (force) handledForceRefreshNonce = appsForceRefreshNonce
        val cold = AppCache.cachedList == null && AppCache.cachedUserList == null
        val loadingSystemFirstTime = showSystemApps && AppCache.cachedList == null && !cold
        if (cold) {
            isLoading = true
        } else if (loadingSystemFirstTime) {
            isLoadingSystem = true
        } else if (force) {
            isRefreshingApps = true
        }
        try {
            val loaded = AppCache.refresh(context, includeSystem = showSystemApps, force = force)
            if (appsList !== loaded) appsList = loaded
        } finally {
            isLoading = false
            isLoadingSystem = false
            isRefreshingApps = false
        }
    }

    val filteredApps = remember(appsList, showSystemApps, searchQuery, selectedPackages, modeFilter, appModes, isWhitelist) {
        val baseList = if (showSystemApps) appsList else appsList.filter { !it.isSystem }
        val needle = searchQuery.trim().lowercase(Locale.getDefault())
        val searched = if (needle.isEmpty()) {
            baseList
        } else {
            baseList.filter {
                it.nameLower.contains(needle) ||
                    it.packageName.contains(needle, ignoreCase = true)
            }
        }
        val matchingApps = modeFilter?.let { wanted ->
            val fallbackMode = if (isWhitelist) AppModes.DIRECT else AppModes.TUNNEL_ADBLOCK
            searched.filter { app ->
                (AppModes.effective(app.packageName, selectedPackages, isWhitelist, appModes) ?: fallbackMode) == wanted
            }
        } ?: searched
        matchingApps.sortedWith(
            compareByDescending<AppItem> {
                it.packageName in selectedPackages || it.packageName in appModes
            }
                .thenBy { it.nameLower }
                .thenBy { it.packageName }
        )
    }

    if (pane == ExceptionsPane.Overview) {
        val configuredApps = selectedPackages + appModes.keys
        val primaryApps = configuredApps.count { pkg ->
            val mode = AppModes.effective(pkg, selectedPackages, isWhitelist, appModes) ?: return@count false
            if (isWhitelist) AppModes.usesTunnel(mode) else !AppModes.usesTunnel(mode)
        }
        val extraModeApps = configuredApps.size - primaryApps
        RoutingOverview(
            appsListName = if (isWhitelist) "Белый список" else "Чёрный список",
            domainsListName = if (routeWhitelist) "Белый список" else "Чёрный список",
            addressesListName = if (addressWhitelist) "Белый список" else "Чёрный список",
            apps = primaryApps,
            extraModeApps = extraModeApps,
            domains = bypassRules.count { !BypassRoutes.isAddressRule(it) },
            addresses = bypassRules.count { BypassRoutes.isAddressRule(it) }.let { count ->
                when {
                    !hasRussianIps -> "$count"
                    count > 1 -> "IP России и ещё ${count - 1}"
                    else -> "IP России"
                }
            },
            busy = shareBusy || bypassBusy,
            onApps = { pane = ExceptionsPane.Apps },
            onRoutes = { bypassHint = null; newRule = ""; pane = ExceptionsPane.Routes },
            onAddresses = { bypassHint = null; newRule = ""; pane = ExceptionsPane.Addresses },
            onExport = { showExportDialog = true },
            onImport = { importLauncher.launch("*/*") },
        )
    } else Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { pane = ExceptionsPane.Overview }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад к маршрутам")
            }
            Text(
                when (pane) {
                    ExceptionsPane.Apps -> "Приложения"
                    ExceptionsPane.Addresses -> "IP-адреса"
                    else -> "Домены"
                },
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.2).sp
                ),
                color = colors.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (pane == ExceptionsPane.Apps) {
                IconButton(
                    onClick = { appsForceRefreshNonce++ },
                    enabled = !isLoading && !isLoadingSystem && !isRefreshingApps
                ) {
                    Icon(
                        Icons.Filled.Refresh,
                        contentDescription = "Обновить список приложений",
                        tint = colors.onSurfaceVariant
                    )
                }
            }
            IconButton(
                onClick = { showExportDialog = true },
                enabled = !shareBusy && !bypassBusy
            ) {
                Icon(
                    Icons.Outlined.FileUpload,
                    contentDescription = "Экспорт",
                    tint = colors.onSurfaceVariant
                )
            }
            IconButton(
                onClick = { importLauncher.launch("*/*") },
                enabled = !shareBusy && !bypassBusy
            ) {
                Icon(
                    Icons.Outlined.FileDownload,
                    contentDescription = "Импорт",
                    tint = colors.onSurfaceVariant
                )
            }
        }

        if (bypassBusy || shareBusy || isRefreshingApps) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .height(2.dp),
                color = colors.primary,
                trackColor = colors.surfaceVariant
            )
        }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = 4.dp),
            shape = BypassCardShape,
            color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            when (pane) {
                ExceptionsPane.Overview -> Unit
                ExceptionsPane.Routes, ExceptionsPane.Addresses -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 18.dp, end = 8.dp, top = 14.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Правил: ${paneRules.size}",
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.2.sp
                                ),
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            if (paneRules.isNotEmpty()) {
                                TextButton(
                                    onClick = { showClearConfirm = true },
                                    enabled = !bypassBusy,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        "Очистить",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = colors.error
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            TextButton(
                                onClick = { if (addressPane) addRussianIps() else showRuDialog = true },
                                enabled = !bypassBusy && bypassRules.size < BypassRoutes.MAX_RULES,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.FileDownload,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    when {
                                        !addressPane -> "Российские сайты"
                                        hasRussianIps -> "Обновить IP России"
                                        else -> "Скачать IP России"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            TextButton(
                                onClick = { showGeoDialog = true },
                                enabled = !bypassBusy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    Icons.Filled.Language,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Геобазы", style = MaterialTheme.typography.labelLarge)
                            }
                        }

                        val whitelist = if (addressPane) addressWhitelist else routeWhitelist
                        fun saveWhitelist(value: Boolean) {
                            scope.launch {
                                if (addressPane) settingsStore.saveAddressWhitelist(value) else settingsStore.saveRouteWhitelist(value)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = !whitelist,
                                onClick = { saveWhitelist(false) },
                                label = { Text("Мимо VPN") },
                            )
                            FilterChip(
                                selected = whitelist,
                                onClick = { saveWhitelist(true) },
                                label = { Text("Только они через VPN") },
                            )
                        }

                        BypassInputBar(
                            value = newRule,
                            onValueChange = { newRule = it.filter { c -> c != '\n' && c != '\r' } },
                            enabled = !bypassBusy,
                            canAdd = !bypassBusy &&
                                newRule.isNotBlank() &&
                                bypassRules.size < BypassRoutes.MAX_RULES,
                            busy = bypassBusy,
                            onAdd = { addBypassRule() },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 4.dp)
                        )
                        GeoRuleSuggestions(newRule) { newRule = it; addBypassRule() }

                        bypassHint?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(top = 10.dp),
                            color = colors.outlineVariant.copy(alpha = 0.35f)
                        )

                        if (paneRules.isEmpty()) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if (addressPane) "Список пуст\nСкачайте IP России или введите свой адрес"
                                    else "Список пуст\nДобавьте российские сайты или свой домен",
                                    textAlign = TextAlign.Center,
                                    color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 12.dp)
                            ) {
                                items(paneRules, key = { it }) { rule ->
                                    BypassRuleRow(
                                        rule = when {
                                            !rule.equals(RUSSIAN_IPS_RULE, ignoreCase = true) -> rule
                                            russianSubnets > 0 -> "IP российских сайтов · подсетей $russianSubnets"
                                            else -> "IP российских сайтов"
                                        },
                                        enabled = !bypassBusy,
                                        onRemove = { removeBypassRule(rule) }
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        color = colors.outlineVariant.copy(alpha = 0.22f)
                                    )
                                }
                            }
                        }
                    }
                }

                ExceptionsPane.Apps -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        BypassSearchBar(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 14.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = modeFilter == null,
                                onClick = { modeFilter = null },
                                label = { Text("Все") },
                            )
                            AppModes.options.forEach { option ->
                                FilterChip(
                                    selected = modeFilter == option.id,
                                    onClick = { modeFilter = if (modeFilter == option.id) null else option.id },
                                    leadingIcon = {
                                        Icon(appModeIcon(option.id), contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    label = { Text(option.short) },
                                )
                            }
                        }
                        Text(
                            "Долгое нажатие на приложение — режим и DNS",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    "Режим",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    if (isWhitelist) "БС: выбранные — через VPN или по своему режиму"
                                    else "ЧС: выбранные — мимо VPN или по своему режиму",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            SingleChoiceSegmentedButtonRow {
                                SegmentedButton(
                                    selected = !isWhitelist,
                                    onClick = {
                                        if (isWhitelist) {
                                            scope.launch {
                                                settingsStore.saveExceptionsMode(false)
                                                LocalAdBlock.refreshIfRunning(context)?.let { handleLocalAdBlock(it) }
                                            }
                                        }
                                    },
                                    enabled = isMigrationReady,
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                    colors = SegmentedButtonDefaults.colors(
                                        activeContainerColor = colors.primary,
                                        activeContentColor = colors.onPrimary,
                                        inactiveContainerColor = Color.Transparent,
                                        inactiveContentColor = colors.onSurfaceVariant
                                    )
                                ) { Text("ЧС", style = MaterialTheme.typography.labelMedium) }
                                SegmentedButton(
                                    selected = isWhitelist,
                                    onClick = {
                                        if (!isWhitelist) {
                                            scope.launch {
                                                settingsStore.saveExceptionsMode(true)
                                                LocalAdBlock.refreshIfRunning(context)?.let { handleLocalAdBlock(it) }
                                            }
                                        }
                                    },
                                    enabled = isMigrationReady,
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                    colors = SegmentedButtonDefaults.colors(
                                        activeContainerColor = colors.primary,
                                        activeContentColor = colors.onPrimary,
                                        inactiveContainerColor = Color.Transparent,
                                        inactiveContentColor = colors.onSurfaceVariant
                                    )
                                ) { Text("БС", style = MaterialTheme.typography.labelMedium) }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Системные",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = showSystemApps,
                                onCheckedChange = { showSystemApps = it }
                            )
                        }

                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.35f))

                        if (isLoadingSystem) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }

                        if (!isMigrationReady || isLoading) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                            }
                        } else {
                            LazyColumn(
                                state = rememberLazyListState(),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 12.dp)
                            ) {
                                items(filteredApps, key = { it.packageName }, contentType = { "app" }) { app ->
                                    val isSelected = selectedPackages.contains(app.packageName)
                                    AppRow(
                                        app = app,
                                        isSelected = isSelected,
                                        mode = if (isSelected || appModes.containsKey(app.packageName)) {
                                            AppModes.effective(app.packageName, selectedPackages, isWhitelist, appModes)
                                        } else null,
                                        adBlockEnabled = adBlockEnabled,
                                        onLongPress = { modeApp = app },
                                        onClick = {
                                            scope.launch {
                                                // При установке галочки сохраняем явно выбранный режим (например, «Только AdBlock»);
                                                // при снятии — убираем приложение и сбрасываем его режим.
                                                settingsStore.toggleAppSelection(app.packageName)
                                                LocalAdBlock.refreshIfRunning(context)?.let { handleLocalAdBlock(it) }
                                            }
                                        }
                                    )
                                    HorizontalDivider(
                                        modifier = Modifier.padding(start = 68.dp, end = 16.dp),
                                        color = colors.outlineVariant.copy(alpha = 0.22f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        MrttDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(if (addressPane) "Очистить адреса?" else "Очистить домены?") },
            text = { Text("Будет удалено правил: ${paneRules.size}.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        persistBypass(bypassRules - paneRules.toSet())
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error)
                ) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Отмена") }
            }
        )
    }

    modeApp?.let { app ->
        AppModeDialog(
            appName = app.name,
            current = AppModes.effective(app.packageName, selectedPackages, isWhitelist, appModes)
                ?: if (isWhitelist) AppModes.DIRECT else AppModes.TUNNEL_ADBLOCK,
            adBlockEnabled = adBlockEnabled,
            onSelect = { mode ->
                scope.launch {
                    // Сохраняем выбранный режим и сразу отмечаем приложение галочкой,
                    // чтобы пользователь видел его активным и не сбрасывал режим повторным нажатием.
                    settingsStore.saveAppModeSelection(app.packageName, mode)
                    if (mode == AppModes.ADBLOCK) {
                        Toast.makeText(context, "Запускаю локальный AdBlock…", Toast.LENGTH_SHORT).show()
                    }
                    val outcome = LocalAdBlock.onModeSelected(context, mode)
                    if (mode == AppModes.ADBLOCK && outcome is LocalAdBlock.Outcome.Started) {
                        Toast.makeText(context, "Локальный AdBlock запущен — реклама блокируется", Toast.LENGTH_SHORT).show()
                    } else {
                        outcome?.let { handleLocalAdBlock(it) }
                    }
                }
            },
            onClose = { modeApp = null },
        )
    }

    if (showRuDialog) {
        RuDomainsDialog(
            available = BypassRoutes.MAX_RULES - bypassRules.size,
            onClose = { showRuDialog = false },
            onAdd = { incoming ->
                val currentRaw = savedDomainBlacklist
                val wasRunning = tunnelRunning
                scope.launch {
                    bypassBusy = true
                    try {
                        val (mergedText, added) = withContext(Dispatchers.Default) {
                            val existing = BypassRoutes.parseRules(currentRaw)
                            val existingSet = existing.mapTo(hashSetOf()) { it.lowercase(Locale.US) }
                            val uniqueIncoming = incoming.filter { rule ->
                                existingSet.add(rule.lowercase(Locale.US))
                            }
                            val merged = BypassRoutes.limitRules(existing + uniqueIncoming)
                            merged.joinToString("\n") to (merged.size - existing.size)
                        }
                        settingsStore.saveDomainBypassBlacklist(mergedText)
                        if (routeWhitelist) {
                            settingsStore.saveRouteWhitelist(false)
                        }
                        bypassHint = buildString {
                            if (added == 0) {
                                append("Все эти сайты уже в списке")
                            } else {
                                append("Добавлено сайтов: $added. Идут мимо VPN")
                            }
                            if (wasRunning && added > 0) append(". Переподключитесь для применения")
                        }
                    } catch (e: Exception) {
                        bypassHint = "Ошибка: ${e.message}"
                    } finally { bypassBusy = false }
                }
            },
        )
    }

    if (showGeoDialog) {
        val existingSet = remember(bypassRules) {
            bypassRules.mapTo(hashSetOf()) { it.lowercase(Locale.US) }
        }
        GeoDatabaseDialog(
            onClose = { showGeoDialog = false },
            existingRules = existingSet,
            onUseRule = { rawRule ->
                val rule = rawRule.trim()
                if (rule.isEmpty() || bypassBusy) return@GeoDatabaseDialog
                val isAddress = BypassRoutes.isAddressRule(rule)
                val targetWhitelist = if (isAddress) false else routeWhitelist
                val currentRaw = when {
                    isAddress -> savedBypass
                    targetWhitelist -> savedDomainWhitelist
                    else -> savedDomainBlacklist
                }
                val wasRunning = tunnelRunning
                scope.launch {
                    bypassBusy = true
                    try {
                        val (mergedText, added) = withContext(Dispatchers.Default) {
                            val existing = BypassRoutes.parseRules(currentRaw)
                            if (existing.any { it.equals(rule, ignoreCase = true) }) {
                                currentRaw to false
                            } else {
                                val merged = BypassRoutes.limitRules(existing + rule)
                                merged.joinToString("\n") to (merged.size > existing.size)
                            }
                        }
                        if (added) {
                            when {
                                isAddress -> settingsStore.saveBypassRoutes(mergedText)
                                targetWhitelist -> settingsStore.saveDomainBypassWhitelist(mergedText)
                                else -> settingsStore.saveDomainBypassBlacklist(mergedText)
                            }
                            val note = if (wasRunning) {
                                "Добавлено: $rule (переподключитесь для применения)"
                            } else {
                                "Добавлено: $rule"
                            }
                            bypassHint = note
                            Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "$rule уже в списке", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        val err = "Ошибка: ${e.message}"
                        bypassHint = err
                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    } finally {
                        bypassBusy = false
                    }
                }
            },
        )
    }

    if (showExportDialog) {
        MrttDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("Экспорт") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Что сохранить в файл?",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    ScopeRadio(
                        label = "Всё",
                        subtitle = "Сайты и приложения",
                        selected = exportScope == BypassShare.Scope.All,
                        onClick = { exportScope = BypassShare.Scope.All }
                    )
                    ScopeRadio(
                        label = "Только сайты",
                        subtitle = "${bypassRules.size} правил",
                        selected = exportScope == BypassShare.Scope.Routes,
                        onClick = { exportScope = BypassShare.Scope.Routes }
                    )
                    ScopeRadio(
                        label = "Только приложения",
                        subtitle = "${selectedPackages.size} · ${if (isWhitelist) "БС" else "ЧС"}",
                        selected = exportScope == BypassShare.Scope.Apps,
                        onClick = { exportScope = BypassShare.Scope.Apps }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showExportDialog = false
                        pendingExportScope = exportScope
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                        val suffix = when (exportScope) {
                            BypassShare.Scope.All -> "all"
                            BypassShare.Scope.Routes -> "sites"
                            BypassShare.Scope.Apps -> "apps"
                        }
                        exportLauncher.launch("mrtt_bypass_${suffix}_$stamp.json")
                    }
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("Отмена") }
            }
        )
    }

    if (showImportDialog) {
        val peek = importPeek
        MrttDialog(
            onDismissRequest = {
                showImportDialog = false
                pendingImportJson = null
                importPeek = null
            },
            title = { Text("Импорт") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (peek != null) {
                        Text(
                            buildString {
                                if (peek.hasRoutes) append("${peek.routesCount} сайтов")
                                if (peek.hasRoutes && peek.hasApps) append(" · ")
                                if (peek.hasApps) {
                                    append("${peek.appsCount} прилож. (${if (peek.isWhitelist) "БС" else "ЧС"})")
                                }
                                if (peek.isPlainText) append(" · текстовый список")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    Text("Что заменить в текущих настройках?", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                    ScopeRadio(
                        label = "Всё",
                        subtitle = "Сайты и приложения",
                        selected = importScope == BypassShare.Scope.All,
                        enabled = peek?.hasRoutes == true && peek.hasApps,
                        onClick = { importScope = BypassShare.Scope.All }
                    )
                    ScopeRadio(
                        label = "Только сайты",
                        subtitle = "Приложения не трогать",
                        selected = importScope == BypassShare.Scope.Routes,
                        enabled = peek?.hasRoutes == true,
                        onClick = { importScope = BypassShare.Scope.Routes }
                    )
                    ScopeRadio(
                        label = "Только приложения",
                        subtitle = "Сайты не трогать",
                        selected = importScope == BypassShare.Scope.Apps,
                        enabled = peek?.hasApps == true,
                        onClick = { importScope = BypassShare.Scope.Apps }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val json = pendingImportJson
                        val chosen = importScope
                        showImportDialog = false
                        pendingImportJson = null
                        importPeek = null
                        if (json == null) return@TextButton
                        scope.launch {
                            shareBusy = true
                            bypassBusy = true
                            bypassHint = null
                            try {
                                val result = BypassShare.importJson(settingsStore, json, chosen)
                                if (chosen == BypassShare.Scope.All || chosen == BypassShare.Scope.Apps) {
                                    LocalAdBlock.refreshIfRunning(context)?.let { handleLocalAdBlock(it) }
                                }
                                val bypassBuild = if (
                                    chosen == BypassShare.Scope.All ||
                                    chosen == BypassShare.Scope.Routes
                                ) {
                                    withContext(Dispatchers.IO) {
                                        val raw = settingsStore.bypassRoutes.first()
                                        BypassRoutes.buildAllowedIpsSuspend(
                                            rawRules = raw,
                                            context = context,
                                            domainWhitelist = settingsStore.routeWhitelist.first(),
                                            addressWhitelist = settingsStore.addressWhitelist.first(),
                                            preferExcludeRoutes = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU,
                                            deadlineMs = 3_000L,
                                        )
                                    }
                                } else null
                                // Иначе остаётся старая подсказка «Обход сайтов выключен»
                                // до пересоздания вкладки.
                                if (chosen != BypassShare.Scope.Apps) {
                                    pane = ExceptionsPane.Routes
                                    bypassHint = when {
                                        bypassBuild?.geoErrors?.isNotEmpty() == true -> bypassBuild.geoErrors.take(2).joinToString("\n")
                                        bypassBuild?.unresolved?.isNotEmpty() == true ->
                                            "Не резолвится: ${bypassBuild.unresolved.take(2).joinToString()}"
                                        bypassBuild?.truncated == true ->
                                            "Список урезан — слишком много адресов"
                                        else -> null
                                    }
                                }
                                val warn = buildString {
                                    if (result.routesTruncated) {
                                        append(" ⚠ до ${BypassRoutes.MAX_RULES} сайтов")
                                    }
                                    if (bypassBuild?.truncated == true) {
                                        append(" ⚠ часть IP не влезла")
                                    }
                                }
                                val summary = when (result.scope) {
                                    BypassShare.Scope.All ->
                                        "${result.routes} сайтов, ${result.apps} прилож. (${if (result.isWhitelist) "БС" else "ЧС"})"
                                    BypassShare.Scope.Routes -> "${result.routes} сайтов"
                                    BypassShare.Scope.Apps ->
                                        "${result.apps} прилож. (${if (result.isWhitelist) "БС" else "ЧС"})"
                                }
                                Toast.makeText(context, "Импорт: $summary$warn", Toast.LENGTH_LONG).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, "Ошибка импорта: ${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                shareBusy = false
                                bypassBusy = false
                            }
                        }
                    }
                ) { Text("Импортировать") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showImportDialog = false
                        pendingImportJson = null
                        importPeek = null
                    }
                ) { Text("Отмена") }
            }
        )
    }
}

@Composable
private fun BypassInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    canAdd: Boolean,
    busy: Boolean,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.height(52.dp),
        shape = BypassControlShape,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outline.copy(alpha = 0.55f)),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = colors.onSurface,
                    fontSize = 14.sp
                ),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (canAdd) onAdd() }),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 14.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                "домен, *.site.ru или IP…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                                fontSize = 14.sp
                            )
                        }
                        inner()
                    }
                }
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(1.dp)
                    .background(colors.outlineVariant.copy(alpha = 0.45f))
            )
            IconButton(
                onClick = onAdd,
                enabled = canAdd,
                modifier = Modifier.size(52.dp)
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = colors.primary
                    )
                } else {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = "Добавить",
                        tint = if (canAdd) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.35f)
                    )
                }
            }
        }
    }
}

@Composable
private fun BypassSearchBar(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.height(48.dp),
        shape = BypassControlShape,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outline.copy(alpha = 0.55f)),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Outlined.Search,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.onSurfaceVariant
            )
            Spacer(Modifier.width(10.dp))
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = Modifier.weight(1f),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                "Поиск…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant.copy(alpha = 0.65f)
                            )
                        }
                        inner()
                    }
                }
            )
        }
    }
}

@Composable
private fun ScopeRadio(
    label: String,
    subtitle: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .selectable(
                selected = selected,
                enabled = enabled,
                onClick = onClick,
                role = Role.RadioButton
            )
            .padding(vertical = 6.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                }
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                }
            )
        }
    }
}

@Composable
private fun BypassRuleRow(
    rule: String,
    enabled: Boolean,
    onRemove: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(start = 18.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = rule,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = FontWeight.Normal,
                letterSpacing = 0.1.sp
            ),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        IconButton(
            onClick = onRemove,
            enabled = enabled,
            modifier = Modifier.size(40.dp)
        ) {
            Icon(
                Icons.Filled.Close,
                contentDescription = "Удалить",
                modifier = Modifier.size(16.dp),
                tint = colors.onSurfaceVariant.copy(alpha = 0.55f)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppRow(
    app: AppItem,
    isSelected: Boolean,
    mode: String?,
    adBlockEnabled: Boolean = true,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = Color.Transparent,
        contentColor = colors.onSurface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongPress)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val iconContext = LocalContext.current.applicationContext
            val iconSizePx = with(LocalDensity.current) { 36.dp.roundToPx().coerceIn(48, 128) }
            var iconBitmap by remember(app.packageName) {
                mutableStateOf(app.icon ?: AppCache.cachedIcon(app.packageName))
            }
            LaunchedEffect(app.packageName, iconSizePx) {
                if (iconBitmap == null) {
                    iconBitmap = AppCache.loadIcon(iconContext, app.packageName, iconSizePx)
                }
            }
            val renderedIcon = iconBitmap
            if (renderedIcon != null) {
                Image(
                    bitmap = renderedIcon,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(36.dp).clip(RoundedCornerShape(8.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(colors.surfaceVariant, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = app.name.firstOrNull()?.uppercaseChar()?.toString().orEmpty(),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                Text(
                    text = app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1
                )
            }

            val badge = AppModes.displayBadge(mode, adBlockEnabled)
            if (mode != null && badge != null) {
                val (label, active) = badge
                val tint = if (active) colors.primary else colors.onSurfaceVariant
                val bg = if (active) colors.primary.copy(alpha = 0.12f) else colors.surfaceVariant.copy(alpha = 0.6f)
                Row(
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .background(bg, RoundedCornerShape(10.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        appModeIcon(AppModes.displayIconMode(mode, adBlockEnabled)),
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(label, style = MaterialTheme.typography.labelSmall, color = tint)
                }
            }
            Checkbox(
                checked = isSelected,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = colors.primary)
            )
        }
    }
}

/** Обзор маршрутизации как в MRTT 1.0: что исключено и куда перейти. */
@Composable
private fun RoutingOverview(
    appsListName: String,
    domainsListName: String,
    addressesListName: String,
    apps: Int,
    extraModeApps: Int = 0,
    domains: Int,
    addresses: String,
    busy: Boolean,
    onApps: () -> Unit,
    onRoutes: () -> Unit,
    onAddresses: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    fun direction(name: String) = if (name == "Белый список") "через VPN" else "мимо VPN"
    val appsSummary = buildString {
        append("$appsListName: $apps ${direction(appsListName)}")
        if (extraModeApps > 0) append(" · ещё $extraModeApps с особым режимом")
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RoutingCard("Маршрутизация приложений", appsSummary, Icons.Filled.Apps, "Список приложений", onApps)
        RoutingCard("Маршрутизация доменов", "$domainsListName: $domains ${direction(domainsListName)}", Icons.Filled.Language, "Список доменов", onRoutes)
        RoutingCard("Маршрутизация адресов", "$addressesListName: $addresses ${direction(addressesListName)}", Icons.Filled.Dns, "Список адресов", onAddresses)
        AppSectionCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Импорт и экспорт правил", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text("Резервное копирование и перенос настроек", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onImport, enabled = !busy, shape = CircleShape, modifier = Modifier.weight(1f).height(56.dp)) {
                    Text("Импорт", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(onClick = onExport, enabled = !busy, shape = CircleShape, modifier = Modifier.weight(1f).height(56.dp)) {
                    Text("Экспорт", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun RoutingCard(title: String, summary: String, icon: androidx.compose.ui.graphics.vector.ImageVector, action: String, onClick: () -> Unit) {
    AppSectionCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = onClick, shape = CircleShape, modifier = Modifier.fillMaxWidth().height(56.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(action, fontWeight = FontWeight.SemiBold)
        }
    }
}
