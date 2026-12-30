package com.mrtt.client

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.ui.draw.blur
import androidx.compose.ui.semantics.clearAndSetSemantics

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.font.FontWeight
import com.mrtt.client.MRTTColors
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
import com.mrtt.client.ui.ConnectionAdBlockCard
import com.mrtt.client.ui.ProviderIcons
import com.mrtt.client.ui.formatBoundProviders
import com.mrtt.client.ui.FoldSplit
import com.mrtt.client.ui.LocalWindowFold
import com.mrtt.client.ui.ProfileFlag
import com.mrtt.client.ui.rememberAppWindowLayout

/** Последнее известное состояние главного экрана: чтобы после переключения вкладок всё стояло на месте. */
internal object HomeCache {
    var peer: String? = null
    var hideAddress: Boolean = true
    var profileId: String? = null
    var profiles: List<ConnectionProfile>? = null
}

@Composable
internal fun ConnectionHome(
    settingsStore: SettingsStore,
    openProfiles: () -> Unit,
    onMissingApps: (String) -> Unit,
    onConnectRequested: () -> Unit,
    look: LookSettings,
    holiday: Holiday?,
    bottomReserve: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var checkingStart by remember { mutableStateOf(false) }
    // Вкладки уничтожают содержимое при переключении, и данные приходили заново с пустого
    // места — из-за этого карточки и подписи «подпрыгивали». Держим последнее известное.
    val peer by settingsStore.peer.collectAsStateWithLifecycle(initialValue = HomeCache.peer)
    val hideAddress by settingsStore.hideProfileAddress.collectAsStateWithLifecycle(initialValue = HomeCache.hideAddress)
    val loadedProfileId by settingsStore.currentProfileId.collectAsStateWithLifecycle<String?>(initialValue = HomeCache.profileId)
    val profilesStore = remember(context) { ProfilesStore(context) }
    val profiles by profilesStore.profiles.collectAsStateWithLifecycle<List<ConnectionProfile>?>(initialValue = HomeCache.profiles)
    LaunchedEffect(peer, hideAddress, loadedProfileId, profiles) {
        peer?.let { HomeCache.peer = it }
        HomeCache.hideAddress = hideAddress
        loadedProfileId?.let { HomeCache.profileId = it }
        profiles?.let { HomeCache.profiles = it }
    }
    val boundByProfile by profilesStore.boundProvidersByProfile.collectAsStateWithLifecycle(initialValue = emptyMap())
    val profile = profiles?.firstOrNull { it.id == loadedProfileId }
    val activeBound = profile?.let { boundByProfile[it.id] }.orEmpty()
    val running by TunnelManager.running.collectAsStateWithLifecycle()
    val starting by TunnelManager.isConnecting.collectAsStateWithLifecycle()
    val reconnecting by TunnelManager.isReconnecting.collectAsStateWithLifecycle()
    val stats by TunnelManager.stats.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val busy = starting || reconnecting
    val action = when {
        running || busy -> "Отключить"
        else -> "Подключить"
    }

    val onOrb: () -> Unit = {
            when {
                running || busy -> TunnelControl.stop(context)
                checkingStart -> Unit
                profile == null || peer.isNullOrBlank() ->
                    android.widget.Toast.makeText(context, "Сначала выберите профиль", android.widget.Toast.LENGTH_SHORT).show()
                else -> {
                    checkingStart = true
                    scope.launch {
                        val missing = try {
                            withContext(Dispatchers.IO) {
                                AppRouting.missingTunnelAppsError(context.applicationContext)
                            }
                        } finally {
                            checkingStart = false
                        }
                        if (missing != null) {
                            view.performHapticFeedback(
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.REJECT
                                else HapticFeedbackConstants.CLOCK_TICK
                            )
                            onMissingApps(missing)
                        } else {
                            AppActivity.currentActivity?.prepareVpnThen {
                                onConnectRequested()
                                TunnelControl.startFromSavedSettings(context)
                            }
                        }
                    }
                }
            }
    }
    DisposableEffect(Unit) { onDispose { LookStage.button.value = null } }
    val orb: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { size ->
        ConnectionOrb(running, busy, action, Modifier.size(size).onGloballyPositioned {
            // Не boundsInRoot: при прокрутке планета не должна сжиматься вместе с видимой частью.
            LookStage.button.value = Rect(it.positionInRoot(), it.size.toSize())
        }, look, holiday, onOrb)
    }
    val statusBlock: @Composable (Boolean) -> Unit = { full ->
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            when {
                busy && stats.startsWith("VK:") -> stats
                reconnecting -> "Переподключение"
                starting -> "Подключение"
                running -> "Подключено"
                else -> "Отключено"
            },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = if (running || busy) colors.primary else colors.onSurfaceVariant,
        )
        if (full) ConnectionUptime()
        if (full && running) TrafficRates()
        if (full && (running || busy)) {
            val workers by TunnelManager.activeWorkers.collectAsStateWithLifecycle()
            val wanted by TunnelManager.targetWorkers.collectAsStateWithLifecycle()
            Text(if (wanted > 0) "Воркеры: $workers из $wanted" else "Активных воркеров: $workers", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        }
    }
    val profileCard: @Composable (Modifier) -> Unit = { modifier ->
        val profileShape = RoundedCornerShape(24.dp)
        val loadingProfile = loadedProfileId == null || profiles == null
        Surface(onClick = openProfiles, modifier = modifier.fillMaxWidth().mrttGlass(profileShape),
            shape = profileShape, color = Color.Transparent, contentColor = colors.onSurface) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    profile?.let { ProfileFlag(it) }
                    if (activeBound.isNotEmpty()) {
                        ProviderIcons(activeBound, size = 16.dp)
                    }
                    Text(
                        profile?.name ?: if (loadingProfile) "" else "Профиль не выбран",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Text(if (hideAddress && profile != null && android.os.Build.VERSION.SDK_INT < 31) "••••••••"
                    else profile?.peer ?: if (loadingProfile) "" else "Нажмите, чтобы выбрать", style = MaterialTheme.typography.bodyMedium,
                    modifier = if (hideAddress && profile != null) Modifier.blur(7.dp).clearAndSetSemantics {} else Modifier,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    val fold = LocalWindowFold.current
    val screen = rememberAppWindowLayout()
    // Поворот шара: жест на всём главном экране, кнопка и карточки нажимаются как раньше.
    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = bottomReserve).globeSpin()) {
        val height = maxHeight
        val width = maxWidth
        when {
            // Внешний экранчик раскладушки: только кнопка, сервис, флаг и скорость.
            screen.tiny -> Column(Modifier.fillMaxSize().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { orb(minOf(200.dp, width - 16.dp, height - 76.dp).coerceAtLeast(72.dp)) }
                if (running) TrafficRates() else statusBlock(false)
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    profile?.let { ProfileFlag(it) }
                    if (activeBound.isNotEmpty()) ProviderIcons(activeBound, size = 16.dp)
                }
            }
            // Полусогнутый телефон: сгиб остаётся пустым.
            fold != null && height > 300.dp -> FoldSplit(fold, first = {
                if (fold.vertical) BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    orb(minOf(280.dp, maxWidth - 24.dp, maxHeight - 16.dp).coerceAtLeast(92.dp))
                } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
                    statusBlock(true)
                    ConnectionAdBlockCard(Modifier)
                    profileCard(Modifier)
                }
            }, second = {
                if (fold.vertical) HomeInfo(statusBlock, profileCard)
                else BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    orb(minOf(260.dp, maxWidth - 24.dp, maxHeight - 16.dp).coerceAtLeast(92.dp))
                }
            })
            // Горизонтально: кнопка слева, остальное справа.
            width > height && width >= 480.dp -> Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                    orb(minOf(340.dp, width / 2 - 24.dp, height - 12.dp).coerceAtLeast(92.dp))
                }
                Box(Modifier.weight(1f).fillMaxHeight()) { HomeInfo(statusBlock, profileCard) }
            }
            else -> Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val biggest = if (width >= 600.dp) 340.dp else 260.dp
                    val orbSize = minOf(biggest, maxWidth, (maxHeight - if (running) 140.dp else 55.dp).coerceAtLeast(92.dp))
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        orb(orbSize)
                        statusBlock(true)
                    }
                }
                // На широком экране карточки стоят рядом.
                if (width >= 560.dp) Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    ConnectionAdBlockCard(Modifier.weight(1f))
                    profileCard(Modifier.weight(1f))
                } else {
                    ConnectionAdBlockCard(Modifier.padding(bottom = 8.dp))
                    profileCard(Modifier)
                }
            }
        }
    }
}

@Composable
private fun HomeInfo(status: @Composable (Boolean) -> Unit, profileCard: @Composable (Modifier) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
        status(true)
        ConnectionAdBlockCard(Modifier)
        profileCard(Modifier)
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

private fun formatLiveSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "0 КБ/с"
    if (bytesPerSec < 1024L) return "< 1 КБ/с"
    val kb = bytesPerSec / 1024.0
    if (kb < 1024.0) return String.format(Locale.getDefault(), "%.0f КБ/с", kb)
    val mb = kb / 1024.0
    return String.format(Locale.getDefault(), "%.2f МБ/с", mb)
}

/** Живая скорость под кнопкой включения туннеля (обновление раз в секунду). */
@Composable
private fun TrafficRates() {
    val samples by TunnelManager.trafficRates.collectAsStateWithLifecycle()
    val (download, upload) = samples.lastOrNull() ?: (0L to 0L)
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "↓ ${formatLiveSpeed(download)}",
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = if (download > 0L) MRTTColors.connected else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )
        Text(
            "↑ ${formatLiveSpeed(upload)}",
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = if (upload > 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )
    }
}
