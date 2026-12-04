package com.mrtt.client.ui.dialogs

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mrtt.client.TelemostApi
import com.mrtt.client.ui.components.MrttGlassButton as Button
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class TelemostAuthResult(
    val cookies: String,
    val roomId: String,
    val accountLabel: String = "",
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TelemostAuthDialog(
    onBound: suspend (TelemostAuthResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentOnBound by rememberUpdatedState(onBound)

    var loading by remember { mutableStateOf(true) }
    var creatingCall by remember { mutableStateOf(false) }
    var boundRoomId by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var triggered by remember { mutableStateOf(false) }

    val authUrl = "https://passport.yandex.ru/auth?retpath=https%3A%2F%2Ftelemost.yandex.ru%2F"

    fun collectYandexCookies(): String {
        val cm = CookieManager.getInstance()
        cm.flush()
        return TelemostApi.mergeYandexCookies(
            cm.getCookie("https://yandex.ru"),
            cm.getCookie("https://passport.yandex.ru"),
            cm.getCookie("https://telemost.yandex.ru"),
            cm.getCookie("https://cloud-api.yandex.ru"),
        )
    }

    fun finishWithCookies(webView: WebView, cookies: String, fallbackRoomId: String = "") {
        if (triggered) return
        triggered = true
        creatingCall = true
        errorMessage = null
        // Immediately leave WebView page without ever ending the conference.
        webView.post { webView.loadUrl("about:blank") }
        scope.launch {
            try {
                val result = if (fallbackRoomId.isNotEmpty()) {
                    TelemostAuthResult(cookies = cookies, roomId = fallbackRoomId)
                } else {
                    val conf = TelemostApi.createConference(cookies)
                    TelemostAuthResult(
                        cookies = cookies,
                        roomId = conf.id,
                        accountLabel = conf.accountLabel,
                    )
                }
                currentOnBound(result)
                boundRoomId = result.roomId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                triggered = false
                errorMessage = "Вход выполнен, но не удалось создать встречу: ${e.message ?: "ошибка сети"}"
            } finally {
                creatingCall = false
            }
        }
    }

    val webView = remember {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString =
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    loading = true
                    val roomId = url?.let(TelemostApi::parseRoomId)
                    if (!roomId.isNullOrEmpty() && !triggered) {
                        // Captured an existing/created /j/<id> room — leave page immediately
                        // without clicking "End for all" so the call stays running.
                        finishWithCookies(view, collectYandexCookies(), fallbackRoomId = roomId)
                    }
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    loading = false
                    if (triggered) return
                    val roomId = url?.let(TelemostApi::parseRoomId)
                    val cookies = collectYandexCookies()
                    if (!roomId.isNullOrEmpty()) {
                        finishWithCookies(view, cookies, fallbackRoomId = roomId)
                        return
                    }
                    val onTelemost = url?.contains("telemost.", ignoreCase = true) == true
                    if (onTelemost && TelemostApi.hasSessionCookie(cookies)) {
                        finishWithCookies(view, cookies)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val url = request.url.toString()
                    val roomId = TelemostApi.parseRoomId(url)
                    if (!roomId.isNullOrEmpty() && !triggered) {
                        finishWithCookies(view, collectYandexCookies(), fallbackRoomId = roomId)
                        return true
                    }
                    return false
                }
            }
            loadUrl(authUrl)
        }
    }

    // Periodic cookie check in case Yandex Passport sets Session_id via SPA redirect.
    LaunchedEffect(webView, triggered) {
        while (!triggered) {
            delay(1_200L)
            val currentUrl = webView.url.orEmpty()
            val onTelemost = currentUrl.contains("telemost.", ignoreCase = true) &&
                !currentUrl.contains("passport.yandex", ignoreCase = true)
            if (onTelemost) {
                val cookies = collectYandexCookies()
                if (TelemostApi.hasSessionCookie(cookies)) {
                    finishWithCookies(webView, cookies)
                }
            }
        }
    }

    DisposableEffect(webView) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!creatingCall) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Яндекс Телемост", style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = onDismiss, enabled = !creatingCall) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }
                Text(
                    when {
                        boundRoomId.isNotEmpty() ->
                            "Яндекс привязан и встреча создана: ${TelemostApi.formatRoomUrl(boundRoomId)} (звонок остаётся активным ~24 ч)."
                        creatingCall ->
                            "Сессия Яндекса получена. Создаём встречу Телемоста через API…"
                        else ->
                            "Войдите в аккаунт Яндекса. Приложение сохранит сессию и автоматически создаст встречу Телемоста."
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (boundRoomId.isNotEmpty()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    AndroidView(
                        factory = { ctx ->
                            FrameLayout(ctx).apply {
                                isFocusable = false
                                isFocusableInTouchMode = false
                                descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                                (webView.parent as? ViewGroup)?.removeView(webView)
                                addView(
                                    webView,
                                    FrameLayout.LayoutParams(
                                        FrameLayout.LayoutParams.MATCH_PARENT,
                                        FrameLayout.LayoutParams.MATCH_PARENT,
                                    ),
                                )
                                post { webView.requestFocus() }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if ((loading && errorMessage == null && boundRoomId.isEmpty()) || creatingCall) {
                        CircularProgressIndicator()
                    }
                }
                errorMessage?.let { message ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            message,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = {
                            errorMessage = null
                            triggered = false
                            webView.loadUrl(authUrl)
                        }) { Text("Повторить") }
                    }
                }
                if (boundRoomId.isNotEmpty()) {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    ) {
                        Text("Готово")
                    }
                }
            }
        }
    }
}
