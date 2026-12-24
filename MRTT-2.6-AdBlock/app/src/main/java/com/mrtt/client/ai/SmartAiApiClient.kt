package com.mrtt.client

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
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
                "meta/llama-4-scout-17b-16e-instruct",
                "meta/llama-4-maverick-17b-128e-instruct",
                "google/gemma-3-27b-it",
                "mistralai/mistral-small-24b-instruct",
                "qwen/qwen2.5-coder-32b-instruct",
                "nvidia/llama-3.3-nemotron-super-49b-v1",
                "deepseek-ai/deepseek-v3.2",
                "moonshotai/kimi-k2-instruct",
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

    private val sharedPool = ConnectionPool(8, 3, TimeUnit.MINUTES)
    private val directClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedPool)
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private data class CachedProxyClient(val key: String, val client: OkHttpClient)

    @Volatile private var cachedProxyClient: CachedProxyClient? = null

    private fun getClient(proxy: TunnelProxyConfig?): OkHttpClient {
        if (proxy == null) return directClient
        // Include the password hash so rotated proxy credentials cannot reuse a stale client.
        val key = proxy.cacheKey
        cachedProxyClient?.takeIf { it.key == key }?.let { return it.client }
        val builder = OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .proxy(proxy.toJavaProxy())
        if (proxy.type == Proxy.Type.HTTP && !proxy.password.isNullOrEmpty()) {
            val cred = Credentials.basic(proxy.username.orEmpty(), proxy.password)
            builder.proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder().header("Proxy-Authorization", cred).build()
            }
        }
        return builder.build().also { client ->
            cachedProxyClient = CachedProxyClient(key, client)
        }
    }

    internal fun useResponsesApi(baseUrl: String, presetId: String): Boolean =
        baseUrl.contains("openminds.one", ignoreCase = true) || presetId == "openminds"

    internal fun buildApiUrl(baseUrl: String, endpoint: String): String {
        val base = baseUrl.trim().trimEnd('/')
        val root = when {
            base.endsWith("/chat/completions") -> base.removeSuffix("/chat/completions")
            base.endsWith("/responses") -> base.removeSuffix("/responses")
            base.endsWith("/models") -> base.removeSuffix("/models")
            else -> base
        }
        return "$root/$endpoint"
    }

    private val NON_CHAT_MODEL_MARKERS = listOf(
        "embed", "rerank", "bge-", "clip", "whisper", "tts", "asr", "audio", "speech",
        "diffusion", "flux", "sdxl", "imagen", "dall-e", "guard", "reward", "moderation",
        "parse", "ocr", "vision-only", "retriever", "nemoretriever", "kosmos", "paligemma",
        "deplot", "vila", "neva", "fuyu", "codellama-70b-python",
    )

    private fun isLikelyChatModel(id: String): Boolean {
        val low = id.lowercase()
        if (NON_CHAT_MODEL_MARKERS.any { low.contains(it) }) return false
        return true
    }

    /**
     * Загружает список моделей с GET <baseUrl>/models, отфильтровывает не-чатовые модели,
     * параллельно тестирует кандидатов (короткий запрос 4 токена, таймаут 3.5с) и возвращает
     * ТОЛЬКО реально отвечающие модели, отсортированные от самой быстрой к более медленной!
     */
    suspend fun fetchLiveModels(
        baseUrl: String,
        apiKey: String,
        presetId: String = "custom",
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        val proxy = TunnelProxy.current()
        // Если MRTT VPN активен — сначала идём через туннель, чтобы не ждать таймаут прямого канала под белыми списками!
        val rawRes: Result<List<String>>
        val modelsProxy: TunnelProxyConfig?
        if (proxy != null) {
            val viaProxy = runFetchModels(baseUrl, apiKey, proxy)
            if (viaProxy.isSuccess) {
                rawRes = viaProxy
                modelsProxy = proxy
            } else {
                rawRes = runFetchModels(baseUrl, apiKey, null)
                modelsProxy = null
            }
        } else {
            rawRes = runFetchModels(baseUrl, apiKey, null)
            modelsProxy = null
        }
        val allIds = rawRes.getOrElse { return@withContext Result.failure(it) }
        val chatCandidates = allIds.filter { isLikelyChatModel(it) }
        if (chatCandidates.isEmpty()) return@withContext Result.success(emptyList())

        // Сначала проверяем популярные/быстрые чат-модели (до 24 штук параллельно) и оставляем ТОЛЬКО реально отвечающие!
        val prioritized = chatCandidates.sortedBy { id ->
            val l = id.lowercase()
            when {
                l.contains("scout") || l.contains("mini") || l.contains("flash") || l.contains("small") || l.contains("8b") || l.contains("7b") -> 0
                l.contains("maverick") || l.contains("gemma-3") || l.contains("qwen") || l.contains("deepseek") || l.contains("gpt-6") || l.contains("gpt-5") -> 1
                l.contains("llama-4") || l.contains("llama-3") || l.contains("mistral") || l.contains("kimi") || l.contains("nemotron") -> 2
                else -> 3
            }
        }.take(24)

        val useResponses = useResponsesApi(baseUrl, presetId)
        val probeClient = getClient(modelsProxy).newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()

        val verified = coroutineScope {
            prioritized.map { modelId ->
                async {
                    val ms = probeSingleModel(probeClient, baseUrl, apiKey, modelId, useResponses)
                    if (ms > 0) modelId to ms else null
                }
            }.awaitAll().filterNotNull().sortedBy { it.second }.map { it.first }
        }
        Result.success(verified)
    }

    private fun probeSingleModel(
        client: OkHttpClient,
        baseUrl: String,
        apiKey: String,
        modelId: String,
        useResponses: Boolean,
    ): Long {
        val url = buildApiUrl(baseUrl, if (useResponses) "responses" else "chat/completions")
        val bodyJson = if (useResponses) {
            JSONObject()
                .put("model", modelId)
                .put("input", "ok")
                .put("max_output_tokens", 8)
                .put("store", false)
                .put("stream", false)
        } else {
            JSONObject()
                .put("model", modelId)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
                .put("max_tokens", 6)
                .put("stream", false)
                .put("chat_template_kwargs", JSONObject().put("thinking", false).put("enable_thinking", false))
        }
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .build()
        val t0 = System.nanoTime()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching -1L
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) return@runCatching -1L
                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            }
        }.getOrDefault(-1L)
    }

    private fun runFetchModels(baseUrl: String, apiKey: String, proxy: TunnelProxyConfig?): Result<List<String>> {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank() || apiKey.isBlank()) {
            return Result.failure(IllegalArgumentException("Укажите Base URL и API ключ"))
        }
        val url = buildApiUrl(base, "models")
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .get()
            .build()
        return runCatching {
            getClient(proxy).newCall(req).execute().use { resp ->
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
        val useResponsesFirst = useResponsesApi(provider.baseUrl, provider.presetId)
        val proxy = TunnelProxy.current()
        // Если MRTT-туннель активен, идём сразу через него (без 10-секундного ожидания прямого таймаута под белыми списками!).
        val first = runProviderStream(provider, proxy, useResponsesFirst, systemPrompt, history, onPartial)
        if (first.isSuccess || proxy == null) return@withContext first
        // Try the direct channel only when the tunnel path failed.
        runProviderStream(provider, null, useResponsesFirst, systemPrompt, history, onPartial)
    }

    private fun runProviderStream(
        provider: AiApiProviderConfig,
        proxy: TunnelProxyConfig?,
        useResponsesFirst: Boolean,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        onPartial: (String) -> Unit,
    ): Result<String> {
        if (useResponsesFirst) {
            return runResponsesApiStream(provider, proxy, systemPrompt, history, onPartial)
        }
        val r = runChatStream(provider, proxy, systemPrompt, history, onPartial)
        val errMsg = r.exceptionOrNull()?.message.orEmpty()
        if (r.isFailure && (errMsg.contains("HTTP 404") || errMsg.contains("responses", ignoreCase = true))) {
            return runResponsesApiStream(provider, proxy, systemPrompt, history, onPartial)
        }
        return r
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
        val url = buildApiUrl(base, "responses")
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
            val client = getClient(proxy)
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
        val url = buildApiUrl(base, "chat/completions")
        val messagesArr = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((role, content) in history.takeLast(10)) {
                put(JSONObject().put("role", role).put("content", content))
            }
        }
        val payload = JSONObject()
            .put("model", provider.model)
            .put("messages", messagesArr)
            .put("max_tokens", 512)
            .put("temperature", 0.5)
            .put("stream", true)
            .put("store", false)
            .put("chat_template_kwargs", JSONObject().put("thinking", false).put("enable_thinking", false))

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${provider.apiKey.trim()}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        return runCatching {
            val client = getClient(proxy)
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
