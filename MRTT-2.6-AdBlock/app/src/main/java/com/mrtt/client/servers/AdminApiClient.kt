package com.mrtt.client

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

object AdminApiClient {

    data class AdminPassword(
        val password: String,
        val label: String,
        val vkHash: String,
        val ports: String,
        val maxDevices: Int,
        val deviceIds: List<String>,
        val expiresAt: Long,
        val isDeactivated: Boolean,
        val downBytes: Long,
        val upBytes: Long,
        val activeDevices: Int,
        /** Ключ диагностики сервера (dk=) — есть только у новых серверов. */
        val diagKey: String = "",
        val rawPort: Int = 0,
        val directPort: Int = 0,
        val subscriptionSlots: List<String> = emptyList(),
        /** Группа конфига (её правило маршрутизации), пусто — без группы. */
        val groupId: String = "",
        /** Привязки серверных аккаунтов (vk/max -> id); null — старый сервер без этого поля или ошибка чтения. */
        val bindings: Map<String, List<String>>? = null,
        /** Те же устройства, что в [deviceIds], с названиями; на старом сервере — только номера. */
        val devices: List<AdminDevice> = deviceIds.map { AdminDevice(it) },
    )

    /** Телефон, привязанный к конфигу. Без названия — он ещё не подключался с приложения новой сборки. */
    data class AdminDevice(
        val id: String,
        val name: String = "",
        val brand: String = "",
        val model: String = "",
        val lastSeen: Long = 0,
        val online: Boolean = false,
    )

    sealed class Result<out T> {
        data class Success<T>(val value: T) : Result<T>()
        data class Failure(val message: String) : Result<Nothing>()
    }

    private val pins = ConcurrentHashMap<Pair<String, Int>, String>()
    private val clients = ConcurrentHashMap<String, Pair<String, OkHttpClient>>()

    private fun endpointKey(host: String, port: Int) = host.trim().removeSurrounding("[", "]").lowercase() to port

    fun configureServer(host: String, port: Int, certPin: String) {
        pins[endpointKey(host, port)] = certPin.trim()
    }

    internal fun pinnedClient(host: String, port: Int, pin: String): OkHttpClient =
        pinnedClient(host, port, pin, null)

    private fun pinnedClient(
        host: String,
        port: Int,
        pin: String,
        proxy: TunnelProxyConfig?,
        timeoutSec: Long = if (proxy != null) 12L else 8L,
    ): OkHttpClient {
        require(pin.startsWith("sha256/")) { "Сертификат сервера не сохранён. Обновите ссылку или сервер." }
        val baseKey = "${endpointKey(host, port)}|$pin"
        val proxyKey = "${proxy?.cacheKey ?: "direct"}|$timeoutSec"
        clients[baseKey]?.let { (cachedProxyKey, cachedClient) ->
            if (cachedProxyKey == proxyKey) return cachedClient
        }
        val expected = Base64.decode(pin.removePrefix("sha256/"), Base64.DEFAULT)
        require(expected.size == 32)
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val certificate = chain?.firstOrNull() ?: throw CertificateException("Server certificate is missing")
                certificate.checkValidity()
                val actual = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                if (!MessageDigest.isEqual(expected, actual)) {
                    throw CertificateException("Server certificate does not match saved fingerprint")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        val builder = OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { name, _ -> name.equals(host.removeSurrounding("[", "]"), ignoreCase = true) }
            .followRedirects(false)
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
        if (proxy != null) {
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && !proxy.password.isNullOrEmpty()) {
                val credential = Credentials.basic(proxy.username.orEmpty(), proxy.password)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            }
        }
        val client = builder.build()
        clients[baseKey] = proxyKey to client
        return client
    }

    private inline fun <T> executeCall(
        host: String,
        port: Int,
        request: Request,
        parse: (Response) -> Result<T>,
    ): Result<T> {
        val pin = pins[endpointKey(host, port)].orEmpty()
        val proxy = TunnelProxy.current()
        // Сначала пробуем напрямую (без туннеля): на обычной сети это мгновенно
        // и работает даже со старыми серверами. Если прямое подключение не прошло
        // (например, при белых списках) и туннель MRTT активен — идём через туннель.
        val directTimeout = if (proxy != null) 4L else 8L
        return try {
            pinnedClient(host, port, pin, null, directTimeout).newCall(request).execute().use(parse)
        } catch (directError: Exception) {
            if (directError is SSLException || directError !is IOException) {
                return Result.Failure(directError.readableMessage())
            }
            if (proxy != null) {
                return try {
                    pinnedClient(host, port, pin, proxy, 12L).newCall(request).execute().use(parse)
                } catch (tunnelError: Exception) {
                    if (tunnelError is ConnectException) TunnelProxy.invalidate()
                    Result.Failure("${directError.readableMessage()} | через MRTT: ${tunnelError.readableMessage()}")
                }
            }
            val hint = if ((directError is ConnectException || directError is SocketTimeoutException) && !TunnelManager.running.value) {
                " (при белых списках сначала подключитесь к MRTT)"
            } else ""
            Result.Failure(directError.readableMessage() + hint)
        }
    }

    private fun baseUrl(host: String, port: Int): String {
        val value = host.trim()
        val safeHost = if (value.contains(':') && !value.startsWith('[')) "[$value]" else value
        return "https://$safeHost:$port"
    }

    private fun Request.Builder.authorize(token: String): Request.Builder =
        header("Authorization", "Bearer $token")

    private fun Exception.readableMessage(): String {
        val text = message
        return if (text.isNullOrBlank()) this::class.java.simpleName else "${this::class.java.simpleName}: $text"
    }

    internal fun parseDevices(values: org.json.JSONArray?): List<AdminDevice> = values?.let { list ->
        List(list.length()) { index ->
            val o = list.getJSONObject(index)
            AdminDevice(o.optString("id"), o.optString("name"), o.optString("brand"), o.optString("model"),
                o.optLong("last_seen"), o.optBoolean("online"))
        }
    }.orEmpty()

    internal fun parsePassword(o: JSONObject): AdminPassword {
        val deviceIds = mutableListOf<String>()
        o.optJSONArray("device_ids")?.let { arr ->
            for (i in 0 until arr.length()) deviceIds.add(arr.optString(i))
        }
        val named = parseDevices(o.optJSONArray("devices")).associateBy { it.id }
        return AdminPassword(
            devices = deviceIds.map { named[it] ?: AdminDevice(it) },
            password = o.optString("password"),
            label = o.optString("label"),
            vkHash = o.optString("vk_hash"),
            ports = o.optString("ports"),
            maxDevices = o.optInt("max_devices", 1),
            deviceIds = deviceIds,
            subscriptionSlots = o.optJSONArray("subscription_slots")?.let { values ->
                List(values.length(), values::getString)
            }.orEmpty(),
            expiresAt = o.optLong("expires_at", 0L),
            isDeactivated = o.optBoolean("is_deactivated", false),
            downBytes = o.optLong("down_bytes", 0L),
            upBytes = o.optLong("up_bytes", 0L),
            activeDevices = o.optInt("active_devices", 0),
            diagKey = o.optString("diag_key", ""),
            rawPort = o.optInt("raw_port", 0),
            directPort = o.optInt("direct_port", 0),
            groupId = o.optString("group_id", ""),
            bindings = if (o.optBoolean("bindings_known", false)) {
                val multi = o.optJSONObject("bindings_multi")
                val single = o.optJSONObject("bindings")
                when {
                    multi != null -> buildMap<String, List<String>> {
                        val keys = multi.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val arr = multi.optJSONArray(key)
                            if (arr != null) {
                                val ids = buildList {
                                    for (i in 0 until arr.length()) {
                                        val v = arr.optString(i, "")
                                        if (v.isNotBlank()) add(v)
                                    }
                                }.distinct()
                                if (ids.isNotEmpty()) put(key, ids)
                            } else {
                                val v = multi.optString(key, "")
                                if (v.isNotBlank()) put(key, listOf(v))
                            }
                        }
                    }
                    single != null -> buildMap<String, List<String>> {
                        val keys = single.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val value = single.optString(key, "")
                            if (value.isNotBlank()) put(key, listOf(value))
                        }
                    }
                    else -> emptyMap()
                }
            } else null,
        )
    }

    private fun errorMessage(bodyText: String?, fallback: String): String {
        if (bodyText.isNullOrBlank()) return fallback
        return runCatching { JSONObject(bodyText).optString("error") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: fallback
    }

    suspend fun listPasswords(host: String, port: Int, adminPassword: String): Result<List<AdminPassword>> =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${baseUrl(host, port)}/admin/passwords")
                .authorize(adminPassword)
                .get()
                .build()
            executeCall(host, port, request) { resp ->
                val text = resp.body?.string()
                if (!resp.isSuccessful) {
                    Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
                } else {
                    val arr: JSONArray = JSONObject(text ?: "{}").optJSONArray("passwords") ?: JSONArray()
                    val list = (0 until arr.length()).map { parsePassword(arr.getJSONObject(it)) }
                    Result.Success(list)
                }
            }
        }

    suspend fun createPassword(
        host: String,
        port: Int,
        adminPassword: String,
        vkHash: String,
        days: Int,
        maxDevices: Int,
        label: String = "",
    ): Result<AdminPassword> = withContext(Dispatchers.IO) {
        val formBuilder = FormBody.Builder()
            .add("vk_hash", vkHash)
            .add("days", days.toString())
            .add("max_devices", maxDevices.toString())
        if (label.isNotBlank()) formBuilder.add("label", label)
        val request = Request.Builder()
            .url("${baseUrl(host, port)}/admin/passwords")
            .authorize(adminPassword)
            .post(formBuilder.build())
            .build()
        executeCall(host, port, request) { resp ->
            val text = resp.body?.string()
            if (!resp.isSuccessful) {
                Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
            } else {
                Result.Success(parsePassword(JSONObject(text ?: "{}")))
            }
        }
    }

    /**
     * Редактирование уже существующего пароля — обновляет только присланные
     * поля (label/vkHash/maxDevices/days), остальное на сервере не меняется.
     * null означает "не трогать это поле".
     */
    suspend fun updatePassword(
        host: String,
        port: Int,
        adminPassword: String,
        password: String,
        label: String? = null,
        vkHash: String? = null,
        maxDevices: Int? = null,
        days: Int? = null,
    ): Result<AdminPassword> = withContext(Dispatchers.IO) {
        val formBuilder = FormBody.Builder().add("password", password)
        label?.let { formBuilder.add("label", it) }
        vkHash?.let { formBuilder.add("vk_hash", it) }
        maxDevices?.let { formBuilder.add("max_devices", it.toString()) }
        days?.let { formBuilder.add("days", it.toString()) }
        val request = Request.Builder()
            .url("${baseUrl(host, port)}/admin/passwords/update")
            .authorize(adminPassword)
            .post(formBuilder.build())
            .build()
        executeCall(host, port, request) { resp ->
            val text = resp.body?.string()
            if (!resp.isSuccessful) {
                Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
            } else {
                Result.Success(parsePassword(JSONObject(text ?: "{}")))
            }
        }
    }

    private suspend fun postPasswordAction(
        host: String,
        port: Int,
        adminPassword: String,
        path: String,
        password: String,
    ): Result<AdminPassword> = withContext(Dispatchers.IO) {
        val formBody = FormBody.Builder().add("password", password).build()
        val request = Request.Builder()
            .url("${baseUrl(host, port)}$path")
            .authorize(adminPassword)
            .post(formBody)
            .build()
        executeCall(host, port, request) { resp ->
            val text = resp.body?.string()
            if (!resp.isSuccessful) {
                Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
            } else {
                Result.Success(parsePassword(JSONObject(text ?: "{}")))
            }
        }
    }

    suspend fun deactivatePassword(host: String, port: Int, adminPassword: String, password: String) =
        postPasswordAction(host, port, adminPassword, "/admin/passwords/deactivate", password)

    suspend fun activatePassword(host: String, port: Int, adminPassword: String, password: String) =
        postPasswordAction(host, port, adminPassword, "/admin/passwords/activate", password)

    /**
     * Открепить одно устройство от пароля (снимает WG-пир и освобождает слот
     * устройства, сам пароль остаётся активным). См. unbindDevices на сервере.
     */
    suspend fun unbindDevice(
        host: String,
        port: Int,
        adminPassword: String,
        password: String,
        deviceId: String,
    ): Result<AdminPassword> = withContext(Dispatchers.IO) {
        val formBody = FormBody.Builder()
            .add("password", password)
            .add("device_id", deviceId)
            .build()
        val request = Request.Builder()
            .url("${baseUrl(host, port)}/admin/passwords/unbind-device")
            .authorize(adminPassword)
            .post(formBody)
            .build()
        executeCall(host, port, request) { resp ->
            val text = resp.body?.string()
            if (!resp.isSuccessful) {
                Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
            } else {
                Result.Success(parsePassword(JSONObject(text ?: "{}")))
            }
        }
    }

    suspend fun deletePassword(host: String, port: Int, adminPassword: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val formBody = FormBody.Builder().add("password", password).build()
            val request = Request.Builder()
                .url("${baseUrl(host, port)}/admin/passwords/delete")
                .authorize(adminPassword)
                .post(formBody)
                .build()
            executeCall(host, port, request) { resp ->
                val text = resp.body?.string()
                if (!resp.isSuccessful) {
                    Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
                } else {
                    Result.Success(Unit)
                }
            }
        }

    /** JSON-запрос к разделам управления сервером (группы, правила, прокси); body = null — GET. */
    suspend fun manage(host: String, port: Int, adminPassword: String, path: String, body: JSONObject? = null): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url("${baseUrl(host, port)}$path").authorize(adminPassword)
            if (body == null) builder.get()
            else builder.post(body.toString().toRequestBody("application/json".toMediaType()))
            executeCall(host, port, builder.build()) { resp ->
                val text = resp.body?.string()
                when {
                    resp.code == 404 -> Result.Failure("Обновите MRTT на сервере: эта функция появилась в новой версии")
                    !resp.isSuccessful -> Result.Failure(errorMessage(text, "HTTP ${resp.code}"))
                    else -> Result.Success(JSONObject(text ?: "{}"))
                }
            }
        }
}
