package com.mrtt.client

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID

internal enum class GeoKind(val label: String, val prefix: String) {
    IP("GeoIP", "geoip"), SITE("GeoSite", "geosite")
}

internal data class GeoSource(
    val id: String,
    val name: String,
    val kind: GeoKind,
    val url: String,
    val builtIn: Boolean = false,
    val singleTag: String? = null,
    val mirrorUrls: List<String> = emptyList(),
    val description: String = "",
    val autoInstall: Boolean = true,
)

internal class GeoDatabases(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "geo")
    private val preferences = app.getSharedPreferences("geo_sources", Context.MODE_PRIVATE)

    fun sources(): List<GeoSource> {
        val items = JSONArray(preferences.getString("custom", "[]"))
        return defaults + List(items.length()) { index ->
            val item = items.getJSONObject(index)
            val singleTag = item.optString("singleTag").ifEmpty { null }
            GeoSource(
                id = item.getString("id"),
                name = item.getString("name"),
                kind = GeoKind.valueOf(item.getString("kind")),
                url = item.getString("url"),
                singleTag = singleTag,
            )
        }
    }

    private fun file(source: GeoSource) = File(
        root,
        if (source.singleTag != null) "${source.id}.list" else "${source.id}.dat",
    )

    fun installed(source: GeoSource) = file(source).isFile

    fun fileSize(source: GeoSource): Long = file(source).takeIf(File::isFile)?.length() ?: 0L

    fun lastChecked(source: GeoSource): Long = preferences.getLong("checked:${source.id}", 0L)

    suspend fun add(name: String, kind: GeoKind, url: String, progress: (Float?) -> Unit): GeoSource = withContext(Dispatchers.IO) {
        val address = URL(url.trim())
        val host = address.host.lowercase()
        require(address.protocol == "https" && address.userInfo == null && isAllowedEntryHost(host)) {
            "Укажите прямую HTTPS-ссылку на .dat или .list (GitHub / jsDelivr)"
        }
        check(name.isNotBlank())
        val pathLower = address.path.lowercase()
        val singleTag = if (pathLower.endsWith(".list") || pathLower.endsWith(".txt")) {
            GeoList.deriveTag(address.path)
        } else {
            null
        }
        val source = GeoSource(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            kind = kind,
            url = address.toExternalForm(),
            singleTag = singleTag,
        )
        mutations.withLock {
            download(source, progress)
            writeCustom(sources().filterNot { it.builtIn } + source)
        }
        source
    }

    suspend fun update(source: GeoSource, progress: (Float?) -> Unit = {}) = withContext(Dispatchers.IO) {
        mutations.withLock {
            check(sources().any { it.id == source.id })
            download(source, progress)
        }
    }

    suspend fun remove(source: GeoSource) = withContext(Dispatchers.IO) {
        mutations.withLock {
            require(!source.builtIn)
            writeCustom(sources().filterNot { it.builtIn || it.id == source.id })
            AtomicFile(file(source)).delete()
            preferences.edit().remove("version:${source.id}").remove("checked:${source.id}").apply()
        }
    }

    private fun writeCustom(entries: List<GeoSource>) {
        val arr = JSONArray()
        for (entry in entries) {
            val obj = JSONObject()
                .put("id", entry.id)
                .put("name", entry.name)
                .put("kind", entry.kind.name)
                .put("url", entry.url)
            entry.singleTag?.let { obj.put("singleTag", it) }
            arr.put(obj)
        }
        check(preferences.edit().putString("custom", arr.toString()).commit())
    }

    suspend fun installMissingDefaults(progress: (Float?) -> Unit = {}) = withContext(Dispatchers.IO) {
        val failures = mutableListOf<String>()
        for (source in defaults) {
            if (!source.autoInstall || installed(source)) continue
            try {
                mutations.withLock { if (!installed(source)) download(source, progress) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { failures += "${source.name} ${source.kind.label}" }
        }
        check(failures.isEmpty()) { "Не удалось загрузить: ${failures.joinToString()}" }
    }

    private suspend fun download(source: GeoSource, progress: (Float?) -> Unit) {
        val candidates = (listOf(source.url) + source.mirrorUrls).distinct()
        var lastError: Exception? = null
        for (candidateUrl in candidates) {
            currentCoroutineContext().ensureActive()
            try {
                downloadFromUrl(source, candidateUrl, progress)
                return
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: java.io.IOException("Не удалось загрузить ${source.name}")
    }

    private suspend fun downloadFromUrl(source: GeoSource, startUrl: String, progress: (Float?) -> Unit) {
        progress(null)
        root.mkdirs()
        var target = URL(startUrl)
        val connect = TunnelHttpConnection.route(MAX_BYTES)
        val installedFile = file(source)
        val atomic = AtomicFile(installedFile)
        val versionKey = "version:${source.id}"
        fun recordCheck(version: String?) {
            preferences.edit().putString(versionKey, version)
                .putLong("checked:${source.id}", System.currentTimeMillis()).apply()
        }
        val temp = File.createTempFile("geo-download-", ".tmp", root)
        try {
            repeat(6) { hop ->
                val host = target.host.lowercase()
                require(target.protocol == "https" && target.userInfo == null && isAllowedDownloadHost(host)) {
                    "Недопустимый адрес геобазы"
                }
                val connection = connect(target).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 12_000
                    readTimeout = 45_000
                }
                try {
                    val status = connection.responseCode
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        check(hop < 5) { "Слишком много перенаправлений" }
                        target = URL(target, checkNotNull(connection.getHeaderField("Location")))
                    } else {
                        check(status in 200..299) { "HTTP $status" }
                        val version = connection.getHeaderField("ETag")?.let { "etag:$it" }
                            ?: connection.getHeaderField("Last-Modified")?.let { "modified:$it" }
                        val validator = version?.let { "${target.host}:$it" }
                        if (validator != null && installedFile.isFile && validator == preferences.getString(versionKey, null)) {
                            recordCheck(validator)
                            return
                        }
                        check(connection.contentLengthLong <= MAX_BYTES) { "Геобаза слишком большая" }
                        val expected = connection.contentLengthLong
                        var lastProgress = 0L
                        val copied = temp.outputStream().use { output ->
                            connection.inputStream.use { input ->
                                val buffer = ByteArray(16384)
                                var total = 0L
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    check(total <= MAX_BYTES) { "Геобаза слишком большая" }
                                    output.write(buffer, 0, count)
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (expected > 0 && now - lastProgress >= 100) {
                                        lastProgress = now
                                        progress((total.toFloat() / expected).coerceIn(0f, 1f))
                                    }
                                }
                                total
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        check(expected < 0 || expected == copied) { "Геобаза загрузилась не полностью" }
                        if (installedFile.length() == copied && installedFile.isFile &&
                            temp.geoDigest().contentEquals(installedFile.geoDigest())) {
                            recordCheck(validator)
                            return
                        }
                        val valid = if (source.singleTag != null) {
                            GeoList.entries(temp, source.kind, source.singleTag, 1, truncate = true).isNotEmpty()
                        } else {
                            temp.mapGeo { GeoDat.tags(it) }.isNotEmpty()
                        }
                        check(valid) {
                            if (source.singleTag != null) "Список не содержит поддерживаемых записей"
                            else "Файл не содержит геокатегорий"
                        }
                        currentCoroutineContext().ensureActive()
                        val output = atomic.startWrite()
                        try {
                            temp.inputStream().use { it.copyTo(output) }
                            atomic.finishWrite(output)
                        } catch (e: Exception) {
                            atomic.failWrite(output)
                            throw e
                        }
                        tagCache.remove(installedFile.absolutePath)
                        recordCheck(validator)
                        return
                    }
                } finally {
                    connection.disconnect()
                }
            }
        } finally {
            temp.delete()
        }
    }

    fun suggestions(prefix: String): List<String> = sources().asSequence().filter(::installed)
        .flatMap { source ->
            tags(source).asSequence().mapMany(source)
        }.filter { it.startsWith(prefix, ignoreCase = true) }.distinct().sorted().toList()

    private fun Sequence<String>.mapMany(source: GeoSource) = flatMap { tag ->
        sequenceOf("${source.kind.prefix}:$tag", "${source.kind.prefix}:${source.id}:$tag")
    }

    fun tags(source: GeoSource): Set<String> {
        val file = file(source)
        if (!file.isFile) return emptySet()
        source.singleTag?.let { return setOf(it) }
        val stamp = file.lastModified()
        val key = file.absolutePath
        tagCache[key]?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { file.mapGeo { GeoDat.tags(it) } }.getOrDefault(emptySet())
            .also { tagCache[key] = stamp to it }
    }

    fun entries(selector: String, limit: Int, truncate: Boolean = false): List<String> {
        val parts = selector.lowercase().split(':')
        require(parts.size in 2..3)
        val kind = GeoKind.entries.first { it.prefix == parts.first() }
        val tag = parts.last()
        val candidates = sources().filter { it.kind == kind && (parts.size == 2 || it.id == parts[1]) && installed(it) }
        check(candidates.isNotEmpty()) { "Сначала загрузите базу ${kind.label}" }
        for (source in candidates) {
            val result = if (source.singleTag != null) {
                if (source.singleTag.equals(tag, ignoreCase = true)) {
                    GeoList.entries(file(source), kind, tag, limit, truncate)
                } else {
                    null
                }
            } else {
                file(source).mapGeo { GeoDat.entries(it, kind, tag, limit, truncate) }
            }
            if (result != null) return result
        }
        error("Нет категории $selector в установленных геобазах")
    }

    companion object {
        const val MAX_BYTES = 128 * 1024 * 1024
        const val RUSSIAN_IPS_ID = "metacubex-geoip-ru"
        private val ALLOWED_ENTRY_HOSTS = setOf(
            "github.com",
            "raw.githubusercontent.com",
            "cdn.jsdelivr.net",
            "testingcf.jsdelivr.net",
            "fastly.jsdelivr.net",
            "gcore.jsdelivr.net",
        )
        private val mutations = Mutex()
        private val tagCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Set<String>>>()
        private val defaults = listOf(
            GeoSource(
                id = RUSSIAN_IPS_ID,
                name = "MetaCubeX · geoip-ru",
                kind = GeoKind.IP,
                url = "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geoip/ru.list",
                builtIn = true,
                singleTag = "ru",
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@meta/geo/geoip/ru.list",
                ),
                description = "MetaCubeX/meta-rules-dat · ~450 КБ · geoip:ru",
                autoInstall = true,
            ),
            GeoSource(
                id = "metacubex-geosite-category-ru",
                name = "MetaCubeX · geosite-category-ru",
                kind = GeoKind.SITE,
                url = "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/meta/geo/geosite/category-ru.list",
                builtIn = true,
                singleTag = "category-ru",
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@meta/geo/geosite/category-ru.list",
                ),
                description = "MetaCubeX/meta-rules-dat · ~20 КБ · geosite:category-ru",
                autoInstall = true,
            ),
            GeoSource(
                id = "metacubex-geoip",
                name = "MetaCubeX",
                kind = GeoKind.IP,
                url = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geoip.dat",
                builtIn = true,
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geoip.dat",
                ),
                description = "MetaCubeX/meta-rules-dat · полная база (~17 МБ)",
                autoInstall = false,
            ),
            GeoSource(
                id = "metacubex-geosite",
                name = "MetaCubeX",
                kind = GeoKind.SITE,
                url = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.dat",
                builtIn = true,
                mirrorUrls = listOf(
                    "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@release/geosite.dat",
                ),
                description = "MetaCubeX/meta-rules-dat · полная база (~4,4 МБ)",
                autoInstall = false,
            ),
        ) + GeoKind.entries.flatMap { kind ->
            listOf(
                GeoSource("runetfreedom-${kind.prefix}", "Runetfreedom", kind,
                    "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/${kind.prefix}.dat", true),
                GeoSource("roscomvpn-${kind.prefix}", "RoscomVPN", kind,
                    "https://github.com/hydraponique/roscomvpn-${kind.prefix}/releases/latest/download/${kind.prefix}.dat", true),
            )
        }

        private fun isAllowedEntryHost(host: String): Boolean = host in ALLOWED_ENTRY_HOSTS

        private fun isAllowedDownloadHost(host: String): Boolean =
            host in ALLOWED_ENTRY_HOSTS || host.endsWith(".githubusercontent.com")

        fun kindOf(rule: String): GeoKind? = GeoKind.entries.firstOrNull { rule.startsWith("${it.prefix}:", ignoreCase = true) }

        fun tagOf(selector: String): String = selector.trim().lowercase().substringAfterLast(':')
    }
}

private fun File.geoDigest(): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(16384)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest()
}

private fun <T> File.mapGeo(block: (ByteBuffer) -> T): T = inputStream().use { input ->
    check(length() in 1..GeoDatabases.MAX_BYTES.toLong()) { "Недопустимый размер геобазы" }
    block(input.channel.map(FileChannel.MapMode.READ_ONLY, 0, length()))
}

internal object GeoDat {
    private class Field(val number: Int, val value: Long, val start: Int, val length: Int)
    private fun fields(data: ByteBuffer, start: Int = 0, end: Int = data.limit()) = sequence {
        var index = start
        fun varint(): Long {
            var result = 0L
            for (shift in 0..63 step 7) {
                require(index < end) { "Повреждённая геобаза" }
                val byte = data[index++].toInt() and 255
                result = result or ((byte and 127).toLong() shl shift)
                if (byte < 128) return result
            }
            error("Повреждённая геобаза")
        }
        while (index < end) {
            val tag = varint()
            val number = (tag ushr 3).toInt()
            require(number > 0)
            when ((tag and 7).toInt()) {
                0 -> yield(Field(number, varint(), index, -1))
                2 -> {
                    val size = varint()
                    require(size >= 0 && size <= end - index) { "Повреждённая геобаза" }
                    val offset = index
                    index += size.toInt()
                    yield(Field(number, 0, offset, size.toInt()))
                }
                1, 5 -> {
                    index += if ((tag and 7) == 1L) 8 else 4
                    require(index <= end)
                }
                else -> error("Повреждённая геобаза")
            }
        }
    }

    private val TAG_REGEX = Regex("[a-z0-9_.@!-]+")

    private fun children(data: ByteBuffer, field: Field) = fields(data, field.start, field.start + field.length)
    private fun tag(data: ByteBuffer, entry: Field): String? =
        children(data, entry).firstOrNull { it.number == 1 && it.length in 1..128 }
            ?.let { text(data, it).lowercase() }
            ?.takeIf { TAG_REGEX.matches(it) }

    private fun text(data: ByteBuffer, field: Field): String {
        val bytes = ByteArray(field.length)
        val buffer = data.duplicate()
        buffer.position(field.start)
        buffer.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    fun tags(data: ByteArray) = tags(ByteBuffer.wrap(data))
    fun entries(data: ByteArray, kind: GeoKind, tag: String, limit: Int, truncate: Boolean = false) =
        entries(ByteBuffer.wrap(data), kind, tag, limit, truncate)

    fun tags(data: ByteBuffer): Set<String> = fields(data).filter { it.number == 1 && it.length > 0 }
        .mapNotNull { tag(data, it) }.toSet()

    fun entries(data: ByteBuffer, kind: GeoKind, tag: String, limit: Int, truncate: Boolean = false): List<String>? {
        val category = fields(data).firstOrNull { it.number == 1 && it.length > 0 && tag(data, it) == tag } ?: return null
        if (truncate && limit <= 0) return emptyList()
        val results = linkedSetOf<String>()
        for (item in children(data, category)) {
            if (kind == GeoKind.IP && item.number == 3 && item.length == -1 && item.value == 1L) {
                error("Обратные категории GeoIP не поддерживаются")
            }
            if (item.number != 2 || item.length <= 0) continue
            val record = children(data, item).toList()
            val result = when (kind) {
                GeoKind.IP -> {
                    val ip = record.firstOrNull { it.number == 1 && it.length == 4 } ?: continue
                    val prefix = record.firstOrNull { it.number == 2 && it.length == -1 }?.value ?: 0L
                    if (prefix !in 0L..32L) continue
                    (ip.start until ip.start + 4).joinToString(".") { (data[it].toInt() and 255).toString() } + "/$prefix"
                }
                GeoKind.SITE -> {
                    val type = record.firstOrNull { it.number == 1 && it.length == -1 }?.value ?: 0L
                    if (type != 2L && type != 3L) continue
                    val domain = record.firstOrNull { it.number == 2 && it.length in 1..253 } ?: continue
                    val host = text(data, domain)
                    if (type == 2L) "*.$host" else host
                }
            }
            results += result
            if (truncate) {
                if (results.size >= limit) break
            } else {
                check(results.size <= limit) { "Категория $tag содержит больше $limit записей" }
            }
        }
        check(results.isNotEmpty()) { "В категории $tag нет поддерживаемых записей" }
        return results.toList()
    }
}

/** Парсер текстовых списков MetaCubeX/mihomo (`.list`, ветка `meta`). */
internal object GeoList {
    private val INVALID_TAG_CHARS = Regex("[^a-z0-9_.@!-]")

    fun deriveTag(path: String): String {
        val fileName = path.substringAfterLast('/').substringBefore('?').substringBefore('#')
        val stem = fileName.removeSuffix(".list").removeSuffix(".LIST")
            .removeSuffix(".txt").removeSuffix(".TXT")
            .lowercase()
            .replace(INVALID_TAG_CHARS, "-")
            .trim('-')
        return stem.take(128).ifEmpty { "custom" }
    }

    fun entries(file: File, kind: GeoKind, tag: String, limit: Int, truncate: Boolean = false): List<String> {
        check(file.length() in 1..GeoDatabases.MAX_BYTES.toLong()) { "Недопустимый размер геобазы" }
        return file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            entries(lines, kind, tag, limit, truncate)
        }
    }

    fun entries(lines: Sequence<String>, kind: GeoKind, tag: String, limit: Int, truncate: Boolean = false): List<String> {
        if (truncate && limit <= 0) return emptyList()
        val results = linkedSetOf<String>()
        for (raw in lines) {
            val line = raw.substringBefore('#').substringBefore("//").trim()
            if (line.isEmpty()) continue
            val parsed = when (kind) {
                GeoKind.IP -> parseIpv4Line(line)
                GeoKind.SITE -> parseSiteLine(line)
            } ?: continue
            results += parsed
            if (truncate) {
                if (results.size >= limit) break
            } else {
                check(results.size <= limit) { "Категория $tag содержит больше $limit записей" }
            }
        }
        check(results.isNotEmpty()) { "В категории $tag нет поддерживаемых записей" }
        return results.toList()
    }

    private fun parseIpv4Line(line: String): String? {
        val token = when {
            line.startsWith("IP-CIDR,", ignoreCase = true) ->
                line.substringAfter(',').substringBefore(',').trim()
            line.startsWith("IP-CIDR6,", ignoreCase = true) -> return null
            ',' in line -> return null
            else -> line
        }
        if (token.isEmpty() || ':' in token) return null
        val slash = token.indexOf('/')
        val ipPart = if (slash >= 0) token.substring(0, slash) else token
        val prefix = if (slash >= 0) token.substring(slash + 1).toIntOrNull() ?: return null else 32
        if (prefix !in 0..32) return null
        val parts = ipPart.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val value = parts[i].toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return "${octets[0]}.${octets[1]}.${octets[2]}.${octets[3]}/$prefix"
    }

    private fun parseSiteLine(line: String): String? {
        val (wildcard, rawHost) = when {
            line.startsWith("DOMAIN-SUFFIX,", ignoreCase = true) ->
                true to line.substringAfter(',').substringBefore(',').trim()
            line.startsWith("DOMAIN,", ignoreCase = true) ->
                false to line.substringAfter(',').substringBefore(',').trim()
            line.startsWith("domain:", ignoreCase = true) ->
                true to line.substringAfter(':').trim()
            line.startsWith("full:", ignoreCase = true) ->
                false to line.substringAfter(':').trim()
            ',' in line -> return null
            line.startsWith("regexp:", ignoreCase = true) ||
                line.startsWith("keyword:", ignoreCase = true) ||
                line.startsWith("include:", ignoreCase = true) -> return null
            line.startsWith("+.") -> true to line.substring(2)
            line.startsWith("*.") -> true to line.substring(2)
            line.startsWith(".") -> true to line.substring(1)
            else -> false to line
        }
        val host = rawHost.trim().trimEnd('.').lowercase()
        if (host.length !in 1..253 || ' ' in host || '\t' in host || '/' in host || ':' in host || '*' in host) {
            return null
        }
        if (".." in host || host.startsWith('.') || host.endsWith('.')) return null
        return if (wildcard) "*.$host" else host
    }
}
