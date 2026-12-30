package com.mrtt.client.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mrtt.client.AdminApiClient
import com.mrtt.client.ManagedServer
import com.mrtt.client.ServersStore
import com.mrtt.client.TRANSPORT_SERVICES
import com.mrtt.client.transportProviderTitle
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Official Yandex Disk Polygon page: always uses Yandex's own active OAuth
// client_id with full Disk read/write permissions, no custom app registration needed.
private const val YANDEX_DISK_POLYGON_URL = "https://yandex.ru/dev/disk/poligon/"

private suspend fun ManagedServer.beaconApi(path: String, body: JSONObject? = null): AdminApiClient.Result<JSONObject> {
    AdminApiClient.configureServer(ip, apiPort, adminCertPin)
    return AdminApiClient.manage(ip, apiPort, adminApiToken, path, body)
}

@Composable
internal fun YandexBeaconSection(server: ManagedServer) {
    val context = LocalContext.current
    val serversStore = remember(context) { ServersStore(context) }
    val scope = rememberCoroutineScope()

    var state by remember(server.id) { mutableStateOf<JSONObject?>(null) }
    var busy by remember(server.id) { mutableStateOf(false) }
    var message by remember(server.id) { mutableStateOf("") }
    var showYandexLogin by remember { mutableStateOf(false) }
    var manualToken by remember { mutableStateOf("") }

    fun syncLocalServer(obj: JSONObject) {
        val connected = obj.optBoolean("connected", false)
        val newUrl = if (connected) obj.optString("public_url").orEmpty() else ""
        val newKey = if (connected) obj.optString("beacon_key").orEmpty() else ""
        if (newUrl != server.beaconUrl || newKey != server.beaconKey) {
            scope.launch {
                serversStore.updateServer(server.copy(beaconUrl = newUrl, beaconKey = newKey))
            }
        }
    }

    fun loadStatus() {
        busy = true
        scope.launch {
            when (val r = server.beaconApi("/admin/yandex-beacon")) {
                is AdminApiClient.Result.Success -> {
                    state = r.value
                    syncLocalServer(r.value)
                    message = ""
                }
                is AdminApiClient.Result.Failure -> message = r.message
            }
            busy = false
        }
    }

    fun connectWithToken(token: String) {
        val clean = token.trim().removePrefix("OAuth ").trim()
        if (clean.length < 10) {
            message = "Токен Яндекса слишком короткий"
            return
        }
        busy = true
        message = "Создаём зашифрованный маяк на Яндекс Диске…"
        scope.launch {
            when (val r = server.beaconApi("/admin/yandex-beacon/connect", JSONObject().put("oauth_token", clean))) {
                is AdminApiClient.Result.Success -> {
                    state = r.value
                    syncLocalServer(r.value)
                    manualToken = ""
                    message = "Маяк подключён ✓ Новые ссылки включат его автоматически."
                }
                is AdminApiClient.Result.Failure -> message = r.message
            }
            busy = false
        }
    }

    fun rotateKey() {
        busy = true
        message = "Удаляем старый файл и создаём новый ключ AES-256-GCM…"
        scope.launch {
            when (val r = server.beaconApi("/admin/yandex-beacon/rotate", JSONObject())) {
                is AdminApiClient.Result.Success -> {
                    state = r.value
                    syncLocalServer(r.value)
                    message = "Ключ и файл маяка перевыпущены ✓ Старый файл удалён с Яндекс Диска."
                }
                is AdminApiClient.Result.Failure -> message = r.message
            }
            busy = false
        }
    }

    fun disconnect() {
        busy = true
        message = "Удаляем маяк с Яндекс Диска и сервера…"
        scope.launch {
            when (val r = server.beaconApi("/admin/yandex-beacon/disconnect", JSONObject())) {
                is AdminApiClient.Result.Success -> {
                    state = r.value
                    syncLocalServer(r.value)
                    message = "Яндекс Маяк отключён и удалён."
                }
                is AdminApiClient.Result.Failure -> message = r.message
            }
            busy = false
        }
    }

    LaunchedEffect(server.id) { loadStatus() }

    val connected = state?.optBoolean("connected", false) == true
    val updatedAt = state?.optLong("updated_at", 0L) ?: 0L
    val lastError = state?.optString("last_error").orEmpty()

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppSectionCard(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Яндекс Маяк", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "Обход белых списков: хранит зашифрованные TURN-креды на Яндекс Диске и обновляет их каждые 90 секунд. В файл попадают только привязанные сервисы.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            if (connected) {
                Text(
                    "Статус: Подключён · автообновление каждые 90 секунд ✓",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (updatedAt > 0L) {
                    val fmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()) }
                    Text(
                        "Последнее обновление: ${fmt.format(Date(updatedAt * 1000L))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val inFile = state?.optJSONObject("services")?.let { counts ->
                    TRANSPORT_SERVICES.mapNotNull { id -> counts.optInt(id).takeIf { it > 0 }?.let { "${transportProviderTitle(id)}: $it" } }
                }.orEmpty()
                if (inFile.isNotEmpty()) {
                    Text(
                        "Стартовых кредов в файле: ${inFile.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (lastError.isNotBlank()) {
                    Text("Последняя ошибка: $lastError", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { loadStatus() },
                        enabled = !busy,
                        shape = CircleShape,
                        modifier = Modifier.weight(1f),
                    ) { Text("Обновить") }
                    OutlinedButton(
                        onClick = { rotateKey() },
                        enabled = !busy,
                        shape = CircleShape,
                        modifier = Modifier.weight(1f),
                    ) { Text("Новый ключ") }
                }
                Button(
                    onClick = { disconnect() },
                    enabled = !busy,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Отключить маяк") }
            } else {
                Text(
                    "Статус: Не подключён",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { showYandexLogin = true },
                    enabled = !busy,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Подключить Яндекс") }
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }

        if (!connected) {
            AppSectionCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Резервный ввод OAuth-токена вручную", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = manualToken,
                    onValueChange = { manualToken = it },
                    label = { Text("OAuth-токен Яндекс Диска") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = { connectWithToken(manualToken) },
                    enabled = !busy && manualToken.trim().length >= 10,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Подключить по токену") }
            }
        }
    }

    if (showYandexLogin) {
        YandexOAuthWebViewDialog(
            onDismiss = { showYandexLogin = false },
            onToken = { tok ->
                showYandexLogin = false
                connectWithToken(tok)
            },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YandexOAuthWebViewDialog(
    onDismiss: () -> Unit,
    onToken: (String) -> Unit,
) {
    var delivered by remember { mutableStateOf(false) }

    fun tryExtractToken(rawUrl: String?): Boolean {
        if (delivered || rawUrl.isNullOrBlank()) return false
        val uri = Uri.parse(rawUrl)
        val fromFrag = uri.fragment?.split("&")
            ?.firstOrNull { it.startsWith("access_token=") }
            ?.substringAfter("access_token=")
            ?.let { Uri.decode(it) }
        val fromQuery = uri.getQueryParameter("access_token")
        val token = (fromFrag ?: fromQuery)?.trim()?.takeIf { it.length >= 10 } ?: return false
        delivered = true
        onToken(token)
        return true
    }

    val popups = remember { mutableListOf<WebView>() }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        AppSectionCard(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Вход в Яндекс Диск", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onDismiss) { Text("Закрыть") }
            }
            Text(
                "Нажмите «Получить OAuth-токен» → войдите в Яндекс и нажмите «Разрешить». Приложение само подхватит токен.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AndroidView(
                modifier = Modifier.fillMaxWidth().height(540.dp),
                onRelease = { page ->
                    popups.forEach(WebView::destroy)
                    popups.clear()
                    page.stopLoading()
                    page.destroy()
                },
                factory = { ctx ->
                    WebView(ctx).apply {
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.setSupportMultipleWindows(true)
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onCreateWindow(
                                view: WebView?,
                                isDialog: Boolean,
                                isUserGesture: Boolean,
                                resultMsg: android.os.Message?,
                            ): Boolean {
                                // Keep Yandex OAuth popup inside the same WebView so we capture #access_token.
                                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                val temp = WebView(ctx).apply {
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                                            val targetUrl = req?.url?.toString()
                                            if (tryExtractToken(targetUrl)) return true
                                            if (!targetUrl.isNullOrBlank()) view?.loadUrl(targetUrl)
                                            return true
                                        }
                                    }
                                }
                                popups += temp
                                transport.webView = temp
                                resultMsg.sendToTarget()
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                return tryExtractToken(request?.url?.toString())
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                tryExtractToken(url)
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (tryExtractToken(url)) return
                                // Also read token if Polygon already populated its OAuth input box.
                                view?.evaluateJavascript(
                                    "(function(){var el=document.querySelector('input[placeholder*=\"OAuth\"],input[name*=\"token\"],input[value^=\"y0_\"]');return el?el.value:'';})()",
                                ) { raw ->
                                    val v = raw?.trim()?.trim('"')?.takeIf { it.startsWith("y0_") && it.length >= 20 }
                                    if (v != null && !delivered) {
                                        delivered = true
                                        onToken(v)
                                    }
                                }
                            }
                        }
                        loadUrl(YANDEX_DISK_POLYGON_URL)
                    }
                },
            )
        }
    }
}
