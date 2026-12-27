package com.mrtt.client.ui

import android.os.Message
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.jcraft.jsch.JSchException
import com.mrtt.client.ManagedServer
import com.mrtt.client.SettingsStore
import com.mrtt.client.TunnelManager
import com.mrtt.client.createAuthWebView
import com.mrtt.client.createIsolatedAuthWebView
import com.mrtt.client.destroyIsolatedAuthProfile
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** Сколько ждать, пока страница покажет номер человека, и сколько — ответа на проверку входа. */
private const val WB_FIND_MS = 25_000L
private const val WB_CHECK_MS = 14_000L

/** Вход в аккаунт WB Chat на его же странице и привязка этого аккаунта к серверу. */
@Composable
internal fun WbOwnerDialog(
    server: ManagedServer,
    existingId: String? = null,
    existingAccounts: Map<String, String> = emptyMap(),
    existingLabels: Map<String, String> = emptyMap(),
    onSaved: () -> Unit = {},
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val background = MaterialTheme.colorScheme.background.toArgb()
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val supported = remember { WbAuthBridge.supported() }
    val hasSecond = existingAccounts.any { it.value == "wb" && it.key != existingId }
    var label by remember(existingId) {
        mutableStateOf(
            if (existingId != null) displayAccountName(existingId, existingLabels)
            else suggestNextAccountLabel("wb", existingAccounts, existingLabels)
        )
    }
    var callee by remember { mutableStateOf("") }
    val cleanLabel = sanitizeAccountLabel(label)
    val cleanCallee = callee.trim()
    val isDuplicate = existingId == null && hasDuplicateAccountLabel("wb", cleanLabel, existingAccounts, existingLabels)
    val target = remember(cleanCallee) { parseWbCallee(cleanCallee) }
    val calleeWrong = target == null
    val calleeName = target?.name.orEmpty()

    var opened by remember(existingId) { mutableStateOf(false) }
    var foundId by remember { mutableStateOf("") }
    var searchFailed by remember { mutableStateOf(false) }
    var searches by remember { mutableIntStateOf(0) }
    var checking by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<List<String>>(emptyList()) }
    val calleeId = target?.id.orEmpty().ifEmpty { foundId }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var session by remember { mutableStateOf<WbSession?>(null) }
    // Звонок WB Chat как транспорт: этот вход остаётся на телефоне, и телефон
    // звонит серверному аккаунту (номер — «Кому звонить»).
    // Второй аккаунт обычно и есть тот, с которого звонит телефон: его вход
    // остаётся в приложении. Для первого галочка выключена.
    var phoneCall by remember(existingId) { mutableStateOf(hasSecond) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var popupContainerRef by remember { mutableStateOf<FrameLayout?>(null) }
    var popupWebViewRef by remember { mutableStateOf<WebView?>(null) }
    var cookieManagerRef by remember { mutableStateOf<CookieManager>(CookieManager.getInstance()) }
    var profileName by remember { mutableStateOf<String?>(null) }

    // Звонок WB первым делом просит микрофон (и камеру). WebView спрашивает
    // разрешение у приложения, а по умолчанию приложение отказывает — из-за
    // этого движок звонка бросал соединение на первом шаге («closed before the
    // connection is established»). Теперь разрешаем: если система права уже
    // дала — сразу, если нет, сначала спрашиваем человека.
    val pendingMedia = remember { mutableStateOf<android.webkit.PermissionRequest?>(null) }
    val mediaPermissions = remember {
        arrayOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.CAMERA)
    }
    // какой системный доступ нужен для какого запроса страницы
    val mediaWanted = remember {
        mapOf(
            android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE to android.Manifest.permission.RECORD_AUDIO,
            android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE to android.Manifest.permission.CAMERA,
        )
    }
    fun permitted(resources: Array<String>): Array<String> = resources.filter { resource ->
        val permission = mediaWanted[resource] ?: return@filter false
        androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }.toTypedArray()

    val mediaLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        val request = pendingMedia.value
        pendingMedia.value = null
        if (request != null) {
            val allowed = request.resources.filter { resource ->
                val permission = mediaWanted[resource] ?: return@filter false
                granted[permission] == true
            }
            WbRecorder.add(
                "права",
                "звонку " + (if (allowed.isEmpty()) "отказано человеком" else
                    "разрешено: " + allowed.joinToString(",") { it.substringAfterLast('/') }),
            )
            runCatching { if (allowed.isEmpty()) request.deny() else request.grant(allowed.toTypedArray()) }
        }
    }
    fun grantMedia(request: android.webkit.PermissionRequest) {
        val allowed = permitted(request.resources)
        if (allowed.isNotEmpty()) {
            runCatching { request.grant(allowed) }
            return
        }
        pendingMedia.value = request
        runCatching { mediaLauncher.launch(mediaPermissions) }
    }
    fun onCallPermission(request: android.webkit.PermissionRequest?) {
        if (request == null) return
        WbRecorder.add(
            "права",
            "звонок WB просит: " + request.resources.joinToString(",") { it.substringAfterLast('/') },
        )
        grantMedia(request)
    }

    // Запись страницы: человек выбирает файл, приложение кладёт туда всё, что
    // видела страница входа, без токенов и номеров.
    val saveRecording = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = WbRecorder.text()
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("файл не открылся")
                }.isSuccess
            }
            message = if (saved) "Запись сохранена. В ней нет токенов — её можно переслать как есть." else "Не удалось сохранить запись."
        }
    }

    fun closePopup() {
        val popup = popupWebViewRef ?: return
        popupWebViewRef = null
        popupContainerRef?.removeView(popup)
        runCatching { popup.destroy() }
    }

    DisposableEffect(Unit) {
        onDispose {
            closePopup()
            webViewRef?.destroy()
            webViewRef = null
            profileName?.let { destroyIsolatedAuthProfile(it) }
            profileName = null
        }
    }

    if (!opened || !supported) {
        MrttDialog(
            onDismissRequest = onClose,
            title = { Text(if (existingId == null) "Добавить аккаунт WB" else "Обновить вход WB") },
            text = {
                if (!supported) Text(
                    "Обновите «Android System WebView» в магазине приложений: старая версия не позволяет войти в WB Chat.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                ) else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (existingId == null) OutlinedTextField(
                        value = label,
                        onValueChange = { label = it.take(MAX_ACCOUNT_LABEL_LENGTH) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Название аккаунта") },
                        placeholder = { Text("Например: WB 1") },
                        singleLine = true,
                        isError = isDuplicate,
                        supportingText = {
                            if (isDuplicate) Text("Имя «$cleanLabel» уже используется")
                            else Text("Откроется chat.wb.ru. После входа появится кнопка «Готово».")
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                    OutlinedTextField(
                        value = callee,
                        onValueChange = { callee = it.take(128) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Кому звонить: ID, имя или ссылка") },
                        placeholder = { Text("https://chat.wb.ru/имя") },
                        singleLine = true,
                        isError = calleeWrong,
                        supportingText = {
                            when {
                                calleeWrong -> Text("Введите ID, @имя или ссылку вида https://chat.wb.ru/имя")
                                calleeName.isNotEmpty() -> Text("Номер @$calleeName найдётся на сайте WB после входа.")
                                existingId != null -> Text("Пусто — оставить как было.")
                                else -> Text("Можно не заполнять: тогда добавьте сюда второй аккаунт WB, и сервер позвонит ему.")
                            }
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Checkbox(
                            checked = phoneCall,
                            enabled = calleeId.isNotEmpty() && !busy,
                            onCheckedChange = { phoneCall = it },
                        )
                        Text(
                            "Звонить с телефона этим входом",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        if (calleeId.isEmpty()) {
                            "Звонок с телефона: укажите номер серверного аккаунта выше. " +
                                "Этот вход останется в приложении, туннель пойдёт в полосах звонка WB Chat."
                        } else {
                            "Звонок с телефона: вход остаётся в приложении, телефон звонит серверному аккаунту. " +
                                "Второй аккаунт (серверный) должен быть добавлен отдельно."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = supported && (existingId != null || cleanLabel.isNotEmpty()) && !isDuplicate && !calleeWrong,
                    onClick = {
                        WbAuthBridge.reset()
                        opened = true
                    },
                ) { Text("Войти в WB") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
        )
        return
    }

    // Поиск мог закончиться и без входа: номер бывает виден в списке чатов.
    LaunchedEffect(session?.userId, searches) {
        val view = webViewRef
        if (session == null || calleeName.isEmpty() || foundId.isNotEmpty() || view == null) return@LaunchedEffect
        searchFailed = false
        message = ""
        closePopup()
        view.loadUrl(wbProfileUrl(calleeName))
        delay(WB_FIND_MS)
        if (foundId.isEmpty()) {
            searchFailed = true
            WbAuthBridge.check(view, cookieManagerRef)
        }
    }
    LaunchedEffect(session == null) {
        while (session == null) {
            delay(5_000)
            (popupWebViewRef ?: webViewRef)?.let { WbAuthBridge.offerCookies(it, cookieManagerRef) }
        }
    }
    LaunchedEffect(checking) {
        if (!checking) return@LaunchedEffect
        delay(WB_CHECK_MS)
        checking = false
        if (session == null) message = "Страница WB Chat ещё не открыта. Закончите вход и проверьте ещё раз."
    }

    fun receive(event: WbPageEvent) {
        when (event) {
            is WbPageEvent.Login -> {
                // Подтверждённый вход неподтверждённым не заменяем.
                if (session?.sure == true && !event.session.sure) return
                if (session?.sure != event.session.sure) TunnelManager.noteWbLogin(
                    if (event.session.sure) "Вход в WB Chat определён" else "Данные входа WB Chat найдены, но сам WB их не подтвердил"
                )
                session = event.session
                WbRecorder.add("вход", if (event.session.sure) "WB подтвердил" else "WB не подтвердил")
                checking = false
                message = ""
                report = emptyList()
            }
            is WbPageEvent.Found -> if (event.name == calleeName && foundId.isEmpty()) {
                foundId = event.userId
                searchFailed = false
                message = ""
                report = emptyList()
                TunnelManager.noteWbLogin("Номер второго аккаунта найден по имени")
            }
            is WbPageEvent.Report -> {
                checking = false
                WbRecorder.noteReport(event.reason, event.lines)
                if (session == null) message = wbCheckResult(event.reason)
                if (session?.sure != true || searchFailed) {
                    report = event.lines
                    TunnelManager.noteWbLogin(
                        if (session?.sure != true) "Вход в WB Chat не подтверждён (${event.reason})" else "Номер второго аккаунта по имени не найден",
                        event.lines,
                    )
                }
            }
        }
    }

    fun saveAccount(ready: WbSession) {
        if (calleeId == ready.userId) {
            message = "Для звонка указан этот же аккаунт. Нужен другой аккаунт WB."
            return
        }
        val idToSave = existingId ?: deriveServerAccountId("wb", cleanLabel, existingAccounts.keys)
        scope.launch {
            busy = true
            message = ""
            try {
                val bytes = wbAccountPayload(ready, readWbCookies(cookieManagerRef), calleeId, UUID.randomUUID().toString())
                    .toString().toByteArray()
                try {
                    withContext(Dispatchers.IO) {
                        ManagedServerSSH.connect(context, server).use { ssh ->
                            ssh.runRoot(providerImportCommand(idToSave), bytes)
                            if (existingId == null) {
                                runCatching { writeAccountLabelsWithSsh(ssh, server.id, idToSave, cleanLabel) }
                            }
                        }
                    }
                } finally {
                    bytes.fill(0)
                }
                if (phoneCall && calleeId.isNotEmpty()) {
                    val cleanCookies = readWbCookies(cookieManagerRef)
                    val key = ready.validationKey.ifEmpty {
                        cleanCookies.split(';').map(String::trim)
                            .firstOrNull { it.startsWith("wbid-sdk-validation-key=") }?.substringAfter('=').orEmpty()
                    }
                    val sessionJson = JSONObject()
                        .put("version", 1)
                        .put("user_id", ready.userId)
                        .put("access_token", ready.token)
                        .apply { if (key.isNotEmpty()) put("validation_key", key) }
                    val encoded = android.util.Base64.encodeToString(
                        sessionJson.toString().toByteArray(),
                        android.util.Base64.NO_WRAP,
                    )
                    SettingsStore(context).saveWbCallAccount(encoded, calleeId)
                    TunnelManager.noteWbLogin("Вход телефона для звонка WB Chat сохранён")
                } else {
                    SettingsStore(context).saveWbCallAccount("", "")
                }
                onSaved()
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = if (e is JSchException) "Не удалось сохранить на VPS по SSH (${e.message.orEmpty()})."
                    else "Не удалось сохранить аккаунт WB: ${e.message.orEmpty()}. Если сервер MRTT старый, сначала обновите его."
            } finally {
                busy = false
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!busy) onClose() },
        // Без второго флага отступы от системных полос не приходят, и низ сайта уходит под кнопки.
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Column(Modifier.fillMaxSize()) {
                val ready = session
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconButton(enabled = !busy, onClick = onClose) { Icon(Icons.Filled.Close, "Закрыть") }
                    Text(
                        "WB не работает",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (ready == null) {
                        OutlinedButton(enabled = !checking, onClick = {
                            message = ""
                            report = emptyList()
                            checking = true
                            // Проверяем и сеть: звонок WB обрывается на первом шаге,
                            // и надо знать, доходит ли телефон до её серверов вообще.
                            scope.launch {
                                val lines = withContext(Dispatchers.IO) { WbNetProbe.run() }
                                lines.forEach { WbRecorder.add("сеть", it) }
                            }
                            (popupWebViewRef ?: webViewRef)?.let { WbAuthBridge.check(it, cookieManagerRef) }
                        }) { Text(if (checking) "Проверка…" else "Проверить вход") }
                    } else if (calleeName.isNotEmpty() && foundId.isEmpty()) {
                        OutlinedButton(enabled = searchFailed && !busy, onClick = { searches++ }) {
                            Text(if (searchFailed) "Искать ещё" else "Поиск…")
                        }
                    } else {
                        Button(enabled = !busy, onClick = { saveAccount(ready) }) {
                            Text(if (busy) "Сохранение…" else "Готово")
                        }
                    }
                }
                Text(
                    when {
                        message.isNotBlank() -> message
                        ready == null -> "Войдите в WB Chat. Когда вход определится, здесь появится «Готово». Если вошли, а её нет, нажмите «Проверить вход»."
                        !ready.sure && (calleeName.isEmpty() || foundId.isNotEmpty()) -> "Данные входа найдены, но сам WB их не подтвердил. Если список чатов виден, нажмите «Готово»: вход проверит сервер."
                        searchFailed -> "Вход выполнен ✓ Но номер @$calleeName WB не показал. Откройте чат с ним и нажмите на трубку: номер возьмётся из звонка. Или сохраните без него и добавьте второй аккаунт WB входом."
                        calleeName.isNotEmpty() && foundId.isEmpty() -> "Вход выполнен ✓ Ищу номер @$calleeName…"
                        calleeName.isNotEmpty() -> "Вход выполнен ✓ @$calleeName найден ✓ Нажмите «Готово»."
                        hasSecond || calleeId.isNotEmpty() || existingId != null -> "Вход выполнен ✓ Нажмите «Готово»."
                        else -> "Вход выполнен ✓ Нажмите «Готово», затем так же добавьте второй аккаунт WB: первый звонит второму."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (message.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (report.isNotEmpty() || searchFailed) Row(Modifier.padding(horizontal = 8.dp)) {
                    if (report.isNotEmpty()) TextButton(onClick = {
                        clipboard.setText(AnnotatedString((listOf("Отчёт входа WB Chat, без токенов и номеров") + report).joinToString("\n")))
                    }) { Text("Скопировать отчёт") }
                    if (ready != null && searchFailed) TextButton(enabled = !busy, onClick = { saveAccount(ready) }) { Text("Сохранить без него") }
                }
                Row(Modifier.padding(horizontal = 8.dp)) {
                    TextButton(onClick = {
                        WbRecorder.add("кнопка", "человек сохраняет запись")
                        saveRecording.launch("wb-zapis.txt")
                    }) { Text("Сохранить запись в файл") }
                    TextButton(onClick = { WbRecorder.clear() }) { Text("Очистить запись") }
                }
                if (report.isNotEmpty() && ready?.sure != true) Text(
                    wbAnswers(report),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                loadError?.let {
                    Text(
                        "Ошибка загрузки WB: $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            fun fill() = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            val container = FrameLayout(ctx).apply { layoutParams = fill() }
                            popupContainerRef = container
                            val auth = createIsolatedAuthWebView(ctx, isDark, background, "wb")
                            profileName = auth.profileName
                            cookieManagerRef = auth.cookieManager
                            auth.cookieManager.setAcceptCookie(true)
                            var returns = 0
                            val client = object : WebViewClient() {
                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                    if (view != null && request != null) WbAuthBridge.observe(view, request)
                                    return null
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                    return scheme != "http" && scheme != "https"
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                    loadError = null
                                    if (isWbDownloadPage(url) && returns < 3) {
                                        returns++
                                        view?.post { view.loadUrl(WB_WEB_HOME) }
                                    }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (view != null && calleeName.isNotEmpty()) WbAuthBridge.find(view, calleeName)
                                }

                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    if (request?.isForMainFrame == true) loadError = error?.description?.toString()
                                }

                                override fun onReceivedHttpError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    errorResponse: WebResourceResponse?,
                                ) {
                                    if (request != null && errorResponse != null) {
                                        WbRecorder.noteFailure(request, errorResponse.statusCode, errorResponse.reasonPhrase.orEmpty())
                                    }
                                }
                            }
                            fun prepare(view: WebView, windows: Boolean) {
                                view.layoutParams = fill()
                                auth.cookieManager.setAcceptThirdPartyCookies(view, true)
                                view.settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    javaScriptCanOpenWindowsAutomatically = true
                                    setSupportMultipleWindows(windows)
                                    // без этого браузер ждёт касания и звонок остаётся немым
                                    mediaPlaybackRequiresUserGesture = false
                                }
                                view.webViewClient = client
                                WbAuthBridge.attach(view, ::receive)
                            }
                            val created = auth.webView
                            prepare(created, true)
                            created.webChromeClient = object : WebChromeClient() {
                                override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                                    onCallPermission(request)
                                }

                                override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                                    if (message != null) WbRecorder.noteConsole(
                                        message.messageLevel().toString(), message.message(),
                                        message.sourceId().substringAfterLast('/') + ":" + message.lineNumber()
                                    )
                                    return super.onConsoleMessage(message)
                                }

                                override fun onCreateWindow(
                                    view: WebView?,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message?,
                                ): Boolean {
                                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                    closePopup()
                                    val child = createAuthWebView(ctx, isDark, background)
                                    val profile = auth.profileName
                                    if (profile != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                                        runCatching { WebViewCompat.setProfile(child, profile) }
                                    }
                                    prepare(child, false)
                                    child.webChromeClient = object : WebChromeClient() {
                                        override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                                            onCallPermission(request)
                                        }

                                        override fun onCloseWindow(window: WebView?) = closePopup()

                                        override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                                            if (message != null) WbRecorder.noteConsole(
                                                message.messageLevel().toString(), message.message(),
                                                message.sourceId().substringAfterLast('/') + ":" + message.lineNumber()
                                            )
                                            return super.onConsoleMessage(message)
                                        }
                                    }
                                    popupWebViewRef = child
                                    container.addView(child)
                                    transport.webView = child
                                    resultMsg.sendToTarget()
                                    return true
                                }

                                override fun onCloseWindow(window: WebView?) = closePopup()
                            }
                            container.addView(created)
                            created.loadUrl(WB_WEB_HOME)
                            webViewRef = created
                            container
                        },
                    )
                    if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            }
        }
    }
}
