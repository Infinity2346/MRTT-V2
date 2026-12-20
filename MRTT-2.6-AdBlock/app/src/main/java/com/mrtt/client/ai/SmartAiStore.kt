package com.mrtt.client

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Постоянное хранилище MRTT Smart AI в сверхкомпактном бинарном формате `.bin`
 * (заголовок `MRTB` + GZIP-сжатие: в 10–20 раз меньше обычного JSON).
 * При первом чтении автоматически переносит старые `.json` файлы в `.bin` и удаляет `.json`.
 */
internal class SmartAiStore(context: Context) {
    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, "smart_ai")

    private val settingsFile = File(rootDir, "settings.bin")
    private val memoryFile = File(rootDir, "memory.bin")
    private val historyFile = File(rootDir, "history.bin")
    private val logsFile = File(rootDir, "logs.bin")
    private val snapshotsFile = File(rootDir, "snapshots.bin")
    private val apiProvidersFile = File(rootDir, "api_providers.bin")
    val weightsFile = File(rootDir, "domain_net_weights.bin")

    private val legacySettingsFile = File(rootDir, "settings.json")
    private val legacyMemoryFile = File(rootDir, "memory.json")
    private val legacyHistoryFile = File(rootDir, "history.json")
    private val legacyLogsFile = File(rootDir, "logs.json")
    private val legacySnapshotsFile = File(rootDir, "snapshots.json")
    private val legacyWeightsFile = File(rootDir, "domain_net_weights.json")

    private val lock = Any()

    companion object {
        private val BIN_MAGIC = byteArrayOf('M'.code.toByte(), 'R'.code.toByte(), 'T'.code.toByte(), 'B'.code.toByte(), 1)
        private const val MAX_MEMORY_DOMAINS = 2_000
        private const val MAX_HISTORY = 500
        private const val MAX_LOGS = 1_500
        private const val MAX_SNAPSHOTS = 30
    }

    init {
        rootDir.mkdirs()
        if (legacyWeightsFile.isFile && !weightsFile.isFile) {
            runCatching { legacyWeightsFile.delete() }
        }
    }

    fun loadSettings(): SmartAiSettings = synchronized(lock) {
        val raw = readBinOrMigrateLegacy(settingsFile, legacySettingsFile) ?: return SmartAiSettings()
        runCatching { SmartAiSettings.fromJson(JSONObject(raw)) }
            .getOrDefault(SmartAiSettings())
    }

    fun saveSettings(settings: SmartAiSettings) = synchronized(lock) {
        writeBinAtomic(settingsFile, settings.toJson().toString())
        if (legacySettingsFile.isFile) runCatching { legacySettingsFile.delete() }
    }

    fun loadMemory(): LinkedHashMap<String, AiDomainMemory> = synchronized(lock) {
        val out = LinkedHashMap<String, AiDomainMemory>()
        val raw = readBinOrMigrateLegacy(memoryFile, legacyMemoryFile) ?: return out
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = AiDomainMemory.fromJson(arr.getJSONObject(i))
                if (item.domain.isNotBlank()) out[item.domain] = item
            }
        }
        out
    }

    fun saveMemory(map: Map<String, AiDomainMemory>) = synchronized(lock) {
        val trimmed = map.values
            .sortedByDescending { it.updatedAtMs }
            .take(MAX_MEMORY_DOMAINS)
        val arr = JSONArray()
        for (item in trimmed) arr.put(item.toJson())
        writeBinAtomic(memoryFile, arr.toString())
        if (legacyMemoryFile.isFile) runCatching { legacyMemoryFile.delete() }
    }

    fun loadHistory(): MutableList<AiDecisionRecord> = synchronized(lock) {
        val out = mutableListOf<AiDecisionRecord>()
        val raw = readBinOrMigrateLegacy(historyFile, legacyHistoryFile) ?: return out
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                out.add(AiDecisionRecord.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveHistory(list: List<AiDecisionRecord>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_HISTORY)) arr.put(item.toJson())
        writeBinAtomic(historyFile, arr.toString())
        if (legacyHistoryFile.isFile) runCatching { legacyHistoryFile.delete() }
    }

    fun loadLogs(): MutableList<AiLogEntry> = synchronized(lock) {
        val out = mutableListOf<AiLogEntry>()
        val raw = readBinOrMigrateLegacy(logsFile, legacyLogsFile) ?: return out
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                out.add(AiLogEntry.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveLogs(list: List<AiLogEntry>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_LOGS)) arr.put(item.toJson())
        writeBinAtomic(logsFile, arr.toString())
        if (legacyLogsFile.isFile) runCatching { legacyLogsFile.delete() }
    }

    fun loadSnapshots(): MutableList<AiRollbackSnapshot> = synchronized(lock) {
        val out = mutableListOf<AiRollbackSnapshot>()
        val raw = readBinOrMigrateLegacy(snapshotsFile, legacySnapshotsFile) ?: return out
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                out.add(AiRollbackSnapshot.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveSnapshots(list: List<AiRollbackSnapshot>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_SNAPSHOTS)) arr.put(item.toJson())
        writeBinAtomic(snapshotsFile, arr.toString())
        if (legacySnapshotsFile.isFile) runCatching { legacySnapshotsFile.delete() }
    }

    fun loadApiProviders(): MutableList<AiApiProviderConfig> = synchronized(lock) {
        val out = mutableListOf<AiApiProviderConfig>()
        if (!apiProvidersFile.isFile) return out
        val raw = readCompressedBin(apiProvidersFile) ?: return out
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val cfg = AiApiProviderConfig.fromJson(arr.getJSONObject(i))
                if (cfg.baseUrl.isNotBlank()) out.add(cfg)
            }
        }
        out
    }

    fun saveApiProviders(list: List<AiApiProviderConfig>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list) arr.put(item.toJson())
        writeBinAtomic(apiProvidersFile, arr.toString())
    }

    fun clearMemoryAndHistory() = synchronized(lock) {
        runCatching { memoryFile.delete() }
        runCatching { historyFile.delete() }
        runCatching { legacyMemoryFile.delete() }
        runCatching { legacyHistoryFile.delete() }
    }

    /** Экспорт логов в TXT, JSON или CSV в cache/logs/ (разрешено в file_paths.xml). */
    fun exportLogs(logs: List<AiLogEntry>, format: String): File {
        val ext = when (format.lowercase()) {
            "json" -> "json"
            "csv" -> "csv"
            else -> "txt"
        }
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "mrtt-smart-ai-logs-$stamp.$ext")
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        val content = when (ext) {
            "json" -> {
                val arr = JSONArray()
                for (entry in logs) arr.put(entry.toJson())
                arr.toString(2)
            }
            "csv" -> buildString {
                appendLine("timestamp,category,domain,message,details")
                for (entry in logs) {
                    val ts = timeFmt.format(Date(entry.timestampMs))
                    appendLine(
                        listOf(ts, entry.category.name, entry.domain, entry.message, entry.details)
                            .joinToString(",") { csvEscape(it) }
                    )
                }
            }
            else -> buildString {
                appendLine("=== MRTT Smart AI Logs ($stamp) ===")
                appendLine("Записей: ${logs.size}")
                appendLine()
                for (entry in logs) {
                    val ts = timeFmt.format(Date(entry.timestampMs))
                    val dom = if (entry.domain.isNotBlank()) " [${entry.domain}]" else ""
                    appendLine("[$ts] [${entry.category.label}]$dom ${entry.message}")
                    if (entry.details.isNotBlank()) {
                        appendLine("    ${entry.details}")
                    }
                }
            }
        }
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    /** Экспорт памяти AI и истории решений в бинарный или JSON-файл. */
    fun exportMemory(
        memory: List<AiDomainMemory>,
        history: List<AiDecisionRecord>,
        settings: SmartAiSettings,
        trainingSteps: Int,
    ): File {
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "mrtt-smart-ai-memory-$stamp.bin")
        val memArr = JSONArray().apply { memory.forEach { put(it.toJson()) } }
        val histArr = JSONArray().apply { history.forEach { put(it.toJson()) } }
        val root = JSONObject()
            .put("exported_at", stamp)
            .put("training_steps", trainingSteps)
            .put("settings", settings.toJson())
            .put("memory", memArr)
            .put("history", histArr)
        writeBinAtomic(file, root.toString())
        return file
    }

    fun buildShareIntent(file: File, mimeType: String, title: String): Intent {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun csvEscape(raw: String): String {
        val escaped = raw.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ')
        return "\"$escaped\""
    }

    private fun readBinOrMigrateLegacy(binFile: File, legacyJsonFile: File): String? {
        if (binFile.isFile) {
            return readCompressedBin(binFile)
        }
        if (legacyJsonFile.isFile) {
            val text = runCatching { legacyJsonFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            writeBinAtomic(binFile, text)
            runCatching { legacyJsonFile.delete() }
            return text
        }
        return null
    }

    private fun readCompressedBin(file: File): String? = runCatching {
        FileInputStream(file).use { fis ->
            val header = ByteArray(BIN_MAGIC.size)
            val n = fis.read(header)
            if (n != BIN_MAGIC.size || !header.contentEquals(BIN_MAGIC)) {
                return@runCatching file.readText(Charsets.UTF_8)
            }
            GZIPInputStream(fis).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    }.getOrNull()

    private fun writeBinAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val compressed = ByteArrayOutputStream().use { bos ->
            bos.write(BIN_MAGIC)
            GZIPOutputStream(bos).use { gz ->
                gz.write(content.toByteArray(Charsets.UTF_8))
            }
            bos.toByteArray()
        }
        FileOutputStream(tmp).use { it.write(compressed) }
        if (!tmp.renameTo(target)) {
            target.writeBytes(compressed)
            tmp.delete()
        }
    }
}
