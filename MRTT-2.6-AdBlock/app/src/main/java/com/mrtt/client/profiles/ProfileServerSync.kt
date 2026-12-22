package com.mrtt.client

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Легковесная синхронизация конфигурации VK/MAX с сервером (~150 байт через /api/profile/status).
 * Работает даже когда VPN выключен или пользователь был офлайн и только что открыл приложение:
 * при смене VK <-> MAX на сервере привязка на устройстве пользователя обновляется автоматически.
 */
internal object ProfileServerSync {
    private val formType = "application/x-www-form-urlencoded".toMediaType()
    @Volatile
    private var foregroundJob: Job? = null

    fun startForegroundSync(context: Context) {
        val app = context.applicationContext
        if (foregroundJob?.isActive == true) return
        foregroundJob = TunnelManager.scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { syncAllProfiles(app) }
                delay(25_000L)
            }
        }
    }

    fun stopForegroundSync() {
        foregroundJob?.cancel()
        foregroundJob = null
    }

    suspend fun syncProfileById(context: Context, profileId: String, timeoutMs: Long = 1_800L): Boolean {
        if (profileId.isBlank()) return false
        val app = context.applicationContext
        val profile = runCatching { ProfilesStore(app).getProfileOnce(profileId) }.getOrNull() ?: return false
        return withTimeoutOrNull(timeoutMs) {
            syncProfile(app, profile)
        } ?: false
    }

    suspend fun syncAllProfiles(context: Context) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val list = runCatching { ProfilesStore(app).profiles.first() }.getOrNull().orEmpty()
        val eligible = list.filter { it.password.isNotBlank() && it.serverAccess.isNotBlank() }
        if (eligible.isEmpty()) return@withContext
        coroutineScope {
            for (profile in eligible) {
                launch {
                    runCatching { syncProfile(app, profile) }
                }
            }
        }
    }

    private suspend fun syncProfile(context: Context, profile: ConnectionProfile): Boolean = withContext(Dispatchers.IO) {
        try {
            val access = runCatching { JSONObject(profile.serverAccess) }.getOrNull() ?: return@withContext false
            val pin = access.optString("pin").takeIf { it.startsWith("sha256/") } ?: return@withContext false
            val port = access.optInt("bp", BINDING_PORT).takeIf { it in 1..65535 } ?: BINDING_PORT
            val host = PeerAddress.host(profile.peer).removeSurrounding("[", "]")
            if (host.isBlank()) return@withContext false
            val address = if (':' in host) "[$host]" else host
            val endpoint = "https://$address:$port"
            val client = AdminApiClient.pinnedClient(host, port, pin)

            val challengeReq = Request.Builder()
                .url("$endpoint/api/profile/challenge")
                .post("".toRequestBody(formType))
                .build()
            val nonce = client.newCall(challengeReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                JSONObject(resp.body?.string().orEmpty()).optString("nonce")
            }
            if (nonce.isBlank()) return@withContext false

            val deviceId = "sync"
            val body = proofBody("status", profile.password, deviceId, nonce)
            val statusReq = Request.Builder()
                .url("$endpoint/api/profile/status")
                .post(body.toRequestBody(formType))
                .build()
            val statusJson = client.newCall(statusReq).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext false
                JSONObject(resp.body?.string().orEmpty())
            }

            val provider = statusJson.optString("provider").takeIf { it == "vk" || it == "max" || it == "ok" || it == "both" }.orEmpty()
            val boundArr = statusJson.optJSONArray("bound_providers")
            val boundList = if (boundArr != null) {
                (0 until boundArr.length()).mapNotNull { i ->
                    boundArr.optString(i).takeIf { it == "vk" || it == "max" || it == "ok" }
                }
            } else {
                emptyList()
            }
            if (provider.isEmpty() && boundList.isEmpty()) return@withContext false

            val changed = TurnBindings(context).syncFromServer(profile.id, provider, boundList)
            if (changed) {
                TunnelManager.onProfileProviderSynced(context, profile.id, provider.ifEmpty { boundList.first() })
            }
            changed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun proofBody(action: String, password: String, deviceId: String, nonce: String): String {
        val idHash = MessageDigest.getInstance("SHA-256")
            .digest(("WDTT-PROFILE-ID-v1\u0000" + password).toByteArray(Charsets.UTF_8))
        val keyId = idHash.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val proof = mac.doFinal("$action\n$deviceId\n$nonce".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "device_id=${URLEncoder.encode(deviceId, "UTF-8")}" +
            "&nonce=${URLEncoder.encode(nonce, "UTF-8")}" +
            "&key_id=$keyId&proof=$proof"
    }
}
