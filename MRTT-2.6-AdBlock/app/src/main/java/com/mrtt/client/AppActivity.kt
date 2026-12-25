package com.mrtt.client

import com.mrtt.client.ui.DeploymentStatusButton
import com.mrtt.client.ui.SshHostConfirmation

import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.mrtt.client.ui.LiquidBackdrop
import com.mrtt.client.ui.LiquidFloatingBottomBar
import com.mrtt.client.ui.LiquidFloatingBottomBarItem
import com.mrtt.client.ui.LocalLiquidTabActive
import com.mrtt.client.ui.LocalNavBarBottomReserve
import com.mrtt.client.ui.AppWindowLayout
import com.mrtt.client.ui.FoldSplit
import com.mrtt.client.ui.HolidayIconQuestion
import com.mrtt.client.ui.LocalWindowFold
import com.mrtt.client.ui.NavigationSideRail
import com.mrtt.client.ui.RailItem
import com.mrtt.client.ui.ReadableWidth
import com.mrtt.client.ui.ReceivedLookDialog
import com.mrtt.client.ui.rememberAppWindowLayout
import com.mrtt.client.ui.rememberWindowFold
import com.mrtt.client.ui.MissingAppsGlassOverlay
import com.mrtt.client.ui.layerLiquidBackdrop
import com.mrtt.client.ui.rememberCombinedLiquidBackdrop
import com.mrtt.client.ui.rememberLayerLiquidBackdrop

import com.mrtt.client.ui.rememberQrScanner

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import kotlinx.coroutines.launch
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.mrtt.client.ui.AppUpdateDialog
import com.mrtt.client.ui.DownloadTasks
import com.mrtt.client.ui.MrttProfiles
import com.mrtt.client.ui.ProfileListState
import com.mrtt.client.ui.LogsTab
import com.mrtt.client.ui.SettingsTab
import com.mrtt.client.ui.rememberTransportDetails
import com.mrtt.client.ui.MrttQuickSettings
import com.mrtt.client.ui.ServersTab
import com.mrtt.client.ui.ExceptionsTab
import com.mrtt.client.ui.AdBlockTab
import com.mrtt.client.ui.AiTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

class AppActivity : ComponentActivity() {

    private val batteryLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Диалог оптимизации батареи закрыт — VPN-разрешение запрашиваем только при подключении.
    }

    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        checkAndRequestBattery()
    }

    /**
     * VPN consent живёт на Activity, а не во вкладке Settings:
     * иначе при auto-switch на «Логи» launcher снимается и после «Разрешить» старт зависает.
     */
    @Volatile
    private var pendingAfterVpnGranted: (() -> Unit)? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val cont = pendingAfterVpnGranted
        pendingAfterVpnGranted = null
        if (cont == null) return@registerForActivityResult
        if (android.net.VpnService.prepare(this) == null) {
            cont()
        } else {
            TunnelManager.cancelConnectingIfNeeded()
            Toast.makeText(this, "VPN-разрешение не выдано", Toast.LENGTH_SHORT).show()
        }
    }

    fun prepareVpnThen(onGranted: () -> Unit) {
        val vpnIntent = android.net.VpnService.prepare(this)
        if (vpnIntent != null) {
            pendingAfterVpnGranted = onGranted
            vpnPermissionLauncher.launch(vpnIntent)
        } else {
            onGranted()
        }
    }

    companion object {
        var activeActivities = 0
        var isForeground: Boolean
            get() = activeActivities > 0
            set(value) {}

        // Статическая ссылка на текущую Activity
        var currentActivity: AppActivity? = null

        // URI файла, ожидающего импорта
        val pendingFileUri = mutableStateOf<Uri?>(null)
        val pendingProfileLink = mutableStateOf<String?>(null)
        val pendingMissingAppsMessage = mutableStateOf<String?>(null)
        /** Ссылка пришла с NFC-метки: перед добавлением спросить. */
        val pendingLinkFromTag = mutableStateOf(false)
        /** Оформление от друга: mrttlook:// или файл. */
        val pendingLook = mutableStateOf<Uri?>(null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            AppShortcuts.ACTION_START_TUNNEL, AppShortcuts.ACTION_STOP_TUNNEL -> {
                val start = intent.action == AppShortcuts.ACTION_START_TUNNEL
                val label = if (start) R.string.shortcut_start_long else R.string.shortcut_stop_long
                android.app.AlertDialog.Builder(this)
                    .setMessage(label)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        if (start) startTunnelFromShortcut() else TunnelControl.stop(applicationContext)
                    }.show()
            }
            Intent.ACTION_VIEW, NfcAdapter.ACTION_NDEF_DISCOVERED -> {
                val uri = intent.data ?: return
                when (uri.scheme?.lowercase()) {
                    "mrtt", "mrttsub" -> {
                        pendingLinkFromTag.value = intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
                        pendingProfileLink.value = uri.toString()
                    }
                    "mrttlook" -> pendingLook.value = uri
                    else -> if (intent.action == Intent.ACTION_VIEW) {
                        // Файл с оформлением — архив, конфиг — текст.
                        if (LookShare.looksLikeFile(applicationContext, uri)) pendingLook.value = uri else pendingFileUri.value = uri
                    }
                }
            }
        }
    }

    private fun startTunnelFromShortcut() {
        if (TunnelManager.running.value || TunnelManager.isConnecting.value) return
        val appContext = applicationContext
        TunnelManager.scope.launch {
            val missing = withContext(Dispatchers.IO) { AppRouting.missingTunnelAppsError(appContext) }
            withContext(Dispatchers.Main) {
                if (TunnelManager.running.value || TunnelManager.isConnecting.value) return@withContext
                if (missing != null) {
                    if (!isFinishing && !isDestroyed) {
                        pendingMissingAppsMessage.value = missing
                    } else {
                        Toast.makeText(this@AppActivity, missing, Toast.LENGTH_LONG).show()
                    }
                } else if (!isFinishing && !isDestroyed) {
                    prepareVpnThen { TunnelControl.startFromSavedSettings(appContext) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        activeActivities++
        currentActivity = this
        ManlCaptchaWebViewManager.checkAndShowPendingCaptcha(this)
        VkAuthWebViewManager.checkAndShowPendingAuth(this)
        ProfileServerSync.startForegroundSync(applicationContext)
    }

    override fun onStop() {
        ProfileServerSync.stopForegroundSync()
        super.onStop()
        activeActivities--
        if (currentActivity == this) {
            currentActivity = null
        }
        // Праздничный значок меняется, только когда MRTT ушёл с экрана.
        if (activeActivities == 0) {
            val app = applicationContext
            TunnelManager.scope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(1_500)
                LookReceiver.applyIcon(app)
                LookReceiver.schedule(app)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        checkAndRequestNotifications()

        handleIncomingIntent(intent)

        setContent {
            val settingsStore = remember { SettingsStore(this) }
            val themeMode by settingsStore.themeMode.collectAsStateWithLifecycle(initialValue = "system")
            val isDynamicColor by settingsStore.isDynamicColor.collectAsStateWithLifecycle(initialValue = false)
            val themePalette by settingsStore.themePalette.collectAsStateWithLifecycle(initialValue = "mrtt")
            val scope = rememberCoroutineScope()

            MRTTTheme(themeMode = themeMode, dynamicColor = isDynamicColor, themePalette = themePalette) {
                MainScreen(
                    settingsStore = settingsStore,
                    themeMode = themeMode,
                    onThemeChange = { mode ->
                        scope.launch {
                            settingsStore.saveThemeMode(mode)
                        }
                    },
                )
            }
        }
    }

    private fun checkAndRequestNotifications() {
        NotificationHelper.ensureTunnelChannel(this)
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                checkAndRequestBattery()
            }
        } else {
            checkAndRequestBattery()
        }
    }

    fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun openNotificationSettings() {
        NotificationHelper.openAppNotificationSettings(this)
    }

    private fun checkAndRequestBattery() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        // Спрашиваем один раз: MIUI/HyperOS открывают страницу батареи и продолжают
        // отвечать false даже при «Нет ограничений», и каждый вход через ярлык или
        // уведомление снова кидал в настройки.
        val prefs = getSharedPreferences("mrtt_prompts", MODE_PRIVATE)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("battery_asked", false)) {
            prefs.edit().putBoolean("battery_asked", true).apply()
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                batteryLauncher.launch(intent)
            } catch (_: Exception) {
                // Не удалось показать диалог — пропускаем.
            }
        }
    }
}

// ═══ Навигация ═══

private data class NavItem(
    val id: Int,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

private val navItems = listOf(
    NavItem(0, "Подкл.", Icons.Filled.PowerSettingsNew, Icons.Outlined.PowerSettingsNew),
    NavItem(2, "Профили", Icons.Filled.Person, Icons.Outlined.Person),
    NavItem(5, "Транспорт", Icons.Filled.VpnKey, Icons.Outlined.VpnKey),
    NavItem(1, "Серверы", Icons.Filled.Cloud, Icons.Outlined.Cloud),
    NavItem(4, "Логи", Icons.Filled.Terminal, Icons.Outlined.Terminal),
    NavItem(3, "Маршрут", Icons.Filled.FilterList, Icons.Outlined.FilterList),
    NavItem(6, "AdBlock", Icons.Filled.Block, Icons.Outlined.Block),
    NavItem(7, "AI", Icons.Filled.AutoAwesome, Icons.Outlined.AutoAwesome),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    settingsStore: SettingsStore,
    themeMode: String = "system",
    onThemeChange: (String) -> Unit = {},
) {
    val unreadErrors by TunnelManager.unreadErrorCount.collectAsStateWithLifecycle()
    val tunnelRunning by TunnelManager.running.collectAsStateWithLifecycle()
    val openAppSettingsRequest by TunnelManager.openAppSettingsRequest.collectAsStateWithLifecycle()
    val view = LocalView.current
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var showQuickSettings by rememberSaveable { mutableStateOf(false) }
    var handledSettingsRequest by rememberSaveable { mutableLongStateOf(0L) }
    val tabStateHolder = rememberSaveableStateHolder()
    val transportState by settingsStore.transportScreenState.collectAsStateWithLifecycle<SettingsStore.TransportScreenState?>(null)
    val vkTeamsCreds by settingsStore.vkTeamsCreds.collectAsStateWithLifecycle(initialValue = true)
    val serversStore = remember(context) { ServersStore(context) }
    val servers by serversStore.servers.collectAsStateWithLifecycle<List<ManagedServer>?>(null)
    val profilesStore = remember(context) { ProfilesStore(context) }
    val profileList by remember(profilesStore, settingsStore) {
        combine(
            profilesStore.profiles,
            profilesStore.groups,
            profilesStore.subscriptions,
            settingsStore.currentProfileId,
            profilesStore.boundProvidersByProfile,
        ) { profiles, groups, subscriptions, active, boundProviders ->
            ProfileListState(profiles, groups, subscriptions, active, boundProviders)
        }
    }.collectAsStateWithLifecycle<ProfileListState?>(null)
    val hideProfileAddress by settingsStore.hideProfileAddress.collectAsStateWithLifecycle(initialValue = true)
    LaunchedEffect(serversStore) { serversStore.migrateLegacyServerIfNeeded() }
    // Синхронизация состояния AdBlock и автообновление списков (только если фильтр включён).
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val adBlock = AdBlock(context.filesDir)
                if (!adBlock.syncAndCheckEnabled()) {
                    AdBlockVpnService.stop(context)
                } else {
                    if (!adBlock.autoUpdateIfStale()) adBlock.completeDownloads()
                }
            }
        }
    }
    val currentTransport = transportState
    val transportDetails = if (currentTransport != null) {
        val (profileId, endpoint) = currentTransport
        rememberTransportDetails(profileId, endpoint)
    } else null
    val updateCheckIntervalHours by settingsStore.updateCheckIntervalHours.collectAsStateWithLifecycle(
        initialValue = DEFAULT_UPDATE_CHECK_INTERVAL_HOURS
    )
    val includeBetaUpdates by settingsStore.includeBetaUpdates.collectAsStateWithLifecycle(initialValue = false)
    val interfaceRole by settingsStore.interfaceRole.collectAsStateWithLifecycle(initialValue = "admin")
    val isAdminInterface = interfaceRole == "admin"
    val autoSwitchToLogs by settingsStore.autoSwitchToLogs.collectAsStateWithLifecycle<Boolean?>(initialValue = null)
    var pendingSwitchToLogs by remember { mutableStateOf(false) }
    val activeNavItems = remember(isAdminInterface) {
        navItems.filter { isAdminInterface || it.id != 1 }
    }
    var pendingRelease by remember { mutableStateOf<AppReleaseInfo?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    var missingAppsMessage by remember { mutableStateOf<String?>(null) }
    var openAppsRequest by rememberSaveable { mutableLongStateOf(0L) }
    // Два снимка для стеклянного меню: фон и содержимое. Движущийся праздник в них не входит.
    val wallBackdrop = rememberLayerLiquidBackdrop()
    val contentBackdrop = rememberLayerLiquidBackdrop()
    val appBackdrop = rememberCombinedLiquidBackdrop(wallBackdrop, contentBackdrop)
    val currentVersion = remember { "v${BuildConfig.VERSION_NAME.removePrefix("v")}" }
    val layout = rememberAppWindowLayout()
    val fold = rememberWindowFold()
    // Меню отступает только от системной полоски: клавиатура его не поднимает, а прячет.
    val ime = WindowInsets.ime
    val systemBottom = with(density) { WindowInsets.systemBars.union(WindowInsets.displayCutout).getBottom(density).toDp() }
    val navReservePx = with(density) { (systemBottom + if (layout.rail || layout.tiny) 8.dp else 86.dp).toPx() }
    val keyboardOpen by remember(ime, density) { derivedStateOf { ime.getBottom(density) > 0 } }
    val navOverlayReserve by remember(ime, density, navReservePx) {
        derivedStateOf { with(density) { (navReservePx - ime.getBottom(density)).coerceAtLeast(0f).toDp() } }
    }
    val connecting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val savedLook by remember(context) { LookStore.flow(context) }.collectAsStateWithLifecycle()
    val today = rememberLocalTime().toLocalDate()
    val look = savedLook ?: LookSettings()
    val holiday = look.holidayOn(today)
    val lookPicture = rememberLookPicture(look)
    val activeProfile = profileList?.let { list -> list.profiles.firstOrNull { it.id == list.active } }
    // Страны для флагов: вход узнаём по адресу, выход каскада — после подключения.
    LaunchedEffect(profileList?.profiles?.map { it.id to it.peer }) {
        profileList?.profiles?.let { ProfileCountries.refresh(context, it) }
    }
    LaunchedEffect(tunnelRunning, activeProfile?.id) {
        val id = activeProfile?.id
        if (tunnelRunning && id != null) {
            kotlinx.coroutines.delay(5_000)
            ProfileCountries.refreshExit(context, id)
        }
    }
    LaunchedEffect(today) { LookReceiver.refresh(context) }
    var receivedLook by remember { mutableStateOf<SharedLook?>(null) }
    val pendingLook = AppActivity.pendingLook.value
    LaunchedEffect(pendingLook) {
        val uri = pendingLook ?: return@LaunchedEffect
        AppActivity.pendingLook.value = null
        val base = LookStore.get(context)
        receivedLook = withContext(Dispatchers.IO) {
            runCatching {
                if (uri.scheme.equals("mrttlook", true)) LookShare.parseLink(uri.toString(), base) else LookShare.parseFile(context, uri, base)
            }.getOrNull()
        }
        if (receivedLook == null) Toast.makeText(context, "Оформление не открылось: файл или ссылка повреждены", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == 4) TunnelManager.clearUnreadErrors()
    }

    LaunchedEffect(pendingSwitchToLogs, autoSwitchToLogs) {
        val openLogs = autoSwitchToLogs ?: return@LaunchedEffect
        if (pendingSwitchToLogs) {
            pendingSwitchToLogs = false
            if (openLogs) selectedTab = 4
        }
    }

    LaunchedEffect(activeNavItems, selectedTab) {
        if (activeNavItems.none { it.id == selectedTab }) {
            selectedTab = activeNavItems.firstOrNull()?.id ?: 0
        }
    }

    LaunchedEffect(openAppSettingsRequest) {
        if (openAppSettingsRequest > handledSettingsRequest) {
            handledSettingsRequest = openAppSettingsRequest
            showQuickSettings = true
        }
    }

    val pendingFileUri = AppActivity.pendingFileUri.value
    val pendingMissingApps = AppActivity.pendingMissingAppsMessage.value
    LaunchedEffect(pendingMissingApps) {
        if (pendingMissingApps != null) {
            missingAppsMessage = pendingMissingApps
            AppActivity.pendingMissingAppsMessage.value = null
        }
    }
    val pendingProfileLink = AppActivity.pendingProfileLink.value
    LaunchedEffect(pendingFileUri, pendingProfileLink) {
        if (pendingFileUri != null || pendingProfileLink != null) {
            selectedTab = 2
        }
    }

    var pendingQrText by remember { mutableStateOf<String?>(null) }
    val scanQr = rememberQrScanner { contents ->
        if (contents.trim().startsWith(LookShare.SCHEME, true)) {
            AppActivity.pendingLook.value = Uri.parse(contents.trim())
        } else {
            pendingQrText = contents
            selectedTab = 2
        }
    }

    LaunchedEffect(context.applicationContext) {
        val databases = GeoDatabases(context)
        if (!databases.defaultsInstalled()) {
            DownloadTasks.start(DownloadTasks.GEO, "Геобазы") { progress ->
                databases.installMissingDefaults(progress)
                databases.removeLegacy()
                null
            }
        } else if (databases.hasLegacy) {
            runCatching { databases.removeLegacy() }
        }
    }

    // Правки владельца в подписке (провайдер, балансировщик, ссылки) подтягиваются
    // при возврате в приложение — без ручного обновления и перезапуска.
    val resumeRefreshScope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeRefreshScope.launch {
                    runCatching { ProfilesStore(context).refreshSubscriptionsOnResume() }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Автообновление использует текущий сетевой путь MRTT.
    LaunchedEffect(Unit) {
        val intervalHours = settingsStore.subscriptionAutoRefreshHours.first()
        if (intervalHours == SettingsStore.SUB_AUTO_REFRESH_NEVER) return@LaunchedEffect

        val profilesStore = ProfilesStore(context)
        val result = runCatching {
            profilesStore.autoRefreshSubscriptionsIfDue(intervalHours)
        }.getOrElse {
            Log.w("MRTT", "Subscription auto-refresh failed: ${it.message}")
            null
        } ?: return@LaunchedEffect

        if (result.refreshedOk == 0 && result.failed == 0) return@LaunchedEffect

        Log.i(
            "MRTT",
            "Subscription auto-refresh: ok=${result.refreshedOk} fail=${result.failed} skipped=${result.skippedFresh}"
        )
        when {
            result.failed > 0 && result.refreshedOk == 0 -> {
                Toast.makeText(
                    context,
                    "Не удалось обновить подписки",
                    Toast.LENGTH_SHORT
                ).show()
            }
            result.failed > 0 -> {
                Toast.makeText(
                    context,
                    "Подписки: обновлено ${result.refreshedOk}, ошибок ${result.failed}",
                    Toast.LENGTH_SHORT
                ).show()
            }
            result.refreshedOk > 0 -> {
                Toast.makeText(
                    context,
                    "Подписки обновлены (${result.refreshedOk})",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val cachedVersion by settingsStore.updateLatestVersion.collectAsStateWithLifecycle(initialValue = "")
    val skippedUpdate by settingsStore.updateSkipVersion.collectAsStateWithLifecycle(initialValue = "")
    val updateAvailable = cachedVersion.isNotBlank() && cachedVersion != skippedUpdate &&
        isNewerVersion(installedReleaseTag, cachedVersion, includeBetaUpdates)
    LaunchedEffect(lifecycle, updateCheckIntervalHours, includeBetaUpdates) {
        if (BuildConfig.DEBUG || updateCheckIntervalHours == UPDATE_CHECK_NEVER) return@LaunchedEffect
        val cooldown = updateIntervalHoursToMillis(updateCheckIntervalHours) ?: 12L * 60L * 60L * 1000L
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val now = System.currentTimeMillis()
            if (checkingUpdate || now - settingsStore.updateLastCheckAt.first() in 0 until cooldown) {
                return@repeatOnLifecycle
            }
            settingsStore.saveUpdateState(now, settingsStore.updateLatestVersion.first(), "")
            val release = fetchLatestReleaseInfo(installedReleaseTag, includeBetaUpdates)
            settingsStore.saveUpdateState(
                now, release?.versionTag ?: settingsStore.updateLatestVersion.first(),
                if (release == null) "Не удалось проверить" else "",
            )
        }
    }

    // На крошечном экране есть место только для кнопки.
    val tab = if (layout.tiny) 0 else selectedTab
    // Рядом с другой вкладкой: состояние подключения. У профилей это и есть открытый конфиг.
    val companion = tab != 0 &&
        (fold != null || layout.threePanes || (layout.twoPanes && tab == 2))
    val cutoutStart = with(density) {
        WindowInsets.safeDrawing.getLeft(density, androidx.compose.ui.platform.LocalLayoutDirection.current).toDp()
    }
    val railSpace = if (layout.rail) cutoutStart + AppWindowLayout.RAIL_WIDTH else 0.dp
    val home: @Composable (Boolean) -> Unit = { aside ->
        ConnectionHome(
            settingsStore = settingsStore,
            openProfiles = { selectedTab = 2 },
            onMissingApps = { missingAppsMessage = it },
            onConnectRequested = { if (!aside) pendingSwitchToLogs = true },
            look = look,
            holiday = holiday,
            bottomReserve = if (aside) navOverlayReserve else 0.dp,
        )
    }
    val tabBody: @Composable () -> Unit = {
        // Прокручиваемые списки просвечивают сквозь стеклянную панель навигации;
        // экраны с закреплёнными нижними элементами сохраняют фиксированный нижний отступ.
        val bleedBehindNavBar = tab == 2 || tab == 5 || tab == 6 || tab == 7
        Box(Modifier.fillMaxSize().padding(bottom = if (bleedBehindNavBar) 0.dp else navOverlayReserve)) {
            tabStateHolder.SaveableStateProvider(tab) {
                ReadableWidth(if (tab == 0 || (tab == 1 && layout.twoPanes)) 1600.dp else AppWindowLayout.MAX_CONTENT) {
                when (tab) {
                    0 -> ConnectionHome(
                        settingsStore = settingsStore,
                        openProfiles = { selectedTab = 2 },
                        onMissingApps = { missingAppsMessage = it },
                        onConnectRequested = { pendingSwitchToLogs = true },
                        look = look,
                        holiday = holiday,
                    )
                    5 -> if (currentTransport != null && transportDetails != null) {
                        SettingsTab(settingsStore, currentTransport, transportDetails, vkTeamsCreds)
                    }
                    1 -> ServersTab(serversStore, servers)
                    2 -> MrttProfiles(
                        state = profileList,
                        store = profilesStore,
                        hideAddress = hideProfileAddress,
                        scanQr = scanQr,
                        file = AppActivity.pendingFileUri.value,
                        onFileHandled = { AppActivity.pendingFileUri.value = null },
                        requestImport = false,
                        onImportHandled = {},
                        link = pendingProfileLink ?: pendingQrText,
                        confirmLink = pendingProfileLink != null && AppActivity.pendingLinkFromTag.value,
                        onLinkHandled = {
                            if (pendingProfileLink != null) {
                                AppActivity.pendingProfileLink.value = null
                                AppActivity.pendingLinkFromTag.value = false
                            }
                            else pendingQrText = null
                        },
                    )
                    3 -> ExceptionsTab(openAppsRequest = openAppsRequest)
                    4 -> LogsTab()
                    6 -> AdBlockTab()
                    7 -> AiTab()
                }
                }
            }
        }
    }

    // При раскрытии телефона вкладка переезжает в другую колонку вместе с набранным текстом и местом в списке.
    val currentBody by rememberUpdatedState(tabBody)
    val tabContent = remember { movableContentOf { currentBody() } }

    Box(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.matchParentSize().layerLiquidBackdrop(wallBackdrop)) {
            LookBackdrop(Modifier.matchParentSize(), look, holiday, lookPicture, showPlanet = tab == 0 || companion, profile = activeProfile,
                drawHoliday = false)
        }
        HolidayBackdrop(Modifier.matchParentSize(), look, holiday)
        Box(modifier = Modifier.matchParentSize().layerLiquidBackdrop(contentBackdrop)) {
            Scaffold(
                modifier = Modifier.padding(start = railSpace)
                    .then(if (layout.rail) Modifier.consumeWindowInsets(WindowInsets.safeDrawing.only(WindowInsetsSides.Start)) else Modifier),
                contentWindowInsets = WindowInsets.safeDrawing.only(if (layout.tiny) WindowInsetsSides.Horizontal + WindowInsetsSides.Top else WindowInsetsSides.Horizontal),
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onBackground,
                topBar = {
                    // На низком экране с клавиатурой важнее поле ввода и последние строки.
                    if (!layout.tiny && !(keyboardOpen && layout.short)) {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(start = 20.dp, end = 12.dp, top = if (layout.short) 2.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("MRTT", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
                        Text("$currentVersion · сборка ${BuildConfig.BUILD_NUMBER}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DeploymentStatusButton()
                    IconButton(modifier = Modifier.size(48.dp), enabled = !checkingUpdate, onClick = {
                        checkingUpdate = true
                        scope.launch {
                            try {
                                val release = checkPublishedMRTTRelease(includeBetaUpdates)
                                val cached = settingsStore.updateLatestVersion.first()
                                settingsStore.saveUpdateState(System.currentTimeMillis(), release?.versionTag ?: cached,
                                    if (release == null) "Не удалось проверить" else "")
                                if (release != null && isNewerVersion(installedReleaseTag, release.versionTag, includeBetaUpdates)) {
                                    pendingRelease = release
                                } else {
                                    val message = if (release == null) "Не удалось проверить обновления" else "Обновлений нет"
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                }
                            } finally { checkingUpdate = false }
                        }
                    }) {
                        Box {
                            Icon(Icons.Filled.Refresh, contentDescription = "Проверить обновления",
                                tint = MaterialTheme.colorScheme.onSurface)
                            if (updateAvailable) Badge(
                                Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-3).dp),
                                containerColor = Color.White,
                            )
                        }
                    }
                    IconButton(modifier = Modifier.size(48.dp), onClick = { showQuickSettings = true }) {
                        Icon(Icons.Filled.Settings, contentDescription = "Настройки", tint = MaterialTheme.colorScheme.onSurface)
                    }
                }
                    }
                },
            ) { padding ->
                CompositionLocalProvider(LocalNavBarBottomReserve provides navOverlayReserve) {
                    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                        val aside: @Composable () -> Unit = {
                            CompositionLocalProvider(LocalWindowFold provides null) { home(true) }
                        }
                        when {
                            companion && fold != null -> FoldSplit(fold, first = aside, second = tabContent, hideFirst = keyboardOpen && !fold.vertical)
                            companion -> Row(Modifier.fillMaxSize()) {
                                Box(Modifier.weight(1f)) { tabContent() }
                                Box(Modifier.width(if (layout.threePanes) 380.dp else 340.dp)) { aside() }
                            }
                            else -> CompositionLocalProvider(LocalWindowFold provides fold) { tabContent() }
                        }
                    }
                }
            }
        }

        fun openTab(tabId: Int) {
            if (selectedTab == tabId) return
            // Клавиатуру убираем в момент переключения: иначе она закрывается уже на новой
            // вкладке, отступы пересчитываются и содержимое подпрыгивает.
            focusManager.clearFocus()
            view.clearFocus()
            selectedTab = tabId
            if (tabId == 4) TunnelManager.clearUnreadErrors()
        }
        if (layout.rail) NavigationSideRail(
            activeNavItems.map { item ->
                RailItem(item.label, item.unselectedIcon, item.selectedIcon, item.id == selectedTab,
                    if (item.id == 4) unreadErrors else 0) { openTab(item.id) }
            },
            backdrop = appBackdrop,
            onHover = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) },
            modifier = Modifier.align(Alignment.CenterStart)
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)),
        )
        if (!layout.rail && !layout.tiny && !keyboardOpen) ProxyNavigationBar(
            navItems = activeNavItems,
            selectedTab = selectedTab,
            unreadErrors = unreadErrors,
            tunnelRunning = tunnelRunning,
            backdrop = appBackdrop,
            onTabHovered = {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            },
            onTabSelected = { visualIndex ->
                openTab(activeNavItems.getOrNull(visualIndex)?.id ?: return@ProxyNavigationBar)
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        MissingAppsGlassOverlay(
            message = missingAppsMessage,
            backdrop = appBackdrop,
            onSelectApps = {
                missingAppsMessage = null
                openAppsRequest += 1L
                selectedTab = 3
            },
            onDismiss = { missingAppsMessage = null },
        )
    }

    if (showQuickSettings) MrttQuickSettings(settingsStore, themeMode, onThemeChange, onHoliday = {
        showQuickSettings = false
        selectedTab = 0
    }) { showQuickSettings = false }
    receivedLook?.let { ReceivedLookDialog(it, settingsStore) { receivedLook = null } }
    if (holiday != null && savedLook?.holidayIcon == null && tab == 0 && !layout.tiny &&
        !showQuickSettings && receivedLook == null && !connecting) {
        HolidayIconQuestion(holiday) { answer -> LookStore.update(context) { it.copy(holidayIcon = answer) } }
    }
    SshHostConfirmation()

    pendingRelease?.let { release ->
        AppUpdateDialog(
            release = release,
            onClose = { pendingRelease = null },
            onPostpone = {
                pendingRelease = null
                Toast.makeText(context, "Обновление отложено на 24 часа.", Toast.LENGTH_SHORT).show()
                scope.launch {
                    val now = System.currentTimeMillis()
                    settingsStore.saveUpdatePostpone(
                        version = release.versionTag,
                        until = now + 24L * 60L * 60L * 1000L
                    )
                }
            },
            onSkip = {
                pendingRelease = null
                scope.launch { settingsStore.saveUpdateSkip(release.versionTag) }
            },
            onUpdate = {
                pendingRelease = null
                scope.launch {
                    openReleaseUrl(context, release.releaseUrl)
                }
            }
        )
    }

}

@Composable
private fun ProxyNavigationBar(
    navItems: List<NavItem>,
    selectedTab: Int,
    unreadErrors: Int,
    tunnelRunning: Boolean,
    backdrop: LiquidBackdrop,
    onTabHovered: () -> Unit,
    onTabSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (navItems.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val selectedIndex = navItems.indexOfFirst { it.id == selectedTab }.coerceAtLeast(0)
    val textMeasurer = rememberTextMeasurer()
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        val cell = ((maxWidth - 8.dp) / navItems.size).coerceAtLeast(1.dp)
        val labelStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        val density = LocalDensity.current
        val fontSizes = remember(navItems, labelStyle, cell, density, textMeasurer) {
            val available = with(density) { (cell - 6.dp).toPx() }.coerceAtLeast(1f)
            navItems.associate { item ->
                val width = textMeasurer.measure(item.label, labelStyle, softWrap = false, maxLines = 1).size.width
                item.id to (10f * (available / width.coerceAtLeast(1)).coerceAtMost(1f)).sp
            }
        }
        LiquidFloatingBottomBar(
            selectedIndex = selectedIndex,
            tabsCount = navItems.size,
            backdrop = backdrop,
            onSelected = onTabSelected,
            onHoverTabChanged = { onTabHovered() },
        ) { activateTab ->
            val active = LocalLiquidTabActive.current
            val iconColor = LocalContentColor.current
            navItems.forEachIndexed { index, item ->
                val selected = item.id == selectedTab
                LiquidFloatingBottomBarItem(
                    selected = selected,
                    onClick = { activateTab(index) },
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Icon(
                            imageVector = if (active) item.selectedIcon else item.unselectedIcon,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                            tint = iconColor,
                        )
                        if (item.id == 4 && unreadErrors > 0) {
                            Badge(
                                containerColor = if (tunnelRunning) colors.primary else MRTTColors.warning,
                                contentColor = colors.onPrimary,
                                modifier = Modifier.offset(x = 5.dp, y = (-5).dp),
                            ) {
                                Text(if (unreadErrors > 99) "99+" else "$unreadErrors")
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = item.label,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = fontSizes.getValue(item.id),
                        ),
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        color = iconColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun openReleaseUrl(context: Context, url: String) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        Toast.makeText(context, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
    }
}
