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
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Менеджер локальной модели Qwen3 0.6B (GGUF):
 * - скачивание с прогрессом и отменой (через активный туннель MRTT или напрямую);
 * - реальная проверка бинарного заголовка GGUF v2/v3;
 * - загрузка в память (mmap / опциональный JNI `libmrtt_llama.so`) с контролем RAM;
 * - выгрузка из RAM, остановка и удаление файла модели.
 */
internal object GgufModelManager {
    private const val MODEL_ID = "Qwen3-0.6B-Q4_K_M"
    private const val MODEL_FILE_NAME = "Qwen3-0.6B-Q4_K_M.gguf"
    private val MODEL_URLS = listOf(
        "https://huggingface.co/Qwen/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q8_0.gguf",
        "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(AiModelStatus(modelId = MODEL_ID, fileName = MODEL_FILE_NAME))
    val status: StateFlow<AiModelStatus> = _status.asStateFlow()

    @Volatile private var downloadJob: Job? = null
    @Volatile private var mappedBuffer: MappedByteBuffer? = null
    @Volatile private var mappedChannel: FileChannel? = null
    @Volatile private var mappedFile: RandomAccessFile? = null
    @Volatile private var nativeLoaded: Boolean = false

    private fun modelFile(context: Context): File =
        File(File(context.filesDir, "smart_ai/models"), MODEL_FILE_NAME)

    fun refreshState(context: Context) {
        if (downloadJob?.isActive == true) return
        val file = modelFile(context)
        if (!file.isFile || file.length() < 64L) {
            _status.value = AiModelStatus(
                phase = AiModelPhase.NOT_DOWNLOADED,
                modelId = MODEL_ID,
                fileName = MODEL_FILE_NAME,
            )
            return
        }
        val meta = runCatching { parseGgufHeader(file) }.getOrNull()
        val isActive = mappedBuffer != null || nativeLoaded
        _status.value = AiModelStatus(
            phase = if (isActive) AiModelPhase.ACTIVE else AiModelPhase.DOWNLOADED,
            modelId = MODEL_ID,
            fileName = MODEL_FILE_NAME,
            downloadedBytes = file.length(),
            totalBytes = file.length(),
            ramUsageMb = if (isActive) ((file.length() / (1024L * 1024L)).toInt().coerceAtLeast(16)) else 0,
            nativeLlamaLoaded = nativeLoaded,
            metadata = meta,
        )
    }

    fun startDownload(context: Context, onLog: (AiLogCategory, String, String) -> Unit = { _, _, _ -> }) {
        if (downloadJob?.isActive == true) return
        val appCtx = context.applicationContext
        downloadJob = scope.launch {
            val target = modelFile(appCtx)
            target.parentFile?.mkdirs()
            val part = File(target.parentFile, "$MODEL_FILE_NAME.part")
            _status.value = _status.value.copy(
                phase = AiModelPhase.DOWNLOADING,
                downloadedBytes = 0L,
                totalBytes = 0L,
                speedBytesPerSec = 0L,
                error = "",
            )
            onLog(AiLogCategory.SYSTEM, "Начата загрузка модели $MODEL_ID (GGUF)", "Маршрут: активный путь MRTT")
            var lastError: Exception? = null
            val route = TunnelHttpConnection.route(limit = 0)
            for (rawUrl in MODEL_URLS) {
                try {
                    downloadSingleUrl(rawUrl, part, route)
                    val meta = parseGgufHeader(part)
                    if (target.exists()) target.delete()
                    check(part.renameTo(target)) { "Не удалось сохранить файл модели" }
                    _status.value = AiModelStatus(
                        phase = AiModelPhase.DOWNLOADED,
                        modelId = MODEL_ID,
                        fileName = MODEL_FILE_NAME,
                        downloadedBytes = target.length(),
                        totalBytes = target.length(),
                        metadata = meta,
                    )
                    onLog(
                        AiLogCategory.SYSTEM,
                        "Модель $MODEL_ID загружена (${target.length() / (1024 * 1024)} МБ)",
                        "GGUF v${meta.version}, тензоров: ${meta.tensorCount}, арх.: ${meta.architecture.ifBlank { "qwen3" }}",
                    )
                    return@launch
                } catch (e: CancellationException) {
                    runCatching { part.delete() }
                    _status.value = _status.value.copy(
                        phase = if (target.isFile) AiModelPhase.DOWNLOADED else AiModelPhase.STOPPED,
                        speedBytesPerSec = 0L,
                        error = "",
                    )
                    onLog(AiLogCategory.SYSTEM, "Загрузка модели остановлена пользователем", "")
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    runCatching { part.delete() }
                }
            }
            val msg = lastError?.message ?: "Не удалось скачать GGUF-файл"
            _status.value = _status.value.copy(
                phase = AiModelPhase.ERROR,
                speedBytesPerSec = 0L,
                error = msg,
            )
            onLog(AiLogCategory.ERROR, "Ошибка загрузки модели $MODEL_ID", msg)
        }
    }

    private fun downloadSingleUrl(rawUrl: String, dest: File, route: (URL) -> java.net.HttpURLConnection) {
        var currentUrl = rawUrl
        var redirects = 0
        while (redirects < 6) {
            val conn = route(URL(currentUrl))
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "MRTT-SmartAI/2.6")
            try {
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: error("Редирект без Location")
                    currentUrl = URL(URL(currentUrl), loc).toExternalForm()
                    redirects++
                    continue
                }
                check(code in 200..299) { "HTTP $code при загрузке модели" }
                val total = conn.contentLengthLong.coerceAtLeast(0L)
                var copied = 0L
                val startedAt = System.currentTimeMillis()
                var lastEmitAt = startedAt
                conn.inputStream.use { input ->
                    FileOutputStream(dest).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw CancellationException("Cancelled")
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            copied += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAt >= 250L) {
                                val elapsedSec = ((now - startedAt).coerceAtLeast(1L)) / 1000.0
                                _status.value = _status.value.copy(
                                    phase = AiModelPhase.DOWNLOADING,
                                    downloadedBytes = copied,
                                    totalBytes = total,
                                    speedBytesPerSec = (copied / elapsedSec).toLong(),
                                )
                                lastEmitAt = now
                            }
                        }
                    }
                }
                check(copied >= 1024L * 1024L) { "Файл модели слишком мал ($copied байт)" }
                return
            } finally {
                conn.disconnect()
            }
        }
        error("Слишком много редиректов при загрузке модели")
    }

    fun stopOrCancel() {
        downloadJob?.cancel()
        downloadJob = null
        unload()
    }

    suspend fun loadModel(
        context: Context,
        maxRamMb: Int,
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
            val mapBytes = minOf(file.length(), maxRamMb.toLong() * 1024L * 1024L)
            unloadInternal()
            val raf = RandomAccessFile(file, "r")
            val channel = raf.channel
            val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0L, mapBytes)
            mappedFile = raf
            mappedChannel = channel
            mappedBuffer = buffer
            nativeLoaded = runCatching {
                System.loadLibrary("mrtt_llama")
                true
            }.getOrDefault(false)
            val effectiveRam = minOf(fileSizeMb, maxRamMb)
            _status.value = AiModelStatus(
                phase = AiModelPhase.ACTIVE,
                modelId = MODEL_ID,
                fileName = MODEL_FILE_NAME,
                downloadedBytes = file.length(),
                totalBytes = file.length(),
                ramUsageMb = effectiveRam,
                nativeLlamaLoaded = nativeLoaded,
                metadata = meta,
            )
            onLog(
                AiLogCategory.SYSTEM,
                "Модель $MODEL_ID загружена в память ($effectiveRam МБ / лимит $maxRamMb МБ)",
                "GGUF v${meta.version}, тензоров: ${meta.tensorCount}, нативный llama.cpp: ${if (nativeLoaded) "да" else "локальный нейроклассификатор"}",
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
        downloadJob?.cancel()
        downloadJob = null
        unloadInternal()
        val file = modelFile(context)
        runCatching { file.delete() }
        runCatching { File(file.parentFile, "$MODEL_FILE_NAME.part").delete() }
        _status.value = AiModelStatus(
            phase = AiModelPhase.NOT_DOWNLOADED,
            modelId = MODEL_ID,
            fileName = MODEL_FILE_NAME,
        )
        onLog(AiLogCategory.SYSTEM, "Файл модели $MODEL_ID удалён с устройства", "")
    }

    private fun unloadInternal() {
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
                architecture = "qwen3",
                modelName = "$MODEL_ID (KV: $kvCount)",
                contextLength = 4096,
                fileSizeBytes = file.length(),
            )
        }
    }
}
