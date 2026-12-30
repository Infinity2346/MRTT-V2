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
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jcraft.jsch.JSchException
import com.mrtt.client.ManagedServer
import com.mrtt.client.createAuthWebView
import com.mrtt.client.createIsolatedAuthWebView
import com.mrtt.client.destroyIsolatedAuthProfile
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

private const val OK_WEB_HOME = "https://ok.ru"
private const val OK_WEB_GROUPS = "https://ok.ru/groups"
private val okGroupUrlRegex = Regex("""/group/(\d+)""")
private val okChatUrlRegex = Regex("""/messages/([A-Za-z0-9_-]+)""")

private fun extractOkGroupOrChatId(url: String?): String {
    if (url.isNullOrBlank()) return ""
    okGroupUrlRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
    okChatUrlRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
    return ""
}

private fun readOkCookies(cm: CookieManager): String {
    cm.flush()
    val a = cm.getCookie("https://ok.ru").orEmpty()
    val b = cm.getCookie("https://m.ok.ru").orEmpty()
    if (b.isBlank() || b == a) return a
    if (a.isBlank()) return b
    val merged = linkedMapOf<String, String>()
    for (part in (a.split(";") + b.split(";"))) {
        val trimmed = part.trim()
        val eq = trimmed.indexOf('=')
        if (eq > 0) merged[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
    }
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

private fun hasOkAuthCookie(cookies: String): Boolean =
    cookies.contains("AUTHCODE=") || (cookies.contains("JSESSIONID=") && cookies.contains("BUSER="))

@Composable
internal fun OkOwnerDialog(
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
    var label by remember(existingId) {
        mutableStateOf(
            if (existingId != null) displayAccountName(existingId, existingLabels)
            else suggestNextAccountLabel("ok", existingAccounts, existingLabels)
        )
    }
    val cleanLabel = sanitizeAccountLabel(label)
    val isDuplicate = existingId == null && hasDuplicateAccountLabel("ok", cleanLabel, existingAccounts, existingLabels)

    var opened by remember(existingId) { mutableStateOf(existingId != null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Войдите в аккаунт Одноклассников, при желании откройте группу и нажмите «Готово».") }
    var detectedGroupId by remember { mutableStateOf("") }
    var loggedIn by remember { mutableStateOf(false) }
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

    LaunchedEffect(opened) {
        if (!opened) return@LaunchedEffect
        while (true) {
            val cookies = withContext(Dispatchers.Main) { readOkCookies(cookieManagerRef) }
            if (hasOkAuthCookie(cookies)) {
                loggedIn = true
                status = if (detectedGroupId.isNotEmpty()) {
                    "Вход выполнен ✓ Группа: $detectedGroupId — нажмите «Готово»."
                } else {
                    "Вход в OK выполнен ✓ Можете выбрать группу или сразу нажать «Готово»."
                }
            }
            delay(1000)
        }
    }

    if (!opened) {
        MrttDialog(
            onDismissRequest = { if (!busy) onClose() },
            title = { Text("Добавить аккаунт OK (Beta)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it.take(MAX_ACCOUNT_LABEL_LENGTH); message = "" },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Название аккаунта") },
                        placeholder = { Text("Например: OK 1") },
                        singleLine = true,
                        isError = isDuplicate,
                        supportingText = {
                            if (isDuplicate) Text("Имя «$cleanLabel» уже используется")
                            else Text("Откроется вход в ok.ru. После входа можно выбрать группу и нажать «Готово».")
                        },
                        shape = MaterialTheme.shapes.small,
                    )
                    if (message.isNotBlank()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = cleanLabel.isNotEmpty() && !isDuplicate,
                    onClick = { opened = true },
                ) { Text("Войти в ok.ru") }
            },
            dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
        )
        return
    }

    fun saveAccount() {
        val idToSave = existingId ?: deriveServerAccountId("ok", cleanLabel, existingAccounts.keys)
        scope.launch {
            busy = true
            message = ""
            try {
                val cookies = withContext(Dispatchers.Main) { readOkCookies(cookieManagerRef) }
                if (cookies.isBlank() || !hasOkAuthCookie(cookies)) {
                    throw IllegalStateException("Сначала войдите в аккаунт Одноклассников в окне выше.")
                }
                val payload = JSONObject()
                    .put("transport", "ok")
                    .put("cookies", cookies)
                    .put("device_id", UUID.randomUUID().toString())
                    .apply { if (detectedGroupId.isNotBlank()) put("group_id", detectedGroupId) }
                val bytes = payload.toString().toByteArray()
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
                message = when {
                    e is IllegalStateException && !e.message.isNullOrBlank() -> e.message.orEmpty()
                    e is JSchException -> "Не удалось сохранить на VPS по SSH (${e.message.orEmpty()})."
                    else -> "Не удалось сохранить аккаунт OK (Beta): ${e.message.orEmpty()}"
                }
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
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    IconButton(enabled = !busy, onClick = onClose) {
                        Icon(Icons.Filled.Close, "Закрыть")
                    }
                    Text(
                        "OK (Beta)",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            closePopup()
                            webViewRef?.loadUrl(if (loggedIn) OK_WEB_GROUPS else OK_WEB_HOME)
                        },
                    ) { Text(if (loggedIn) "Группы" else "ok.ru") }
                    Button(
                        enabled = !busy && loggedIn,
                        onClick = { saveAccount() },
                    ) { Text(if (busy) "Сохранение…" else "Готово") }
                }
                Text(
                    if (message.isNotBlank()) message else status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (message.isNotBlank()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (loadError != null) {
                    Text(
                        "Ошибка загрузки ok.ru: $loadError",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            val container = FrameLayout(ctx).apply {
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            }
                            popupContainerRef = container
                            val session = createIsolatedAuthWebView(ctx, isDark, background, "ok")
                            profileName = session.profileName
                            cookieManagerRef = session.cookieManager
                            val created = session.webView
                            created.layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            session.cookieManager.setAcceptCookie(true)
                            session.cookieManager.setAcceptThirdPartyCookies(created, true)
                            created.settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                javaScriptCanOpenWindowsAutomatically = true
                                setSupportMultipleWindows(true)
                            }
                            val sharedWebViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val scheme = request?.url?.scheme?.lowercase().orEmpty()
                                    return scheme != "http" && scheme != "https"
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    loadError = null
                                    val gid = extractOkGroupOrChatId(url)
                                    if (gid.isNotEmpty()) {
                                        detectedGroupId = gid
                                    }
                                    if (hasOkAuthCookie(readOkCookies(session.cookieManager))) {
                                        loggedIn = true
                                        // Если OAuth-окно уже авторизовало ok.ru и вернулось на ok.ru — закрываем popup.
                                        if (view == popupWebViewRef && url?.contains("ok.ru") == true) {
                                            closePopup()
                                            created.reload()
                                        }
                                    }
                                }

                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    if (request?.isForMainFrame == true) {
                                        loadError = error?.description?.toString()
                                    }
                                }
                            }
                            created.webViewClient = sharedWebViewClient
                            created.webChromeClient = object : WebChromeClient() {
                                override fun onCreateWindow(
                                    view: WebView?,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message?,
                                ): Boolean {
                                    closePopup()
                                    val child = createAuthWebView(ctx, isDark, background)
                                    val prof = session.profileName
                                    if (prof != null && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                                        runCatching { WebViewCompat.setProfile(child, prof) }
                                    }
                                    child.layoutParams = FrameLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                    )
                                    session.cookieManager.setAcceptCookie(true)
                                    session.cookieManager.setAcceptThirdPartyCookies(child, true)
                                    child.settings.apply {
                                        javaScriptEnabled = true
                                        domStorageEnabled = true
                                        javaScriptCanOpenWindowsAutomatically = true
                                        setSupportMultipleWindows(false)
                                    }
                                    child.webViewClient = sharedWebViewClient
                                    child.webChromeClient = object : WebChromeClient() {
                                        override fun onCloseWindow(window: WebView?) {
                                            closePopup()
                                            if (hasOkAuthCookie(readOkCookies(session.cookieManager))) {
                                                loggedIn = true
                                            }
                                        }
                                    }
                                    popupWebViewRef = child
                                    container.addView(child)
                                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                    transport.webView = child
                                    resultMsg.sendToTarget()
                                    return true
                                }

                                override fun onCloseWindow(window: WebView?) {
                                    closePopup()
                                }
                            }
                            container.addView(created)
                            created.loadUrl(OK_WEB_HOME)
                            webViewRef = created
                            container
                        },
                    )
                    if (busy) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}
