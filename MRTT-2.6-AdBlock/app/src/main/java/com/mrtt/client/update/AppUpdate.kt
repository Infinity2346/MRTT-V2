package com.mrtt.client

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import java.security.MessageDigest

const val UPDATE_CHECK_NEVER = -1
const val DEFAULT_UPDATE_CHECK_INTERVAL_HOURS = 12

private const val UPDATE_LOG_TAG = "MRTT"
internal const val PROJECT_URL = "https://github.com/Infinity2346/MRTT-V2"
private const val GITHUB_API = "https://api.github.com/repos/Infinity2346/MRTT-V2"
private const val GITHUB_RELEASES_URL = "$GITHUB_API/releases?per_page=30"
private const val GITHUB_LATEST_RELEASE_URL = "$GITHUB_API/releases/latest"
private const val GITHUB_LATEST_RELEASE_WEB_URL = "$PROJECT_URL/releases/latest"
private const val GITHUB_RELEASE_TAG_URL_PREFIX = "$PROJECT_URL/releases/tag/"
private const val GITHUB_RELEASE_BY_TAG_URL_PREFIX = "$GITHUB_API/releases/tags/"
private const val GITHUB_API_RATE_LIMIT_FALLBACK_MS = 30L * 60L * 1000L
private const val MAX_UPDATE_BYTES = 128L * 1024L * 1024L
private val VERSION_NUMBER_REGEX = Regex("\\d+(?:\\.\\d+)*")
/** Имя выпуска этого проекта: mrtt-<версия>-<номер сборки>. */
private val BUILD_TAG_REGEX = Regex("mrtt-(\\d+(?:\\.\\d+)*)-(\\d+)", RegexOption.IGNORE_CASE)
private val RELEASE_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
private val SERVER_UPDATE_REGEX = Regex("обновите и сервер", RegexOption.IGNORE_CASE)

@Volatile
private var githubApiCooldownUntilMs = 0L

fun updateIntervalHoursToMillis(hours: Int): Long? = when {
    hours <= 0 -> null
    else -> hours * 60L * 60L * 1000L
}

/** Установленная сборка в том же виде, что и имя выпуска. */
internal val installedReleaseTag: String
    get() = if (BuildConfig.BUILD_NUMBER == "0") "v${BuildConfig.VERSION_NAME.removePrefix("v")}"
    else "mrtt-${BuildConfig.VERSION_NAME}-${BuildConfig.BUILD_NUMBER}"

/** «сборка 123», а для чужих имён — само имя. */
internal fun releaseTitle(tag: String): String {
    val build = parseVersionTag(tag).build ?: return tag
    return "сборка $build"
}

data class AppReleaseInfo(
    val versionTag: String,
    val releaseUrl: String,
    val downloadUrl: String? = null,
    val checksumUrl: String? = null,
    val releaseNotes: String = "",
    val isPrerelease: Boolean = false,
    /** Одна из пропущенных сборок просит обновить и сервер. */
    val serverUpdate: Boolean = false,
)

internal suspend fun checkPublishedMRTTRelease(includePrerelease: Boolean): AppReleaseInfo? =
    fetchLatestReleaseInfo(installedReleaseTag, includePrerelease)

suspend fun fetchLatestReleaseInfo(
    localVersion: String? = null,
    includePrerelease: Boolean = false,
): AppReleaseInfo? = withContext(Dispatchers.IO) {
    // Сначала API — там есть assets/.apk. Веб-редирект раньше брался первым и
    // возвращал версию без downloadUrl → в UI всегда «В браузере».
    val release = fetchLatestReleaseFromList(includePrerelease)
        ?: fetchReleaseFromLatestEndpoint(includePrerelease)
        ?: fetchReleaseFromLatestWebRedirect(includePrerelease)
    if (release?.downloadUrl.isNullOrBlank() && release != null) enrichReleaseWithAssets(release) ?: withKnownFiles(release) else release
}

/**
 * GitHub ограничивает число запросов с одного адреса, а у мобильного оператора он общий на многих.
 * Имена файлов своих сборок известны, поэтому обновиться можно и без его API.
 */
internal fun withKnownFiles(release: AppReleaseInfo, abis: Array<String> = android.os.Build.SUPPORTED_ABIS): AppReleaseInfo {
    val match = BUILD_TAG_REGEX.matchEntire(release.versionTag) ?: return release
    val abi = abis.firstOrNull { it in RELEASE_ABIS } ?: "universal"
    val folder = "$PROJECT_URL/releases/download/${release.versionTag}"
    return release.copy(downloadUrl = "$folder/MRTT-${match.groupValues[1]}-$abi.apk", checksumUrl = "$folder/SHA256SUMS.txt")
}

fun isNewerVersion(local: String, remote: String, includePrerelease: Boolean = false): Boolean {
    val localParsed = parseVersionTag(local)
    val remoteParsed = parseVersionTag(remote)
    if (remoteParsed.core.isEmpty()) return false
    if (localParsed.core.isEmpty()) return true

    val maxLen = maxOf(localParsed.core.size, remoteParsed.core.size)
    for (i in 0 until maxLen) {
        val localPart = localParsed.core.getOrElse(i) { 0 }
        val remotePart = remoteParsed.core.getOrElse(i) { 0 }
        if (remotePart > localPart) return true
        if (remotePart < localPart) return false
    }
    if (remoteParsed.build != null) return remoteParsed.build > (localParsed.build ?: 0)
    if (localParsed.build != null) return false

    val localPre = localParsed.prerelease
    val remotePre = remoteParsed.prerelease
    if (localPre == null && remotePre == null) return false
    if (localPre == null && remotePre != null) return includePrerelease
    if (localPre != null && remotePre == null) return true
    return comparePrerelease(remotePre!!, localPre!!) > 0
}

private data class ParsedVersionTag(
    val core: List<Int>,
    val prerelease: String?,
    val build: Int? = null,
)

private fun parseVersionTag(version: String): ParsedVersionTag {
    BUILD_TAG_REGEX.matchEntire(version.trim())?.let { match ->
        return ParsedVersionTag(match.groupValues[1].split('.').mapNotNull(String::toIntOrNull), null, match.groupValues[2].toIntOrNull())
    }
    val normalized = normalizeVersionTag(version).removePrefix("v").removePrefix("V")
    val coreMatch = VERSION_NUMBER_REGEX.find(normalized)?.value ?: return ParsedVersionTag(emptyList(), null)
    val core = coreMatch.split('.').mapNotNull { it.toIntOrNull() }
    val suffix = normalized
        .removePrefix(coreMatch)
        .trim()
        .trimStart('-')
        .takeIf { it.isNotEmpty() }
    return ParsedVersionTag(core, suffix)
}

private fun comparePrerelease(remote: String, local: String): Int {
    val remoteNums = Regex("\\d+").findAll(remote).map { it.value.toInt() }.toList()
    val localNums = Regex("\\d+").findAll(local).map { it.value.toInt() }.toList()
    val max = maxOf(remoteNums.size, localNums.size)
    for (i in 0 until max) {
        val r = remoteNums.getOrElse(i) { 0 }
        val l = localNums.getOrElse(i) { 0 }
        if (r != l) return r.compareTo(l)
    }
    return remote.compareTo(local, ignoreCase = true)
}

private fun fetchLatestReleaseFromList(includePrerelease: Boolean): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_RELEASES_URL) ?: return null
    val releases = try {
        JSONArray(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse releases list", e)
        return null
    }

    return selectPublishedRelease(releases, includePrerelease, android.os.Build.SUPPORTED_ABIS, installedReleaseTag)
}

internal fun selectPublishedRelease(releases: JSONArray, includePrerelease: Boolean, abis: Array<String>,
    installed: String? = null): AppReleaseInfo? {
    var bestRelease: AppReleaseInfo? = null
    var serverUpdate = false
    for (i in 0 until releases.length()) {
        val json = releases.optJSONObject(i) ?: continue
        if (json.optBoolean("draft")) continue
        if (!includePrerelease && json.optBoolean("prerelease")) continue
        val release = json.toAppReleaseInfo(abis) ?: continue
        if (release.versionTag.contains("-legacy", ignoreCase = true)) continue
        // Сборки могли пропустить: сервер нужно обновить, если об этом просила любая из них.
        if (release.serverUpdate && installed != null && isNewerVersion(installed, release.versionTag, includePrerelease)) {
            serverUpdate = true
        }
        val previous = bestRelease
        if (previous == null || isNewerVersion(previous.versionTag, release.versionTag, includePrerelease)) {
            bestRelease = release
        }
    }
    return bestRelease?.copy(serverUpdate = serverUpdate || bestRelease.serverUpdate)
}

private fun fetchReleaseFromLatestEndpoint(includePrerelease: Boolean): AppReleaseInfo? {
    val response = fetchGitHubApi(GITHUB_LATEST_RELEASE_URL) ?: return null
    val json = try {
        JSONObject(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to parse latest release", e)
        return null
    }
    if (!includePrerelease && json.optBoolean("prerelease")) return null
    return json.toAppReleaseInfo()?.takeUnless { it.versionTag.contains("-legacy", ignoreCase = true) }
}

private fun fetchReleaseFromLatestWebRedirect(includePrerelease: Boolean): AppReleaseInfo? {
    var conn: HttpURLConnection? = null
    return try {
        // Здесь нужен сам переход: в его адресе стоит номер сборки.
        val address = URL(GITHUB_LATEST_RELEASE_WEB_URL)
        conn = if (updatesThroughTunnel && TunnelManager.running.value) TunnelHttpConnection(address)
            else address.openConnection() as HttpURLConnection
        applyNoCacheHeaders(conn)
        conn.instanceFollowRedirects = false
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "text/html,*/*")
        conn.setRequestProperty("User-Agent", "MRTTAndroid/${BuildConfig.VERSION_NAME}")
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000

        val responseCode = conn.responseCode
        val location = conn.getHeaderField("Location")
        if (!location.isNullOrBlank()) {
            val releaseUrl = URL(URL(GITHUB_LATEST_RELEASE_WEB_URL), location).toString()
            val versionTag = extractTagFromReleaseUrl(releaseUrl)
            if (!versionTag.isNullOrBlank() && !versionTag.contains("-legacy", ignoreCase = true) &&
                (includePrerelease || parseVersionTag(versionTag).prerelease == null)) {
                return AppReleaseInfo(versionTag, releaseUrl)
            }
        }

        if (responseCode in 200..299) {
            val response = conn.inputStream.bufferedReader().use { it.readText() }
            val versionTag = Regex("/releases/tag/([^\"?#<]+)").find(response)?.groupValues?.getOrNull(1)
            if (!versionTag.isNullOrBlank() && !versionTag.contains("-legacy", ignoreCase = true) &&
                (includePrerelease || parseVersionTag(versionTag).prerelease == null)) {
                return AppReleaseInfo(versionTag, "$GITHUB_RELEASE_TAG_URL_PREFIX$versionTag")
            }
        }

        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub web fallback returned $responseCode")
        null
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: GitHub web fallback failed", e)
        null
    } finally {
        conn?.disconnect()
    }
}

private fun fetchGitHubApi(url: String): String? {
    val now = System.currentTimeMillis()
    if (now < githubApiCooldownUntilMs) return null
    return fetchHttpText(
        url = url,
        sourceLabel = "GitHub API",
        accept = "application/vnd.github+json",
        isGitHubApi = true
    )
}

/** GitHub напрямую не открылся — пробуем через VPN, если он включён. */
@Volatile
private var updatesThroughTunnel = false

/** Готовый ответ. Через VPN переходы не выполняются сами, а файлы GitHub лежат на другом адресе. */
private fun openUpdateConnection(address: String, limit: Int = 0, prepare: (HttpURLConnection) -> Unit): HttpURLConnection {
    val tunnel = updatesThroughTunnel && TunnelManager.running.value
    var url = URL(address)
    repeat(6) {
        val conn = if (tunnel) TunnelHttpConnection(url, limit = limit) else url.openConnection() as HttpURLConnection
        prepare(conn)
        if (!tunnel || conn.responseCode !in 300..399) return conn
        val next = conn.getHeaderField("Location")
        conn.disconnect()
        url = URL(url, checkNotNull(next) { "Пустой переход" })
        check(url.protocol == "https") { "Небезопасный переход" }
    }
    error("Слишком много переходов")
}

private fun fetchHttpText(url: String, sourceLabel: String, accept: String, isGitHubApi: Boolean = false): String? {
    fetchHttpTextOnce(url, sourceLabel, accept, isGitHubApi)?.let { return it }
    if (!TunnelManager.running.value || System.currentTimeMillis() < githubApiCooldownUntilMs && isGitHubApi) return null
    updatesThroughTunnel = !updatesThroughTunnel
    return fetchHttpTextOnce(url, sourceLabel, accept, isGitHubApi)
}

private fun fetchHttpTextOnce(
    url: String,
    sourceLabel: String,
    accept: String,
    isGitHubApi: Boolean,
): String? {
    var conn: HttpURLConnection? = null
    return try {
        conn = openUpdateConnection(url) {
            applyNoCacheHeaders(it)
            it.requestMethod = "GET"
            it.setRequestProperty("Accept", accept)
            if (isGitHubApi) it.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            it.setRequestProperty("User-Agent", "MRTTAndroid/${BuildConfig.VERSION_NAME}")
            it.connectTimeout = 8_000
            it.readTimeout = 8_000
        }

        val responseCode = conn.responseCode
        val response = (if (responseCode in 200..299 || conn is TunnelHttpConnection) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()

        if (responseCode in 200..299) {
            if (isGitHubApi) githubApiCooldownUntilMs = 0L
            response
        } else {
            if (isGitHubApi) noteGitHubApiCooldown(conn, responseCode, response)
            Log.w(
                UPDATE_LOG_TAG,
                "[WARN] Update check: $sourceLabel returned $responseCode ${response.take(300)}"
            )
            null
        }
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: $sourceLabel request failed", e)
        null
    } finally {
        conn?.disconnect()
    }
}

private fun applyNoCacheHeaders(conn: HttpURLConnection) {
    conn.useCaches = false
    conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
    conn.setRequestProperty("Pragma", "no-cache")
    conn.setRequestProperty("Expires", "0")
}

private fun noteGitHubApiCooldown(conn: HttpURLConnection, responseCode: Int, response: String) {
    if (responseCode != HttpURLConnection.HTTP_FORBIDDEN && responseCode != 429) return
    val now = System.currentTimeMillis()
    val retryAfterUntil = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { now + it * 1000L }
    val rateLimitResetUntil = conn.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { it * 1000L }
    val fallbackUntil = now + if (response.contains("rate limit", ignoreCase = true)) GITHUB_API_RATE_LIMIT_FALLBACK_MS else 5L * 60L * 1000L
    val cooldownUntil = listOfNotNull(retryAfterUntil, rateLimitResetUntil).filter { it > now }.minOrNull() ?: fallbackUntil
    if (cooldownUntil > githubApiCooldownUntilMs) {
        githubApiCooldownUntilMs = cooldownUntil
        Log.w(
            UPDATE_LOG_TAG,
            "[WARN] Update check: GitHub API cooldown ${(cooldownUntil - now) / 1000}s after HTTP $responseCode"
        )
    }
}

private fun enrichReleaseWithAssets(info: AppReleaseInfo): AppReleaseInfo? {
    val tag = normalizeVersionTag(info.versionTag).ifBlank { return null }
    val response = fetchGitHubApi("$GITHUB_RELEASE_BY_TAG_URL_PREFIX$tag")
        ?: fetchGitHubApi("$GITHUB_RELEASE_BY_TAG_URL_PREFIX${tag.removePrefix("v")}")
        ?: return null
    val json = try {
        JSONObject(response)
    } catch (e: Exception) {
        Log.w(UPDATE_LOG_TAG, "[WARN] Update check: failed to enrich release assets for $tag", e)
        return null
    }
    return json.toAppReleaseInfo()?.takeUnless { it.versionTag.contains("-legacy", ignoreCase = true) }?.copy(
        releaseUrl = info.releaseUrl.ifBlank { json.optString("html_url").trim() }
    )
}

private fun pickApkAssetUrl(assets: JSONArray, abis: Array<String>): String? {
    data class ApkAsset(val name: String, val url: String)
    val apks = mutableListOf<ApkAsset>()
    for (i in 0 until assets.length()) {
        val asset = assets.optJSONObject(i) ?: continue
        val name = asset.optString("name")
        val url = asset.optString("browser_download_url").trim()
        if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
        apks += ApkAsset(name, url)
    }
    if (apks.isEmpty()) return null
    for (abi in abis) {
        apks.firstOrNull { it.name.contains(abi, ignoreCase = true) }?.let { return it.url }
    }
    return apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.url
}

private fun JSONObject.toAppReleaseInfo(abis: Array<String> = android.os.Build.SUPPORTED_ABIS): AppReleaseInfo? {
    val versionTag = normalizeVersionTag(optString("tag_name"))
    val releaseUrl = optString("html_url").trim()
    if (versionTag.isBlank() || releaseUrl.isBlank()) return null

    val assets = optJSONArray("assets")
    val notes = optString("body")
    return AppReleaseInfo(
        versionTag,
        releaseUrl,
        downloadUrl = assets?.let { pickApkAssetUrl(it, abis) },
        checksumUrl = assets?.let { list ->
            (0 until list.length()).mapNotNull(list::optJSONObject).firstOrNull { it.optString("name") == "SHA256SUMS.txt" }
                ?.optString("browser_download_url")?.trim()?.takeIf(String::isNotEmpty)
        },
        releaseNotes = releaseHighlights(notes),
        isPrerelease = optBoolean("prerelease"),
        serverUpdate = SERVER_UPDATE_REGEX.containsMatchIn(notes.substringBefore("### История")),
    )
}

/** Из описания выпуска остаётся только «что изменено», без разметки и сведений о сборке. */
internal fun releaseHighlights(body: String): String {
    val text = body.replace("\r", "")
    val section = text.substringAfter("### Что изменено", "").substringAfter('\n', "").substringBefore("\n### ").ifBlank { text }
    return section.lineSequence().map { line ->
        line.trim().removePrefix("- ").let { if (line.trim().startsWith("- ")) "• $it" else it }
            .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1").replace(Regex("[*`#]+"), "").trim()
    }.filter { it.isNotEmpty() && !SERVER_UPDATE_REGEX.containsMatchIn(it) }.joinToString("\n").take(4000)
}

private fun normalizeVersionTag(version: String): String {
    val trimmed = version.trim()
    if (trimmed.isBlank()) return ""
    return if (trimmed.startsWith("v", ignoreCase = true) || BUILD_TAG_REGEX.matches(trimmed)) trimmed else "v$trimmed"
}

private fun extractTagFromReleaseUrl(releaseUrl: String): String? {
    val marker = "/releases/tag/"
    val index = releaseUrl.indexOf(marker)
    if (index < 0) return null
    return releaseUrl.substring(index + marker.length)
        .substringBefore("?")
        .substringBefore("#")
        .substringBefore("/")
        .takeIf { it.isNotBlank() }
        ?.let(::normalizeVersionTag)
}

sealed class DownloadState {
    object Idle : DownloadState()
    object Cancelling : DownloadState()
    object Cancelled : DownloadState()
    data class Downloading(val progress: Float?) : DownloadState()
    data class Finished(val file: File?) : DownloadState()
    data class Error(val message: String) : DownloadState()
}

fun downloadUpdate(context: Context, release: AppReleaseInfo): Flow<DownloadState> = flow {
    val downloadUrl = checkNotNull(release.downloadUrl)
    val versionTag = release.versionTag
    emit(DownloadState.Downloading(null))
    var conn: HttpURLConnection? = null
    var partial: File? = null
    try {
        val updatesDir = File(context.cacheDir, "updates")
        check(updatesDir.isDirectory || updatesDir.mkdirs()) { "Не удалось создать каталог обновлений" }
        val safeTag = versionTag.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
        val apkFile = File(updatesDir, "MRTT_$safeTag.apk")
        val name = downloadUrl.substringAfterLast('/')
        val expected = release.checksumUrl?.let { fetchHttpText(it, "SHA256SUMS", "text/plain") }?.let { checksumOf(it, name) }
        check(expected != null) { "Не удалось получить контрольную сумму. Попробуйте позже." }
        
        conn = openUpdateConnection(downloadUrl, MAX_UPDATE_BYTES.toInt()) {
            it.requestMethod = "GET"
            it.connectTimeout = 15_000
            it.readTimeout = 15_000
            it.setRequestProperty("User-Agent", "MRTTAndroid/${BuildConfig.VERSION_NAME}")
            it.setRequestProperty("Accept-Encoding", "identity")
            it.instanceFollowRedirects = true
        }
        
        val responseCode = conn.responseCode
        if (responseCode !in 200..299) {
            emit(DownloadState.Error("HTTP $responseCode"))
            return@flow
        }
        
        val totalBytes = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        check(totalBytes <= MAX_UPDATE_BYTES) { "Файл обновления слишком большой" }
        val temporary = File.createTempFile("MRTT_", ".apk.part", updatesDir)
        partial = temporary
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var downloadedBytes = 0L
        var lastEmitTime = 0L
        conn.inputStream.use { input ->
            FileOutputStream(temporary).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val bytesRead = input.read(buffer)
                    if (bytesRead < 0) break
                    downloadedBytes += bytesRead
                    check(downloadedBytes <= MAX_UPDATE_BYTES) { "Файл обновления слишком большой" }
                    check(totalBytes < 0 || downloadedBytes <= totalBytes) { "Размер файла обновления не совпадает с заявленным" }
                    output.write(buffer, 0, bytesRead)
                    digest.update(buffer, 0, bytesRead)
                    val now = System.currentTimeMillis()
                    if (totalBytes > 0 && now - lastEmitTime > 100) {
                        lastEmitTime = now
                        emit(DownloadState.Downloading(downloadedBytes.toFloat() / totalBytes.toFloat()))
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        check(downloadedBytes > 0 && (totalBytes < 0 || totalBytes == downloadedBytes)) { "Файл обновления скачан не полностью" }
        check(digest.digest().joinToString("") { "%02x".format(it) } == expected) {
            "Контрольная сумма не совпала. Файл удалён."
        }
        apkProblem(context, temporary)?.let { error(it) }
        check(temporary.renameTo(apkFile)) { "Не удалось сохранить файл обновления" }
        updatesDir.listFiles()?.filter { it != apkFile && it.extension == "apk" }?.forEach { it.delete() }
        emit(DownloadState.Finished(apkFile))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emit(DownloadState.Error(e.message ?: "Не удалось скачать файл"))
    } finally {
        conn?.disconnect()
        partial?.delete()
    }
}

/** Строка SHA256SUMS.txt: «<сумма>  <файл>». */
internal fun checksumOf(sums: String, name: String): String? = sums.lineSequence()
    .map { it.trim().split(Regex("\\s+"), limit = 2) }
    .firstOrNull { it.size == 2 && it[1].removePrefix("*").removePrefix("./") == name && it[0].length == 64 }
    ?.get(0)?.lowercase()

/** Почему скачанный файл нельзя ставить поверх этого приложения; null — можно. */
private fun apkProblem(context: Context, apk: File): String? {
    fun signers(info: PackageInfo): Set<String> {
        val signing = info.signingInfo ?: return emptySet()
        val certificates = if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        return certificates.orEmpty().map { android.util.Base64.encodeToString(it.toByteArray(), android.util.Base64.NO_WRAP) }.toSet()
    }
    val packages = context.packageManager
    val archive = packages.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
        ?: return "Скачанный файл повреждён. Он удалён."
    if (archive.packageName != context.packageName) return "Это не MRTT. Файл удалён."
    val installed = packages.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    val own = signers(installed)
    val other = signers(archive)
    // Старые Android не отдают подпись файла; тогда её проверит сам установщик.
    if (own.isNotEmpty() && other.isNotEmpty() && own.none { it in other }) return "Подпись не совпала. Файл удалён."
    if (archive.longVersionCode < installed.longVersionCode) return "Эта сборка старее установленной. Файл удалён."
    return null
}

fun installApk(context: Context, apkFile: File) {
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    } catch (e: Exception) {
        Log.e(UPDATE_LOG_TAG, "Failed to install APK", e)
    }
}
