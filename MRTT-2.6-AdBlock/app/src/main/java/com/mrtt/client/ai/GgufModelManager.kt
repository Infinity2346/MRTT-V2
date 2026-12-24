package com.mrtt.client

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit

/**
 * Менеджер локальной модели Qwen3 0.6B (GGUF):
 * - потоковое скачивание больших GGUF-файлов через OkHttp + [TunnelProxy]
 *   (без лимита 2/128 МБ, с докачкой Range, зеркалами и мгновенной отменой);
 * - проверка бинарного заголовка GGUF v2/v3;
 * - загрузка в память (mmap / опциональный JNI `libmrtt_llama.so`) с контролем RAM;
 * - выгрузка из RAM, остановка и удаление файла модели.
 */
internal object GgufModelManager {
    private const val DEFAULT_MODEL_ID = "Qwen3-0.6B-Q4_K_M"
    private const val DEFAULT_MODEL_FILE_NAME = "Qwen3-0.6B-Q4_K_M.gguf"
    private val DEFAULT_MODEL_URLS = listOf(
        "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
        "https://hf-mirror.com/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
        "https://huggingface.co/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
        "https://hf-mirror.com/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(AiModelStatus(modelId = DEFAULT_MODEL_ID, fileName = DEFAULT_MODEL_FILE_NAME))
    val status: StateFlow<AiModelStatus> = _status.asStateFlow()

    @Volatile private var activeModelId: String = DEFAULT_MODEL_ID
    @Volatile private var activeFileName: String = DEFAULT_MODEL_FILE_NAME
    @Volatile private var activeUrls: List<String> = DEFAULT_MODEL_URLS
    @Volatile private var downloadJob: Job? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var mappedBuffer: MappedByteBuffer? = null
    @Volatile private var mappedChannel: FileChannel? = null
    @Volatile private var mappedFile: RandomAccessFile? = null
    @Volatile private var nativeLoaded: Boolean = false

    fun configureModel(context: Context, customUrl: String, customName: String = "") {
        val cleanUrl = customUrl.trim()
        if (cleanUrl.isBlank()) {
            activeModelId = DEFAULT_MODEL_ID
            activeFileName = DEFAULT_MODEL_FILE_NAME
            activeUrls = DEFAULT_MODEL_URLS
        } else {
            val derivedName = customName.trim().ifBlank {
                cleanUrl.substringBefore('?').substringAfterLast('/').removeSuffix(".gguf")
                    .ifBlank { "custom-model" }
            }
            val safeStem = derivedName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "custom-model" }
            activeModelId = derivedName.take(64)
            activeFileName = if (safeStem.endsWith(".gguf", ignoreCase = true)) safeStem else "$safeStem.gguf"
            activeUrls = buildList {
                add(cleanUrl)
                if (cleanUrl.startsWith("https://huggingface.co/", ignoreCase = true)) {
                    add(cleanUrl.replaceFirst("https://huggingface.co/", "https://hf-mirror.com/", ignoreCase = true))
                }
            }
        }
        unloadInternal()
        refreshState(context)
    }

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "smart_ai/models"), activeFileName)

    fun refreshState(context: Context) {
        if (downloadJob?.isActive == true) return
        val file = modelFile(context)
        if (!file.isFile || file.length() < 64L) {
            _status.value = AiModelStatus(
                phase = AiModelPhase.NOT_DOWNLOADED,
                modelId = activeModelId,
                fileName = activeFileName,
            )
            return
        }
        val meta = runCatching { parseGgufHeader(file) }.getOrNull()
        val isActive = mappedBuffer != null || nativeLoaded
        _status.value = AiModelStatus(
            phase = if (isActive) AiModelPhase.ACTIVE else AiModelPhase.DOWNLOADED,
            modelId = activeModelId,
            fileName = activeFileName,
            downloadedBytes = file.length(),
            totalBytes = file.length(),
            ramUsageMb = if (isActive) ((file.length() / (1024L * 1024L)).toInt().coerceAtLeast(16)) else 0,
            nativeLlamaLoaded = nativeLoaded,
            metadata = meta,
        )
    }

    private fun buildDownloadClient(proxy: TunnelProxyConfig?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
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
        return builder.build()
    }

    fun startDownload(context: Context, onLog: (AiLogCategory, String, String) -> Unit = { _, _, _ -> }) {
        if (downloadJob?.isActive == true) return
        val appCtx = context.applicationContext
        downloadJob = scope.launch {
            val target = modelFile(appCtx)
            target.parentFile?.mkdirs()
            val modelId = activeModelId
            val fileName = activeFileName
            val urls = activeUrls
            val part = File(target.parentFile, "$fileName.part")
            val proxy = TunnelProxy.current()
            val routeLabel = if (proxy != null) "через MRTT VPN" else "напрямую"

            _status.value = _status.value.copy(
                phase = AiModelPhase.DOWNLOADING,
                modelId = modelId,
                fileName = fileName,
                downloadedBytes = if (part.isFile) part.length() else 0L,
                totalBytes = 0L,
                speedBytesPerSec = 0L,
                error = "",
            )
            onLog(AiLogCategory.SYSTEM, "Начата загрузка модели $modelId (GGUF)", "Маршрут: $routeLabel")

            // При активном MRTT VPN сначала идём через туннель (huggingface.co в РФ
            // часто блокируется), затем резервно напрямую; без VPN — напрямую.
            val routes = if (proxy != null) listOf(proxy, null) else listOf(null)
            var lastError: Exception? = null

            for (rawUrl in urls) {
                for (routeProxy in routes) {
                    try {
                        val client = buildDownloadClient(routeProxy)
                        downloadSingleUrl(client, rawUrl, part)
                        val meta = parseGgufHeader(part)
                        target.parentFile?.mkdirs()
                        if (target.exists()) target.delete()
                        check(part.renameTo(target)) { "Не удалось сохранить файл модели" }
                        _status.value = AiModelStatus(
                            phase = AiModelPhase.DOWNLOADED,
                            modelId = modelId,
                            fileName = fileName,
                            downloadedBytes = target.length(),
                            totalBytes = target.length(),
                            metadata = meta,
                        )
                        onLog(
                            AiLogCategory.SYSTEM,
                            "Модель $modelId загружена (${target.length() / (1024 * 1024)} МБ)",
                            "GGUF v${meta.version}, тензоров: ${meta.tensorCount}, маршрут: ${if (routeProxy != null) "MRTT VPN" else "напрямую"}",
                        )
                        return@launch
                    } catch (e: CancellationException) {
                        _status.value = _status.value.copy(
                            phase = if (target.isFile) AiModelPhase.DOWNLOADED else AiModelPhase.STOPPED,
                            speedBytesPerSec = 0L,
                            error = "",
                        )
                        onLog(AiLogCategory.SYSTEM, "Загрузка модели остановлена пользователем", "")
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        if (e is ConnectException && routeProxy != null) {
                            TunnelProxy.invalidate()
                        }
                        // Если повреждён заголовок GGUF — удаляем битый .part перед следующим зеркалом.
                        if (e is IllegalStateException && e.message?.contains("GGUF") == true) {
                            runCatching { part.delete() }
                        }
                    }
                }
            }

            val rawMsg = lastError?.message ?: "Не удалось скачать GGUF-файл"
            val hint = if ((lastError is ConnectException || lastError is SocketTimeoutException || rawMsg.contains("Failed to connect")) && !TunnelManager.running.value) {
                " — подключитесь к MRTT VPN и повторите загрузку"
            } else ""
            val finalMsg = rawMsg + hint
            _status.value = _status.value.copy(
                phase = AiModelPhase.ERROR,
                speedBytesPerSec = 0L,
                error = finalMsg,
            )
            onLog(AiLogCategory.ERROR, "Ошибка загрузки модели $modelId", finalMsg)
        }
    }

    private fun downloadSingleUrl(client: OkHttpClient, rawUrl: String, dest: File) {
        dest.parentFile?.mkdirs()
        val existingBytes = if (dest.isFile && dest.length() > 0L) dest.length() else 0L
        val reqBuilder = Request.Builder()
            .url(rawUrl)
            .header("User-Agent", "MRTT-SmartAI/2.6")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }
        val call = client.newCall(reqBuilder.build())
        activeCall = call
        try {
            call.execute().use { resp ->
                if (resp.code == 416) {
                    // Файл уже полностью скачан (проверим GGUF-заголовок выше).
                    return
                }
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} при загрузке $rawUrl")
                }
                val append = resp.code == 206 && existingBytes > 0L
                val body = resp.body ?: throw IOException("Пустой ответ сервера")
                val contentLen = body.contentLength().coerceAtLeast(0L)
                val baseOffset = if (append) existingBytes else 0L
                val total = if (contentLen > 0L) baseOffset + contentLen else 0L

                var copied = baseOffset
                val startedAt = System.currentTimeMillis()
                var lastEmitAt = startedAt

                dest.parentFile?.mkdirs()
                body.byteStream().use { input ->
                    FileOutputStream(dest, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted || call.isCanceled()) {
                                throw CancellationException("Cancelled")
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            copied += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= 250L) {
                                val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                                val sessionBytes = (copied - baseOffset).coerceAtLeast(0L)
                                _status.value = _status.value.copy(
                                    phase = AiModelPhase.DOWNLOADING,
                                    downloadedBytes = copied,
                                    totalBytes = total,
                                    speedBytesPerSec = (sessionBytes / elapsedSec).toLong(),
                                )
                                lastEmitAt = now
                            }
                        }
                    }
                }
                check(copied >= 1024L * 1024L) { "Файл модели слишком мал ($copied байт)" }
            }
        } finally {
            if (activeCall === call) activeCall = null
        }
    }

    fun stopOrCancel() {
        runCatching { activeCall?.cancel() }
        activeCall = null
        downloadJob?.cancel()
        downloadJob = null
        unload()
    }

    suspend fun loadModel(
        context: Context,
        maxRamMb: Int,
        cpuThreads: Int = 2,
        onLog: (AiLogCategory, String, String) -> Unit = { _, _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val file = modelFile(context)
        if (!file.isFile) {
            _status.value = _status.value.copy(phase = AiModelPhase.NOT_DOWNLOADED, error = "Сначала скачайте модель")
            return@withContext false
        }
        _status.value = _status.value.copy(phase = AiModelPhase.LOADING, error = "")
        return@withContext try {
            val meta = parseGgufHeader(file)
            val fileSizeMb = (file.length() / (1024L * 1024L)).toInt().coerceAtLeast(1)
            unloadInternal()
            val llamaStarted = LocalLlamaServer.start(context, file, cpuThreads)
            if (!llamaStarted) {
                val mapBytes = minOf(file.length(), maxRamMb.toLong() * 1024L * 1024L)
                val raf = RandomAccessFile(file, "r")
                val channel = raf.channel
                val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0L, mapBytes)
                mappedFile = raf
                mappedChannel = channel
                mappedBuffer = buffer
            }
            nativeLoaded = llamaStarted
            val effectiveRam = minOf(fileSizeMb, maxRamMb)
            _status.value = AiModelStatus(
                phase = AiModelPhase.ACTIVE,
                modelId = activeModelId,
                fileName = activeFileName,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                ramUsageMb = effectiveRam,
                nativeLlamaLoaded = nativeLoaded,
                metadata = meta,
            )
            onLog(
                AiLogCategory.SYSTEM,
                "Модель $activeModelId загружена в память ($effectiveRam МБ / лимит $maxRamMb МБ)",
                "GGUF v${meta.version}, тензоров: ${meta.tensorCount}, движок: ${if (nativeLoaded) "llama.cpp (живой LLM)" else "локальный нейроклассификатор"}",
            )
            true
        } catch (e: Exception) {
            unloadInternal()
            _status.value = _status.value.copy(phase = AiModelPhase.ERROR, error = e.message ?: "Ошибка загрузки GGUF")
            onLog(AiLogCategory.ERROR, "Не удалось загрузить GGUF в память", e.message.orEmpty())
            false
        }
    }

    fun unload(onLog: (AiLogCategory, String, String) -> Unit = { _, _, _ -> }) {
        unloadInternal()
        val cur = _status.value
        val nextPhase = if (cur.downloadedBytes > 0L) AiModelPhase.DOWNLOADED else AiModelPhase.NOT_DOWNLOADED
        _status.value = cur.copy(phase = nextPhase, ramUsageMb = 0, nativeLlamaLoaded = false, speedBytesPerSec = 0L)
        onLog(AiLogCategory.SYSTEM, "Модель выгружена из RAM", "")
    }

    fun deleteModel(context: Context, onLog: (AiLogCategory, String, String) -> Unit = { _, _, _ -> }) {
        runCatching { activeCall?.cancel() }
        activeCall = null
        downloadJob?.cancel()
        downloadJob = null
        unloadInternal()
        val file = modelFile(context)
        runCatching { file.delete() }
        runCatching { File(file.parentFile, "$activeFileName.part").delete() }
        _status.value = AiModelStatus(
            phase = AiModelPhase.NOT_DOWNLOADED,
            modelId = activeModelId,
            fileName = activeFileName,
        )
        onLog(AiLogCategory.SYSTEM, "Файл модели $activeModelId удалён с устройства", "")
    }

    private fun unloadInternal() {
        LocalLlamaServer.stop()
        mappedBuffer = null
        runCatching { mappedChannel?.close() }
        runCatching { mappedFile?.close() }
        mappedChannel = null
        mappedFile = null
        nativeLoaded = false
    }

    /** Проверка и разбор бинарного заголовка GGUF v2/v3 ("GGUF" magic, версия, число тензоров). */
    internal fun parseGgufHeader(file: File): GgufMetadata {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(24)
            check(raf.read(header) == 24) { "Повреждённый GGUF-файл (меньше 24 байт)" }
            check(header[0] == 'G'.code.toByte() && header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() && header[3] == 'F'.code.toByte()) {
                "Файл не является валидным GGUF (неверный magic-заголовок)"
            }
            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(4)
            val version = bb.int
            check(version in 2..4) { "Неподдерживаемая версия GGUF: $version" }
            val tensorCount = bb.long
            val kvCount = bb.long
            return GgufMetadata(
                version = version,
                tensorCount = tensorCount,
                architecture = "gguf",
                modelName = "$activeModelId (KV: $kvCount)",
                contextLength = 4096,
                fileSizeBytes = file.length(),
            )
        }
    }
}
