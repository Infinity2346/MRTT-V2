package com.mrtt.client

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * Локальный раннер нативного `libllama_server.so` (llama.cpp) на 127.0.0.1.
 * Позволяет запускать скачанную GGUF-модель (Qwen3 0.6B или любую пользовательскую)
 * прямо на телефоне без облака и отвечать на любые вопросы в чате.
 */
internal object LocalLlamaServer {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val THINK_BLOCK_REGEX = Regex("""<think>.*?</think>\s*""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    @Volatile private var process: Process? = null
    @Volatile private var activePort: Int = 0
    @Volatile private var activeModelPath: String = ""

    fun isRunning(): Boolean {
        val p = process ?: return false
        return runCatching { p.isAlive }.getOrDefault(false) && activePort > 0
    }

    fun binaryAvailable(context: Context): Boolean {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libllama_server.so")
        return bin.isFile && bin.canExecute()
    }

    suspend fun start(context: Context, modelFile: File, cpuThreads: Int): Boolean = withContext(Dispatchers.IO) {
        val bin = File(context.applicationInfo.nativeLibraryDir, "libllama_server.so")
        if (!bin.isFile || !bin.canExecute()) return@withContext false

        synchronized(lock) {
            if (isRunning() && activeModelPath == modelFile.absolutePath) return@withContext true
            stopLocked()
        }

        val port = runCatching { ServerSocket(0).use { it.localPort } }.getOrDefault(0)
        if (port !in 1024..65535) return@withContext false

        val threads = cpuThreads.coerceIn(2, 4).toString()
        val pb = ProcessBuilder(
            bin.absolutePath,
            "-m", modelFile.absolutePath,
            "--host", "127.0.0.1",
            "--port", port.toString(),
            "-t", threads,
            "-c", "1024",
            "-b", "256",
            "--no-webui",
        ).apply {
            environment()["LD_LIBRARY_PATH"] = context.applicationInfo.nativeLibraryDir
            redirectErrorStream(true)
        }

        val proc = runCatching { pb.start() }.getOrNull() ?: return@withContext false
        synchronized(lock) {
            process = proc
            activePort = port
            activeModelPath = modelFile.absolutePath
        }

        // Ждём готовности /health (до 30 секунд пока модель загружается в RAM).
        val healthReq = Request.Builder().url("http://127.0.0.1:$port/health").get().build()
        repeat(60) {
            if (!runCatching { proc.isAlive }.getOrDefault(false)) {
                stop()
                return@withContext false
            }
            val ok = runCatching {
                client.newCall(healthReq).execute().use { it.code == 200 }
            }.getOrDefault(false)
            if (ok) return@withContext true
            delay(500L)
        }
        stop()
        false
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    private fun stopLocked() {
        val p = process
        process = null
        activePort = 0
        activeModelPath = ""
        if (p != null) {
            runCatching { p.destroy() }
            runCatching { if (p.isAlive) p.destroyForcibly() }
        }
    }

    suspend fun chat(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 192,
    ): String? = withContext(Dispatchers.IO) {
        val port = activePort
        if (!isRunning() || port <= 0) return@withContext null

        val messagesArr = JSONArray().apply {
            // Отключаем скрытый цикл <think> у Qwen3 — ответы становятся в 5–10 раз быстрее!
            put(JSONObject().put("role", "system").put("content", "$systemPrompt\n/no_think"))
            for ((role, content) in history.takeLast(4)) {
                put(JSONObject().put("role", role).put("content", content))
            }
        }
        val payload = JSONObject()
            .put("messages", messagesArr)
            .put("max_tokens", maxTokens)
            .put("temperature", 0.5)
            .put("top_p", 0.85)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .put("stream", false)

        val req = Request.Builder()
            .url("http://127.0.0.1:$port/v1/chat/completions")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string() ?: return@runCatching null
                val choices = JSONObject(body).optJSONArray("choices") ?: return@runCatching null
                if (choices.length() == 0) return@runCatching null
                val raw = choices.getJSONObject(0)
                    .optJSONObject("message")
                    ?.optString("content")
                    .orEmpty()
                val cleaned = THINK_BLOCK_REGEX.replace(raw, "").trim()
                cleaned.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    /** Потоковый SSE-чат (stream: true) — слова появляются в интерфейсе через ~0.2с по мере генерации. */
    suspend fun chatStream(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        maxTokens: Int = 192,
        onPartial: (String) -> Unit,
    ): String? = withContext(Dispatchers.IO) {
        val port = activePort
        if (!isRunning() || port <= 0) return@withContext null

        val messagesArr = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", "$systemPrompt\n/no_think"))
            for ((role, content) in history.takeLast(4)) {
                put(JSONObject().put("role", role).put("content", content))
            }
        }
        val payload = JSONObject()
            .put("messages", messagesArr)
            .put("max_tokens", maxTokens)
            .put("temperature", 0.5)
            .put("top_p", 0.85)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .put("stream", true)

        val req = Request.Builder()
            .url("http://127.0.0.1:$port/v1/chat/completions")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        runCatching {
            val acc = StringBuilder()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val reader = resp.body?.charStream()?.buffered() ?: return@runCatching null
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
                        val visible = THINK_BLOCK_REGEX.replace(acc.toString(), "").trimStart()
                        if (visible.isNotEmpty()) onPartial(visible)
                    }
                }
            }
            THINK_BLOCK_REGEX.replace(acc.toString(), "").trim().takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
