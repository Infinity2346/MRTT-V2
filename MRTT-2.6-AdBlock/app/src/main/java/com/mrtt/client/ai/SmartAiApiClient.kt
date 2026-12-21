package com.mrtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

data class AiApiPreset(
    val id: String,
    val title: String,
    val group: String,
    val baseUrl: String,
    val defaultModels: List<String>,
)

data class AiApiProviderConfig(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val presetId: String = "custom",
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val availableModels: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("preset_id", presetId)
        .put("base_url", baseUrl)
        .put("api_key", apiKey)
        .put("model", model)
        .put("models", JSONArray().apply { availableModels.forEach { put(it) } })

    companion object {
        fun fromJson(o: JSONObject): AiApiProviderConfig {
            val modelsArr = o.optJSONArray("models")
            val models = buildList {
                if (modelsArr != null) {
                    for (i in 0 until modelsArr.length()) {
                        val m = modelsArr.optString(i).trim()
                        if (m.isNotEmpty()) add(m)
                    }
                }
            }
            return AiApiProviderConfig(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString().take(8) },
                name = o.optString("name", "API"),
                presetId = o.optString("preset_id", "custom"),
                baseUrl = o.optString("base_url", "").trimEnd('/'),
                apiKey = o.optString("api_key", ""),
                model = o.optString("model", ""),
                availableModels = models,
            )
        }
    }
}

/**
 * Клиент внешних OpenAI-совместимых API (NVIDIA NIM, OpenMinds, DeepSeek, Qwen,
 * Zhipu GLM, Moonshot Kimi, SiliconFlow, OpenRouter и любые кастомные endpoint'ы).
 * Поддерживает SSE-стриминг и автоматический fallback через активный MRTT-туннель.
 */
internal object SmartAiApiClient {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val THINK_REGEX = Regex("""<think>.*?</think>\s*""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    val PRESETS: List<AiApiPreset> = listOf(
        AiApiPreset(
            id = "nvidia",
            title = "NVIDIA NIM",
            group = "NVIDIA",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            defaultModels = listOf(
                "meta/llama-4-maverick-17b-128e-instruct",
                "meta/llama-4-scout-17b-16e-instruct",
                "deepseek-ai/deepseek-v3.2",
                "deepseek-ai/deepseek-r1",
                "qwen/qwen3-235b-a22b",
                "qwen/qwen2.5-coder-32b-instruct",
                "nvidia/llama-3.3-nemotron-super-49b-v1",
                "nvidia/llama-3.1-nemotron-ultra-253b-v1",
                "moonshotai/kimi-k2-instruct",
                "google/gemma-3-27b-it",
                "mistralai/mistral-large-2-instruct",
            ),
        ),
        AiApiPreset(
            id = "openminds",
            title = "OpenMinds One",
            group = "OpenAI-API",
            baseUrl = "https://openminds.one/v1",
            defaultModels = listOf(
                "gpt-6",
                "gpt-6-astra",
                "gpt-6.3-astra",
                "gpt-6.2-sol",
                "gpt-6.2-astra",
                "gpt-6.1-terra",
                "gpt-6.1-sol",
                "gpt-6-sol",
                "gpt-6-luna",
                "gpt-5.6",
                "gpt-5.6-sol",
                "gpt-5.6-terra",
                "gpt-5.6-luna",
                "gpt-5.5",
                "gpt-5.4",
                "gpt-5.4-mini",
                "gpt-5.3-codex-spark",
                "gpt-5.2",
                "codex-mini-latest",
            ),
        ),
        AiApiPreset(
            id = "deepseek",
            title = "DeepSeek",
            group = "Китай",
            baseUrl = "https://api.deepseek.com/v1",
            defaultModels = listOf("deepseek-chat", "deepseek-reasoner"),
        ),
        AiApiPreset(
            id = "qwen",
            title = "Qwen (Alibaba)",
            group = "Китай",
            baseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
            defaultModels = listOf("qwen-plus", "qwen-max", "qwen-turbo"),
        ),
        AiApiPreset(
            id = "zhipu",
            title = "Zhipu GLM",
            group = "Китай",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModels = listOf("glm-4-plus", "glm-4-flash"),
        ),
        AiApiPreset(
            id = "kimi",
            title = "Moonshot Kimi",
            group = "Китай",
            baseUrl = "https://api.moonshot.cn/v1",
            defaultModels = listOf("moonshot-v1-8k", "moonshot-v1-32k"),
        ),
        AiApiPreset(
            id = "siliconflow",
            title = "SiliconFlow",
            group = "Китай",
            baseUrl = "https://api.siliconflow.cn/v1",
            defaultModels = listOf("Qwen/Qwen2.5-72B-Instruct", "deepseek-ai/DeepSeek-V3"),
        ),
        AiApiPreset(
            id = "openrouter",
            title = "OpenRouter",
            group = "Глобальный",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModels = listOf("openai/gpt-4o-mini", "deepseek/deepseek-chat", "anthropic/claude-3.5-sonnet"),
        ),
        AiApiPreset(
            id = "custom",
            title = "Свой API",
            group = "Свой",
            baseUrl = "",
            defaultModels = emptyList(),
        ),
    )

    /**
     * Импортирует JSON-конфиг формата OpenCode (`{"provider":{"openai":{"options":{"baseURL","apiKey"},"models":{...}}}}`)
     * или простой JSON (`{"baseURL","apiKey","model"}`).
     */
    fun parseConfigJson(raw: String, customName: String = ""): AiApiProviderConfig? = runCatching {
        val root = JSONObject(raw.trim())
        val providerObj = root.optJSONObject("provider")
        if (providerObj != null) {
            val firstKey = providerObj.keys().asSequence().firstOrNull() ?: return@runCatching null
            val entry = providerObj.getJSONObject(firstKey)
            val opts = entry.optJSONObject("options") ?: JSONObject()
            val baseUrl = opts.optString("baseURL").ifBlank { opts.optString("base_url") }.trim().trimEnd('/')
            val apiKey = opts.optString("apiKey").ifBlank { opts.optString("api_key") }.trim()
            val modelsObj = entry.optJSONObject("models")
            val models = buildList {
                if (modelsObj != null) {
                    val it = modelsObj.keys()
                    while (it.hasNext()) add(it.next())
                }
            }
            if (baseUrl.isBlank() || apiKey.isBlank()) return@runCatching null
            val preset = PRESETS.firstOrNull { baseUrl.contains(it.baseUrl.removePrefix("https://"), ignoreCase = true) }
            val name = customName.ifBlank { preset?.title ?: firstKey.replaceFirstChar { it.uppercase() } }
            return@runCatching AiApiProviderConfig(
                name = name,
                presetId = preset?.id ?: "custom",
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = models.firstOrNull().orEmpty(),
                availableModels = models,
            )
        }
        val baseUrl = root.optString("baseURL").ifBlank { root.optString("base_url") }.trim().trimEnd('/')
        val apiKey = root.optString("apiKey").ifBlank { root.optString("api_key") }.trim()
        val model = root.optString("model").trim()
        if (baseUrl.isBlank() || apiKey.isBlank()) return@runCatching null
        AiApiProviderConfig(
            name = customName.ifBlank { "Custom API" },
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            availableModels = listOfNotNull(model.takeIf { it.isNotBlank() }),
        )
    }.getOrNull()

    private fun buildClient(proxy: TunnelProxyConfig?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
        if (proxy != null) {
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && !proxy.password.isNullOrEmpty()) {
                val cred = Credentials.basic(proxy.username.orEmpty(), proxy.password)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", cred).build()
                }
            }
        }
        return builder.build()
    }

    /** Загружает актуальный список моделей с GET <baseUrl>/models (напрямую или через MRTT-туннель). */
    suspend fun fetchLiveModels(baseUrl: String, apiKey: String): Result<List<String>> = withContext(Dispatchers.IO) {
        val direct = runFetchModels(baseUrl, apiKey, null)
        if (direct.isSuccess) return@withContext direct
        val proxy = TunnelProxy.current() ?: return@withContext direct
        runFetchModels(baseUrl, apiKey, proxy)
    }

    private fun runFetchModels(baseUrl: String, apiKey: String, proxy: TunnelProxyConfig?): Result<List<String>> {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank() || apiKey.isBlank()) {
            return Result.failure(IllegalArgumentException("Укажите Base URL и API ключ"))
        }
        val url = if (base.endsWith("/models")) base else "$base/models"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .get()
            .build()
        return runCatching {
            buildClient(proxy).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body?.string().orEmpty()
                val data = JSONObject(body).optJSONArray("data") ?: error("Нет списка data")
                buildList {
                    for (i in 0 until data.length()) {
                        val id = data.optJSONObject(i)?.optString("id").orEmpty().trim()
                        if (id.isNotEmpty()) add(id)
                    }
                }.distinct().sorted()
            }
        }
    }

    suspend fun chatStream(
        provider: AiApiProviderConfig,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        onPartial: (String) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        val useResponsesFirst = provider.baseUrl.contains("openminds.one", ignoreCase = true) ||
            provider.presetId == "openminds"
        val direct = if (useResponsesFirst) {
            runResponsesApiStream(provider, null, systemPrompt, history, onPartial)
        } else {
            val r = runChatStream(provider, null, systemPrompt, history, onPartial)
            val errMsg = r.exceptionOrNull()?.message.orEmpty()
            if (r.isFailure && (errMsg.contains("HTTP 404") || errMsg.contains("responses", ignoreCase = true))) {
                runResponsesApiStream(provider, null, systemPrompt, history, onPartial)
            } else r
        }
        if (direct.isSuccess) return@withContext direct
        val proxy = TunnelProxy.current() ?: return@withContext direct
        if (useResponsesFirst) {
            runResponsesApiStream(provider, proxy, systemPrompt, history, onPartial)
        } else {
            val r = runChatStream(provider, proxy, systemPrompt, history, onPartial)
            val errMsg = r.exceptionOrNull()?.message.orEmpty()
            if (r.isFailure && (errMsg.contains("HTTP 404") || errMsg.contains("responses", ignoreCase = true))) {
                runResponsesApiStream(provider, proxy, systemPrompt, history, onPartial)
            } else r
        }
    }

    /** Поддержка OpenAI Responses API (`POST /v1/responses`), используемого OpenMinds One / Codex. */
    private fun runResponsesApiStream(
        provider: AiApiProviderConfig,
        proxy: TunnelProxyConfig?,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        onPartial: (String) -> Unit,
    ): Result<String> {
        val base = provider.baseUrl.trim().trimEnd('/')
        if (base.isBlank() || provider.apiKey.isBlank() || provider.model.isBlank()) {
            return Result.failure(IllegalArgumentException("Не заполнены Base URL, API ключ или модель"))
        }
        val url = when {
            base.endsWith("/responses") -> base
            base.endsWith("/chat/completions") -> base.removeSuffix("/chat/completions") + "/responses"
            else -> "$base/responses"
        }
        val inputArr = JSONArray().apply {
            for ((role, content) in history.takeLast(10)) {
                put(JSONObject().put("role", role).put("content", content))
            }
        }
        val payload = JSONObject()
            .put("model", provider.model)
            .put("instructions", systemPrompt)
            .put("input", inputArr)
            .put("store", false)
            .put("stream", true)

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${provider.apiKey.trim()}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return runCatching {
            val client = buildClient(proxy)
            val acc = StringBuilder()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty().take(240)
                    error("HTTP ${resp.code}: $errBody")
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.contains("application/json", ignoreCase = true)) {
                    val body = resp.body?.string().orEmpty()
                    val text = extractResponsesJsonText(body)
                    val cleaned = THINK_REGEX.replace(text, "").trim()
                    if (cleaned.isNotEmpty()) onPartial(cleaned)
                    return@runCatching cleaned.ifBlank { error("Пустой ответ Responses API") }
                }
                val reader = resp.body?.charStream()?.buffered() ?: error("Нет тела ответа")
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    val type = obj.optString("type")
                    val delta = when (type) {
                        "response.output_text.delta" -> obj.optString("delta")
                        "response.output_text.done" -> if (acc.isEmpty()) obj.optString("text") else ""
                        else -> obj.optString("delta").takeIf { type.contains("text.delta") }.orEmpty()
                    }
                    if (delta.isNotEmpty()) {
                        acc.append(delta)
                        val visible = THINK_REGEX.replace(acc.toString(), "").trimStart()
                        if (visible.isNotEmpty()) onPartial(visible)
                    }
                }
            }
            THINK_REGEX.replace(acc.toString(), "").trim().ifBlank { error("Пустой потоковый ответ Responses API") }
        }
    }

    internal fun extractResponsesJsonText(rawJson: String): String {
        val root = JSONObject(rawJson)
        root.optString("output_text").takeIf { it.isNotBlank() }?.let { return it }
        val output = root.optJSONArray("output") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            val content = item.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                val t = part.optString("text")
                if (t.isNotEmpty()) sb.append(t)
            }
        }
        return sb.toString()
    }

    private fun runChatStream(
        provider: AiApiProviderConfig,
        proxy: TunnelProxyConfig?,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        onPartial: (String) -> Unit,
    ): Result<String> {
        val base = provider.baseUrl.trim().trimEnd('/')
        if (base.isBlank() || provider.apiKey.isBlank() || provider.model.isBlank()) {
            return Result.failure(IllegalArgumentException("Не заполнены Base URL, API ключ или модель"))
        }
        val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        val messagesArr = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, content) in history.takeLast(10)) {
                put(JSONObject().put("role", role).put("content", content))
            }
        }
        val payload = JSONObject()
            .put("model", provider.model)
            .put("messages", messagesArr)
            .put("temperature", 0.6)
            .put("stream", true)
            .put("store", false)

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${provider.apiKey.trim()}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return runCatching {
            val client = buildClient(proxy)
            val acc = StringBuilder()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty().take(200)
                    error("HTTP ${resp.code}: $errBody")
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.contains("application/json", ignoreCase = true)) {
                    val body = resp.body?.string().orEmpty()
                    val text = JSONObject(body).optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content")
                        .orEmpty()
                    val cleaned = THINK_REGEX.replace(text, "").trim()
                    if (cleaned.isNotEmpty()) onPartial(cleaned)
                    return@runCatching cleaned.ifBlank { error("Пустой ответ API") }
                }
                val reader = resp.body?.charStream()?.buffered() ?: error("Нет тела ответа")
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val choices = runCatching { JSONObject(data).optJSONArray("choices") }.getOrNull() ?: continue
                    if (choices.length() == 0) continue
                    val delta = choices.getJSONObject(0)
                        .optJSONObject("delta")
                        ?.optString("content")
                        .orEmpty()
                    if (delta.isNotEmpty()) {
                        acc.append(delta)
                        val visible = THINK_REGEX.replace(acc.toString(), "").trimStart()
                        if (visible.isNotEmpty()) onPartial(visible)
                    }
                }
            }
            THINK_REGEX.replace(acc.toString(), "").trim().ifBlank { error("Пустой потоковый ответ API") }
        }
    }
}
