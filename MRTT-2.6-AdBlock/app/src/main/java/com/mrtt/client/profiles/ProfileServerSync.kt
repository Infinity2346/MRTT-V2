package com.mrtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Сервис конфига (VK, MAX, OK) берётся с сервера и меняется на телефоне сразу, без
 * подключения и повторного импорта ссылки. Пока приложение открыто, к серверу каждого
 * профиля висит один ждущий запрос (/api/profile/watch): сервер отвечает в момент перемены.
 * Сервер прежней сборки такого запроса не знает — он опрашивается раз в 25 секунд.
 * Подключённому телефону смену сервиса дополнительно присылает сам туннель.
 */
internal object ProfileServerSync {
    private const val LEGACY_POLL_MS = 25_000L
    private const val MAX_RETRY_MS = 60_000L
    private const val IMPORT_TIMEOUT_MS = 4_000L

    private val formType = "application/x-www-form-urlencoded".toMediaType()
    // Ждущие запросы занимают соединение надолго, поэтому очередь у них своя, без предела 5 на сервер.
    private val dispatcher = Dispatcher().apply {
        maxRequests = 256
        maxRequestsPerHost = 256
    }
    @Volatile
    private var foregroundJob: Job? = null

    private data class Endpoint(val url: String, val host: String, val port: Int, val pin: String, val password: String)

    /** Ответ сервера. [nonce] — код для следующего запроса, [waits] — сервер умеет ждать перемены. */
    private data class ServiceState(val provider: String, val bound: List<String>, val key: String,
        val nonce: String, val waits: Boolean)

    fun startForegroundSync(context: Context) {
        val app = context.applicationContext
        if (foregroundJob?.isActive == true) return
        foregroundJob = TunnelManager.scope.launch(Dispatchers.IO) {
            ProfilesStore(app).profiles
                .map { list -> list.mapNotNull { profile -> endpoint(profile)?.let { profile.id to it } } }
                .distinctUntilChanged()
                .collectLatest { targets ->
                    coroutineScope { for ((id, target) in targets) launch { follow(app, id, target) } }
                }
        }
    }

    fun stopForegroundSync() {
        foregroundJob?.cancel()
        foregroundJob = null
    }

    /** Держит профиль в согласии с сервером, пока приложение открыто. */
    private suspend fun follow(context: Context, profileId: String, target: Endpoint) {
        var known = ""
        var nonce = ""
        var retry = 2_000L
        while (currentCoroutineContext().isActive) {
            val started = SystemClock.elapsedRealtime()
            val state = attempt { request(target, known, nonce) }
            if (state == null) {
                nonce = ""
                delay(retry)
                retry = (retry * 2).coerceAtMost(MAX_RETRY_MS)
                continue
            }
            retry = 2_000L
            nonce = state.nonce
            if (state.key != known) {
                attempt { adopt(context, profileId, state) }
                known = state.key
                if (state.waits) continue
            }
            // Ответ без перемены раньше срока: сервер перегружен ожиданиями.
            if (!state.waits || SystemClock.elapsedRealtime() - started < 5_000L) {
                nonce = ""
                delay(LEGACY_POLL_MS)
            }
        }
    }

    /** Разовая сверка перед подключением. */
    suspend fun syncProfileById(context: Context, profileId: String, timeoutMs: Long = 1_800L, reconnect: Boolean = true): Boolean {
        if (profileId.isBlank()) return false
        val app = context.applicationContext
        val profile = runCatching { ProfilesStore(app).getProfileOnce(profileId) }.getOrNull() ?: return false
        val target = endpoint(profile) ?: return false
        return withContext(Dispatchers.IO) {
            val state = withTimeoutOrNull(timeoutMs) { attempt { request(target, "", "") } } ?: return@withContext false
            attempt { adopt(app, profileId, state, reconnect) } ?: false
        }
    }

    /**
     * Профили из ссылки или QR с сервисом, который выбран на сервере прямо сейчас. Нет связи
     * с сервером — остаётся сервис из самой ссылки.
     */
    suspend fun withCurrentService(profiles: List<ConnectionProfile>): List<ConnectionProfile> = withContext(Dispatchers.IO) {
        profiles.map { profile ->
            async {
                val target = endpoint(profile) ?: return@async profile
                val state = withTimeoutOrNull(IMPORT_TIMEOUT_MS) { attempt { request(target, "", "") } } ?: return@async profile
                profile.copy(serverAccess = serverAccessWithService(profile.serverAccess, state.provider, state.bound))
            }
        }.awaitAll()
    }

    private suspend fun adopt(context: Context, profileId: String, state: ServiceState, reconnect: Boolean = true): Boolean {
        if (state.provider.isEmpty() && state.bound.isEmpty()) return false
        val changed = TurnBindings(context).syncFromServer(profileId, state.provider, state.bound)
        if (changed && reconnect) TunnelManager.onProfileProviderSynced(context, profileId, state.provider.ifEmpty { state.bound.first() })
        return changed
    }

    private fun endpoint(profile: ConnectionProfile): Endpoint? {
        if (profile.password.isBlank() || profile.serverAccess.isBlank()) return null
        val access = runCatching { JSONObject(profile.serverAccess) }.getOrNull() ?: return null
        val pin = access.optString("pin").takeIf { it.startsWith("sha256/") } ?: return null
        val port = access.optInt("bp", BINDING_PORT).takeIf { it in 1..65535 } ?: BINDING_PORT
        val host = PeerAddress.host(profile.peer).removeSurrounding("[", "]").ifBlank { return null }
        return Endpoint("https://${if (':' in host) "[$host]" else host}:$port", host, port, pin, profile.password)
    }

    /** Первый запрос ([known] пуст) отвечает сразу, следующие ждут перемены до 25 секунд. */
    private suspend fun request(target: Endpoint, known: String, savedNonce: String): ServiceState {
        val base = AdminApiClient.pinnedClient(target.host, target.port, target.pin)
        val client = base.newBuilder().dispatcher(dispatcher).build()
        val nonce = savedNonce.ifEmpty {
            JSONObject(client.post("${target.url}/api/profile/challenge", "").body200()).optString("nonce")
        }
        check(nonce.isNotEmpty())
        val waiting = if (known.isEmpty()) client else client.newBuilder().readTimeout(40, TimeUnit.SECONDS).build()
        val watch = waiting.post("${target.url}/api/profile/watch",
            proofBody("watch", target.password, nonce) + "&known=${URLEncoder.encode(known, "UTF-8")}")
        if (watch.code != 404) return parse(JSONObject(watch.body200()), waits = true)
        // Прежняя сборка сервера: код не израсходован, им подписывается обычный запрос.
        watch.close()
        val status = client.post("${target.url}/api/profile/status", proofBody("status", target.password, nonce))
        return parse(JSONObject(status.body200()), waits = false)
    }

    private fun parse(json: JSONObject, waits: Boolean): ServiceState {
        val provider = json.optString("provider").takeIf(::isTransportProvider).orEmpty()
        val items = json.optJSONArray("bound_providers")
        val bound = sortServices((0 until (items?.length() ?: 0)).map { items!!.optString(it) })
        return ServiceState(provider, bound, json.optString("state").ifEmpty { "$provider|${bound.joinToString(",")}" },
            json.optString("nonce"), waits)
    }

    private suspend fun OkHttpClient.post(url: String, form: String): Response {
        val call = newCall(Request.Builder().url(url).post(form.toRequestBody(formType)).build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) continuation.resume(response) else response.close()
                }
            })
        }
    }

    private fun Response.body200(): String = use {
        check(it.isSuccessful) { "HTTP ${it.code}" }
        it.body?.string().orEmpty()
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun proofBody(action: String, password: String, nonce: String): String {
        val deviceId = "sync"
        val idHash = MessageDigest.getInstance("SHA-256")
            .digest(("WDTT-PROFILE-ID-v1\u0000" + password).toByteArray(Charsets.UTF_8))
        val keyId = idHash.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val proof = mac.doFinal("$action\n$deviceId\n$nonce".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "device_id=$deviceId&nonce=${URLEncoder.encode(nonce, "UTF-8")}&key_id=$keyId&proof=$proof"
    }
}
