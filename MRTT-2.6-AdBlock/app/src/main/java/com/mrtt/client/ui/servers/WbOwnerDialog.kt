package com.mrtt.client.ui

import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.jcraft.jsch.JSchException
import com.mrtt.client.ManagedServer
import com.mrtt.client.createAuthWebView
import com.mrtt.client.createIsolatedAuthWebView
import com.mrtt.client.destroyIsolatedAuthProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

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
    val calleeWrong = cleanCallee.isNotEmpty() && !isWbUserId(cleanCallee)

    var opened by remember(existingId) { mutableStateOf(existingId != null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var session by remember { mutableStateOf<WbSession?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var popupContainerRef by remember { mutableStateOf<FrameLayout?>(null) }
    var popupWebViewRef by remember { mutableStateOf<WebView?>(null) }
    var cookieManagerRef by remember { mutableStateOf<CookieManager>(CookieManager.getInstance()) }
    var profileName by remember { mutableStateOf<String?>(null) }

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
            title = { Text(if (existingId == null) "Добавить аккаунт WB (Beta)" else "Обновить вход WB (Beta)") },
            text = {
                if (!supported) Text(
                    "Обновите «Android System WebView» в магазине приложений: старая версия не позволяет войти в WB Chat.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
                ) else Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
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
                        label = { Text("Кому звонить: ID в WB (не обязательно)") },
                        singleLine = true,
                        isError = calleeWrong,
                        supportingText = {
                            if (calleeWrong) Text("ID состоит из латинских букв, цифр и знаков . _ : -")
                            else Text("Пусто — сервер звонит другому вашему аккаунту WB. Поэтому нужны два аккаунта.")
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = supported && cleanLabel.isNotEmpty() && !isDuplicate && !calleeWrong,
                    onClick = { opened = true },
                ) { Text("Войти в WB") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
        )
        return
    }

    fun saveAccount(ready: WbSession) {
        if (cleanCallee == ready.userId) {
            message = "ID для звонка совпадает с этим аккаунтом. Нужен другой аккаунт WB."
            return
        }
        val idToSave = existingId ?: deriveServerAccountId("wb", cleanLabel, existingAccounts.keys)
        scope.launch {
            busy = true
            message = ""
            try {
                val bytes = wbAccountPayload(ready, readWbCookies(cookieManagerRef), cleanCallee, UUID.randomUUID().toString())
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
        properties = DialogProperties(usePlatformDefaultWidth = false),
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
                        "WB (Beta)",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (ready == null) {
                        OutlinedButton(onClick = {
                            closePopup()
                            webViewRef?.loadUrl(WB_PRIVACY_PAGE)
                        }) { Text("Проверить вход") }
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
                        hasSecond || cleanCallee.isNotEmpty() || existingId != null -> "Вход выполнен ✓ Нажмите «Готово»."
                        else -> "Вход выполнен ✓ Нажмите «Готово», затем так же добавьте второй аккаунт WB: первый звонит второму."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (message.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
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
                            val client = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                    return scheme != "http" && scheme != "https"
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                    loadError = null
                                }

                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    if (request?.isForMainFrame == true) loadError = error?.description?.toString()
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
                                }
                                view.webViewClient = client
                                WbAuthBridge.attach(view) { session = it }
                            }
                            val created = auth.webView
                            prepare(created, true)
                            created.webChromeClient = object : WebChromeClient() {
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
                                        override fun onCloseWindow(window: WebView?) = closePopup()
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
