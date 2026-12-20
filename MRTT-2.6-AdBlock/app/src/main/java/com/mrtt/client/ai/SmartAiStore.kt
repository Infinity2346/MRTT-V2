package com.mrtt.client

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Постоянное хранилище MRTT Smart AI: настройки, память доменов, история
 * решений, подробные логи, снимки отката и экспорт в TXT/JSON/CSV.
 */
internal class SmartAiStore(context: Context) {
    private val appContext = context.applicationContext
    private val rootDir = File(appContext.filesDir, "smart_ai")
    private val settingsFile = File(rootDir, "settings.json")
    private val memoryFile = File(rootDir, "memory.json")
    private val historyFile = File(rootDir, "history.json")
    private val logsFile = File(rootDir, "logs.json")
    private val snapshotsFile = File(rootDir, "snapshots.json")
    val weightsFile = File(rootDir, "domain_net_weights.json")

    private val lock = Any()

    companion object {
        private const val MAX_MEMORY_DOMAINS = 2_000
        private const val MAX_HISTORY = 500
        private const val MAX_LOGS = 1_500
        private const val MAX_SNAPSHOTS = 30
    }

    init {
        rootDir.mkdirs()
    }

    fun loadSettings(): SmartAiSettings = synchronized(lock) {
        if (!settingsFile.isFile) return SmartAiSettings()
        runCatching { SmartAiSettings.fromJson(JSONObject(settingsFile.readText())) }
            .getOrDefault(SmartAiSettings())
    }

    fun saveSettings(settings: SmartAiSettings) = synchronized(lock) {
        writeAtomic(settingsFile, settings.toJson().toString(2))
    }

    fun loadMemory(): LinkedHashMap<String, AiDomainMemory> = synchronized(lock) {
        val out = LinkedHashMap<String, AiDomainMemory>()
        if (!memoryFile.isFile) return out
        runCatching {
            val arr = JSONArray(memoryFile.readText())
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
        writeAtomic(memoryFile, arr.toString())
    }

    fun loadHistory(): MutableList<AiDecisionRecord> = synchronized(lock) {
        val out = mutableListOf<AiDecisionRecord>()
        if (!historyFile.isFile) return out
        runCatching {
            val arr = JSONArray(historyFile.readText())
            for (i in 0 until arr.length()) {
                out.add(AiDecisionRecord.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveHistory(list: List<AiDecisionRecord>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_HISTORY)) arr.put(item.toJson())
        writeAtomic(historyFile, arr.toString())
    }

    fun loadLogs(): MutableList<AiLogEntry> = synchronized(lock) {
        val out = mutableListOf<AiLogEntry>()
        if (!logsFile.isFile) return out
        runCatching {
            val arr = JSONArray(logsFile.readText())
            for (i in 0 until arr.length()) {
                out.add(AiLogEntry.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveLogs(list: List<AiLogEntry>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_LOGS)) arr.put(item.toJson())
        writeAtomic(logsFile, arr.toString())
    }

    fun loadSnapshots(): MutableList<AiRollbackSnapshot> = synchronized(lock) {
        val out = mutableListOf<AiRollbackSnapshot>()
        if (!snapshotsFile.isFile) return out
        runCatching {
            val arr = JSONArray(snapshotsFile.readText())
            for (i in 0 until arr.length()) {
                out.add(AiRollbackSnapshot.fromJson(arr.getJSONObject(i)))
            }
        }
        out
    }

    fun saveSnapshots(list: List<AiRollbackSnapshot>) = synchronized(lock) {
        val arr = JSONArray()
        for (item in list.take(MAX_SNAPSHOTS)) arr.put(item.toJson())
        writeAtomic(snapshotsFile, arr.toString())
    }

    fun clearMemoryAndHistory() = synchronized(lock) {
        runCatching { memoryFile.delete() }
        runCatching { historyFile.delete() }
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

    /** Экспорт памяти AI и истории решений в JSON. */
    fun exportMemory(
        memory: List<AiDomainMemory>,
        history: List<AiDecisionRecord>,
        settings: SmartAiSettings,
        trainingSteps: Int,
    ): File {
        val dir = File(appContext.cacheDir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "mrtt-smart-ai-memory-$stamp.json")
        val memArr = JSONArray().apply { memory.forEach { put(it.toJson()) } }
        val histArr = JSONArray().apply { history.forEach { put(it.toJson()) } }
        val root = JSONObject()
            .put("exported_at", stamp)
            .put("training_steps", trainingSteps)
            .put("settings", settings.toJson())
            .put("memory", memArr)
            .put("history", histArr)
        file.writeText(root.toString(2), Charsets.UTF_8)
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

    private fun writeAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        tmp.renameTo(target)
    }
}
