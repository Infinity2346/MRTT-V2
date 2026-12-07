// SPDX-License-Identifier: GPL-3.0-only
package com.mrtt.client.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.mrtt.client.ManagedServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Потолок потоков серверной привязки; 0 в настройках значит «без ограничения». */
internal const val MAX_BINDING_WORKERS = 100

internal data class WorkerLimitState(
    /** ID аккаунта → лимит потоков. */
    val accounts: Map<String, Int> = emptyMap(),
    /** Пароль конфига → провайдер (vk/max) → лимит потоков. */
    val configs: Map<String, Map<String, Int>> = emptyMap(),
    /** Пароль конфига → сервис, который выбирает его ссылка (vk/max), пусто — не задан. */
    val defaults: Map<String, String> = emptyMap(),
)

private suspend fun limitsRequest(context: Context, server: ManagedServer, request: JSONObject): String =
    withContext(Dispatchers.IO) {
        ManagedServerSSH.connect(context, server).use { ssh ->
            val payload = request.toString().toByteArray()
            try { ssh.runRoot("/usr/local/bin/mrtt-server --worker-limits", payload) } finally { payload.fill(0) }
        }
    }

internal suspend fun loadWorkerLimits(context: Context, server: ManagedServer, passwords: List<String>): WorkerLimitState {
    val reply = JSONObject(limitsRequest(context, server, JSONObject().put("op", "get").put("passwords", JSONArray(passwords))))
    fun JSONObject.ints() = keys().asSequence().associateWith { getInt(it) }
    val configs = reply.optJSONArray("configs") ?: JSONArray()
    val defaults = reply.optJSONArray("defaults") ?: JSONArray()
    return WorkerLimitState(
        defaults = passwords.indices.associate { passwords[it] to defaults.optString(it) },
        accounts = reply.optJSONObject("accounts")?.ints().orEmpty(),
        configs = passwords.indices.associate { passwords[it] to (configs.optJSONObject(it)?.ints().orEmpty()) },
    )
}

internal suspend fun setAccountWorkerLimit(context: Context, server: ManagedServer, account: String, workers: Int) {
    limitsRequest(context, server, JSONObject().put("op", "account").put("account", account).put("workers", workers.limitValue()))
}

internal suspend fun setConfigWorkerLimit(context: Context, server: ManagedServer, password: String, provider: String, workers: Int) {
    limitsRequest(context, server, JSONObject().put("op", "config").put("password", password)
        .put("provider", provider).put("workers", workers.limitValue()))
}

internal suspend fun setConfigDefaultProvider(context: Context, server: ManagedServer, password: String, provider: String) {
    limitsRequest(context, server, JSONObject().put("op", "default").put("password", password).put("provider", provider))
}

/** 100 и выше хранится как «без ограничения». */
private fun Int.limitValue() = if (this <= 0 || this >= MAX_BINDING_WORKERS) 0 else this

/** Ползунок лимита потоков шагом 10: 100 значит «без ограничения». */
@Composable
internal fun WorkerLimitSlider(title: String, workers: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    val shown = if (workers <= 0) MAX_BINDING_WORKERS else workers
    var position by remember(shown) { mutableFloatStateOf(shown.toFloat()) }
    val rounded = ((position / 10f).roundToInt() * 10).coerceIn(10, MAX_BINDING_WORKERS)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth()) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(if (rounded >= MAX_BINDING_WORKERS) "$rounded (макс.)" else rounded.toString(),
                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = position,
            onValueChange = { position = it },
            onValueChangeFinished = { if (rounded != shown) onChange(rounded) },
            valueRange = 10f..MAX_BINDING_WORKERS.toFloat(),
            steps = 8,
            enabled = enabled,
        )
    }
}
