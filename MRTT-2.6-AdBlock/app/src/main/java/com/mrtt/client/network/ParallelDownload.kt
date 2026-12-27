package com.mrtt.client.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Скачивание файла в несколько соединений через HTTP Range.
 *
 * Одно соединение к GitHub даёт 350–450 КБ/с независимо от скорости телефона:
 * узкое место — не канал, а само TCP-соединение. Поэтому файл режется на куски
 * по [CHUNK_BYTES], куски качаются параллельно (у каждого свои повторы) и
 * пишутся сразу на своё место в файле позиционной записью.
 *
 * Если сервер не понимает Range, размер не сходится или кусок не докачался —
 * молча возвращаемся к обычной загрузке в один поток: медленнее, но всегда.
 */
internal object ParallelDownload {

    /** Сколько соединений держим по умолчанию. */
    const val DEFAULT_CONNECTIONS = 8

    /** Меньше этого файл не делим: накладные расходы больше выигрыша. */
    private const val MIN_PARALLEL_BYTES = 2L * 1024 * 1024

    /** Размер куска: 4 МиБ — как в скрипте, который разогнал загрузку. */
    private const val CHUNK_BYTES = 4L * 1024 * 1024

    /** Сколько раз пробуем один кусок, прежде чем сдаться. */
    private const val ATTEMPTS = 3

    private const val BUFFER_BYTES = 64 * 1024

    /**
     * Скачивает [url] в [target] и возвращает число записанных байт.
     * [progress] получает уже скачанный объём в байтах.
     */
    suspend fun toFile(
        connect: (URL) -> HttpURLConnection,
        url: URL,
        target: File,
        maxBytes: Long,
        connections: Int = DEFAULT_CONNECTIONS,
        progress: (Long) -> Unit = {},
    ): Long = withContext(Dispatchers.IO) {
        var total = -1L
        var ranges = false
        val probe = open(connect, url, range = "bytes=0-0")
        try {
            val code = probe.responseCode
            check(code in 200..299) { "HTTP $code" }
            val contentRange = probe.getHeaderField("Content-Range")
            if (code == 206 && contentRange != null) {
                total = contentRange.substringAfterLast('/').toLongOrNull() ?: -1L
                ranges = total > 0
            } else {
                total = probe.contentLengthLong
            }
        } finally {
            probe.disconnect()
        }
        if (total > maxBytes) throw IOException("Файл слишком большой")
        if (!ranges || total < MIN_PARALLEL_BYTES) {
            return@withContext single(connect, url, target, maxBytes, progress)
        }
        try {
            parallel(connect, url, target, total, connections, progress)
        } catch (e: CancellationException) {
            target.delete()
            throw e
        } catch (e: Exception) {
            target.delete()
            single(connect, url, target, maxBytes, progress)
        }
    }

    /** Обычная загрузка в один поток: мелкие файлы и запасной путь. */
    private suspend fun single(
        connect: (URL) -> HttpURLConnection,
        url: URL,
        target: File,
        maxBytes: Long,
        progress: (Long) -> Unit,
    ): Long {
        val connection = open(connect, url)
        try {
            val code = connection.responseCode
            check(code in 200..299) { "HTTP $code" }
            val expected = connection.contentLengthLong
            if (expected > maxBytes) throw IOException("Файл слишком большой")
            val buffer = ByteArray(BUFFER_BYTES)
            var total = 0L
            target.outputStream().buffered(BUFFER_BYTES).use { output ->
                connection.inputStream.use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= maxBytes) { "Файл слишком большой" }
                        output.write(buffer, 0, count)
                        progress(total)
                    }
                }
            }
            if (expected >= 0 && expected != total) throw IOException("Файл загрузился не полностью")
            return total
        } finally {
            connection.disconnect()
        }
    }

    /** Качает файл кусками в несколько соединений одновременно. */
    private suspend fun parallel(
        connect: (URL) -> HttpURLConnection,
        url: URL,
        target: File,
        total: Long,
        connections: Int,
        progress: (Long) -> Unit,
    ): Long {
        val chunks = ((total + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        val workers = min(maxOf(1, connections), chunks)
        val next = AtomicInteger(0)
        val done = AtomicLong(0)
        RandomAccessFile(target, "rw").use { file ->
            file.setLength(total)
            val channel = file.channel
            try {
                coroutineScope {
                    repeat(workers) {
                        launch(Dispatchers.IO) {
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val index = next.getAndIncrement()
                                if (index >= chunks) break
                                val start = index.toLong() * CHUNK_BYTES
                                val end = min(total - 1, start + CHUNK_BYTES - 1)
                                fetchChunk(connect, url, channel, start, end, done, progress)
                            }
                        }
                    }
                }
            } finally {
                channel.close()
            }
        }
        if (done.get() != total) throw IOException("Файл загрузился не полностью")
        return total
    }

    /** Один кусок: повторы, проверка длины, позиционная запись. */
    private suspend fun fetchChunk(
        connect: (URL) -> HttpURLConnection,
        url: URL,
        channel: FileChannel,
        start: Long,
        end: Long,
        done: AtomicLong,
        progress: (Long) -> Unit,
    ) {
        val want = end - start + 1
        var lastError: Exception? = null
        repeat(ATTEMPTS) { attempt ->
            currentCoroutineContext().ensureActive()
            val connection = open(connect, url, range = "bytes=$start-$end")
            var got = 0L
            try {
                val code = connection.responseCode
                if (code != 206) throw IOException("HTTP $code вместо 206")
                val buffer = ByteArray(BUFFER_BYTES)
                connection.inputStream.use { input ->
                    while (got < want) {
                        currentCoroutineContext().ensureActive()
                        val room = min(buffer.size.toLong(), want - got).toInt()
                        val count = input.read(buffer, 0, room)
                        if (count < 0) break
                        val slice = ByteBuffer.wrap(buffer, 0, count)
                        var position = start + got
                        while (slice.hasRemaining()) {
                            position += channel.write(slice, position)
                        }
                        got += count
                        progress(done.addAndGet(count.toLong()))
                    }
                }
                if (got != want) throw IOException("Кусок пришёл не полностью")
                return
            } catch (e: CancellationException) {
                done.addAndGet(-got)
                throw e
            } catch (e: Exception) {
                lastError = e
                // Неудачная попытка не должна оставлять байты в счётчике прогресса.
                if (got > 0) done.addAndGet(-got)
                if (attempt < ATTEMPTS - 1) delay(400L * (attempt + 1))
            } finally {
                connection.disconnect()
            }
        }
        throw IOException(lastError?.message ?: "Кусок не скачался", lastError)
    }

    private fun open(connect: (URL) -> HttpURLConnection, url: URL, range: String? = null): HttpURLConnection =
        connect(url).apply {
            instanceFollowRedirects = true
            connectTimeout = 12_000
            readTimeout = 45_000
            useCaches = false
            setRequestProperty("User-Agent", "MRTT")
            if (range != null) setRequestProperty("Range", range)
        }
}
