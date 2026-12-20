package com.mrtt.client

import org.json.JSONArray
import org.json.JSONObject

/** Категория ресурса, определённая MRTT Smart AI. */
enum class AiRegion(val label: String) {
    RUSSIAN("РФ"),
    FOREIGN("Зарубежный"),
    UNKNOWN("Неизвестно"),
}

/** Тип контента/трафика домена. */
enum class AiContentKind(val label: String) {
    CONTENT("Контент"),
    MEDIA("Видео / Изображения"),
    AD_TRACKER("Реклама / Трекер"),
}

/** Рекомендуемый или применённый маршрут. */
enum class AiRouteAction(val label: String) {
    DIRECT("Напрямую"),
    VPN("Через VPN"),
}

/** Действие по рекламе. */
enum class AiAdAction(val label: String) {
    ALLOW("Разрешить"),
    BLOCK("Блокировать"),
    IGNORE("Без изменений"),
}

/** Категория события в журнале AI. */
enum class AiLogCategory(val label: String) {
    SYSTEM("Система"),
    DNS("DNS"),
    ROUTING("Маршрут"),
    ADBLOCK("Реклама"),
    LEARNING("Обучение"),
    ROLLBACK("Откат"),
    ERROR("Ошибка"),
}

/** Состояние локальной нейросети Qwen3 0.6B GGUF. */
enum class AiModelPhase(val label: String) {
    NOT_DOWNLOADED("Не загружена"),
    DOWNLOADING("Скачивание"),
    DOWNLOADED("Скачана (выгружена)"),
    LOADING("Загрузка в RAM"),
    ACTIVE("Активна в RAM"),
    STOPPED("Остановлена"),
    ERROR("Ошибка"),
}

data class GgufMetadata(
    val version: Int = 0,
    val tensorCount: Long = 0L,
    val architecture: String = "",
    val modelName: String = "",
    val contextLength: Int = 0,
    val fileSizeBytes: Long = 0L,
)

data class AiModelStatus(
    val phase: AiModelPhase = AiModelPhase.NOT_DOWNLOADED,
    val modelId: String = "Qwen3-0.6B-Q4_K_M",
    val fileName: String = "Qwen3-0.6B-Q4_K_M.gguf",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val ramUsageMb: Int = 0,
    val nativeLlamaLoaded: Boolean = false,
    val metadata: GgufMetadata? = null,
    val error: String = "",
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class SmartAiSettings(
    val enabled: Boolean = false,
    val smartDnsEnabled: Boolean = true,
    val smartDnsAutoApply: Boolean = false,
    val smartRoutingEnabled: Boolean = true,
    val smartRoutingAutoApply: Boolean = false,
    val adDetectionEnabled: Boolean = true,
    val adDetectionAutoApply: Boolean = true,
    val selfLearningEnabled: Boolean = true,
    val autoRollbackEnabled: Boolean = true,
    val minAutoApplyConfidence: Float = 0.80f,
    val learningRate: Float = 0.08f,
    val maxRamMb: Int = 512,
    val cpuThreads: Int = 2,
    val batterySaverMode: Boolean = false,
    val customModelUrl: String = "",
    val customModelName: String = "",
    val activeApiProviderId: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("smart_dns_enabled", smartDnsEnabled)
        .put("smart_dns_auto_apply", smartDnsAutoApply)
        .put("smart_routing_enabled", smartRoutingEnabled)
        .put("smart_routing_auto_apply", smartRoutingAutoApply)
        .put("ad_detection_enabled", adDetectionEnabled)
        .put("ad_detection_auto_apply", adDetectionAutoApply)
        .put("self_learning_enabled", selfLearningEnabled)
        .put("auto_rollback_enabled", autoRollbackEnabled)
        .put("min_auto_apply_confidence", minAutoApplyConfidence.toDouble())
        .put("learning_rate", learningRate.toDouble())
        .put("max_ram_mb", maxRamMb)
        .put("cpu_threads", cpuThreads)
        .put("battery_saver_mode", batterySaverMode)
        .put("custom_model_url", customModelUrl)
        .put("custom_model_name", customModelName)
        .put("active_api_provider_id", activeApiProviderId)

    companion object {
        fun fromJson(o: JSONObject?): SmartAiSettings {
            if (o == null) return SmartAiSettings()
            return SmartAiSettings(
                enabled = o.optBoolean("enabled", false),
                smartDnsEnabled = o.optBoolean("smart_dns_enabled", true),
                smartDnsAutoApply = o.optBoolean("smart_dns_auto_apply", false),
                smartRoutingEnabled = o.optBoolean("smart_routing_enabled", true),
                smartRoutingAutoApply = o.optBoolean("smart_routing_auto_apply", false),
                adDetectionEnabled = o.optBoolean("ad_detection_enabled", true),
                adDetectionAutoApply = o.optBoolean("ad_detection_auto_apply", true),
                selfLearningEnabled = o.optBoolean("self_learning_enabled", true),
                autoRollbackEnabled = o.optBoolean("auto_rollback_enabled", true),
                minAutoApplyConfidence = o.optDouble("min_auto_apply_confidence", 0.80).toFloat().coerceIn(0.55f, 0.98f),
                learningRate = o.optDouble("learning_rate", 0.08).toFloat().coerceIn(0.01f, 0.30f),
                maxRamMb = o.optInt("max_ram_mb", 512).coerceIn(256, 1536),
                cpuThreads = o.optInt("cpu_threads", 2).coerceIn(1, 6),
                batterySaverMode = o.optBoolean("battery_saver_mode", false),
                customModelUrl = o.optString("custom_model_url", ""),
                customModelName = o.optString("custom_model_name", ""),
                activeApiProviderId = o.optString("active_api_provider_id", ""),
            )
        }
    }
}

/** Память AI о конкретном домене и накопленный опыт проверок. */
data class AiDomainMemory(
    val domain: String,
    val region: AiRegion,
    val contentKind: AiContentKind,
    val route: AiRouteAction,
    val adAction: AiAdAction,
    val preferredDnsPreset: String,
    val confidence: Float,
    val reason: String,
    val signals: List<String> = emptyList(),
    val hitCount: Int = 1,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val avgLatencyMs: Int = 0,
    val userCorrected: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("domain", domain)
        .put("region", region.name)
        .put("content_kind", contentKind.name)
        .put("route", route.name)
        .put("ad_action", adAction.name)
        .put("preferred_dns_preset", preferredDnsPreset)
        .put("confidence", confidence.toDouble())
        .put("reason", reason)
        .put("signals", JSONArray(signals))
        .put("hit_count", hitCount)
        .put("success_count", successCount)
        .put("failure_count", failureCount)
        .put("avg_latency_ms", avgLatencyMs)
        .put("user_corrected", userCorrected)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun fromJson(o: JSONObject): AiDomainMemory {
            val sigArr = o.optJSONArray("signals")
            val sigs = if (sigArr != null) List(sigArr.length()) { sigArr.optString(it) }.filter { it.isNotBlank() } else emptyList()
            return AiDomainMemory(
                domain = o.optString("domain"),
                region = runCatching { AiRegion.valueOf(o.optString("region")) }.getOrDefault(AiRegion.UNKNOWN),
                contentKind = runCatching { AiContentKind.valueOf(o.optString("content_kind")) }.getOrDefault(AiContentKind.CONTENT),
                route = runCatching { AiRouteAction.valueOf(o.optString("route")) }.getOrDefault(AiRouteAction.VPN),
                adAction = runCatching { AiAdAction.valueOf(o.optString("ad_action")) }.getOrDefault(AiAdAction.IGNORE),
                preferredDnsPreset = o.optString("preferred_dns_preset", "auto"),
                confidence = o.optDouble("confidence", 0.5).toFloat().coerceIn(0f, 1f),
                reason = o.optString("reason", ""),
                signals = sigs,
                hitCount = o.optInt("hit_count", 1),
                successCount = o.optInt("success_count", 0),
                failureCount = o.optInt("failure_count", 0),
                avgLatencyMs = o.optInt("avg_latency_ms", 0),
                userCorrected = o.optBoolean("user_corrected", false),
                updatedAtMs = o.optLong("updated_at_ms", 0L),
            )
        }
    }
}

/** Запись в истории решений AI. */
data class AiDecisionRecord(
    val id: String,
    val timestampMs: Long,
    val domain: String,
    val region: AiRegion,
    val contentKind: AiContentKind,
    val route: AiRouteAction,
    val adAction: AiAdAction,
    val dnsPreset: String,
    val confidence: Float,
    val applied: Boolean,
    val rolledBack: Boolean = false,
    val userCorrected: Boolean = false,
    val reason: String,
    val signals: List<String> = emptyList(),
    val outcome: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("timestamp_ms", timestampMs)
        .put("domain", domain)
        .put("region", region.name)
        .put("content_kind", contentKind.name)
        .put("route", route.name)
        .put("ad_action", adAction.name)
        .put("dns_preset", dnsPreset)
        .put("confidence", confidence.toDouble())
        .put("applied", applied)
        .put("rolled_back", rolledBack)
        .put("user_corrected", userCorrected)
        .put("reason", reason)
        .put("signals", JSONArray(signals))
        .put("outcome", outcome)

    companion object {
        fun fromJson(o: JSONObject): AiDecisionRecord {
            val sigArr = o.optJSONArray("signals")
            val sigs = if (sigArr != null) List(sigArr.length()) { sigArr.optString(it) }.filter { it.isNotBlank() } else emptyList()
            return AiDecisionRecord(
                id = o.optString("id"),
                timestampMs = o.optLong("timestamp_ms", 0L),
                domain = o.optString("domain"),
                region = runCatching { AiRegion.valueOf(o.optString("region")) }.getOrDefault(AiRegion.UNKNOWN),
                contentKind = runCatching { AiContentKind.valueOf(o.optString("content_kind")) }.getOrDefault(AiContentKind.CONTENT),
                route = runCatching { AiRouteAction.valueOf(o.optString("route")) }.getOrDefault(AiRouteAction.VPN),
                adAction = runCatching { AiAdAction.valueOf(o.optString("ad_action")) }.getOrDefault(AiAdAction.IGNORE),
                dnsPreset = o.optString("dns_preset", "auto"),
                confidence = o.optDouble("confidence", 0.5).toFloat(),
                applied = o.optBoolean("applied", false),
                rolledBack = o.optBoolean("rolled_back", false),
                userCorrected = o.optBoolean("user_corrected", false),
                reason = o.optString("reason", ""),
                signals = sigs,
                outcome = o.optString("outcome", ""),
            )
        }
    }
}

/** Запись подробного лога AI. */
data class AiLogEntry(
    val timestampMs: Long,
    val category: AiLogCategory,
    val domain: String,
    val message: String,
    val details: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp_ms", timestampMs)
        .put("category", category.name)
        .put("domain", domain)
        .put("message", message)
        .put("details", details)

    companion object {
        fun fromJson(o: JSONObject): AiLogEntry = AiLogEntry(
            timestampMs = o.optLong("timestamp_ms", 0L),
            category = runCatching { AiLogCategory.valueOf(o.optString("category")) }.getOrDefault(AiLogCategory.SYSTEM),
            domain = o.optString("domain", ""),
            message = o.optString("message", ""),
            details = o.optString("details", ""),
        )
    }
}

/** Снимок настроек MRTT перед изменением — используется для автоматического отката. */
data class AiRollbackSnapshot(
    val timestampMs: Long,
    val kind: String, // "dns" | "routing" | "adblock"
    val previousGoDnsPreset: String = "",
    val previousBypassRoutes: String = "",
    val previousWorkers: Int = -1,
    val previousAdBlockMaster: Int = -1,
    val targetDomain: String = "",
    val reason: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("timestamp_ms", timestampMs)
        .put("kind", kind)
        .put("previous_go_dns_preset", previousGoDnsPreset)
        .put("previous_bypass_routes", previousBypassRoutes)
        .put("previous_workers", previousWorkers)
        .put("previous_adblock_master", previousAdBlockMaster)
        .put("target_domain", targetDomain)
        .put("reason", reason)

    companion object {
        fun fromJson(o: JSONObject): AiRollbackSnapshot = AiRollbackSnapshot(
            timestampMs = o.optLong("timestamp_ms", 0L),
            kind = o.optString("kind", ""),
            previousGoDnsPreset = o.optString("previous_go_dns_preset", ""),
            previousBypassRoutes = o.optString("previous_bypass_routes", ""),
            previousWorkers = o.optInt("previous_workers", -1),
            previousAdBlockMaster = o.optInt("previous_adblock_master", -1),
            targetDomain = o.optString("target_domain", ""),
            reason = o.optString("reason", ""),
        )
    }
}

/** Результат бенчмарка DNS-пресетов MRTT. */
data class AiDnsProbeScore(
    val presetId: String,
    val title: String,
    val reachable: Boolean,
    val latencyMs: Int,
    val score: Float,
    val detail: String,
)

/** Сводная статистика для Dashboard вкладки AI. */
data class SmartAiStats(
    val totalAnalyzed: Int = 0,
    val memorizedDomains: Int = 0,
    val russianCount: Int = 0,
    val foreignCount: Int = 0,
    val directRoutesCount: Int = 0,
    val vpnRoutesCount: Int = 0,
    val adsDetectedCount: Int = 0,
    val mediaProtectedCount: Int = 0,
    val dnsSwitchesCount: Int = 0,
    val rollbacksCount: Int = 0,
    val manualCorrectionsCount: Int = 0,
    val trainingStepsCount: Int = 0,
    val avgConfidence: Float = 0f,
    val lastSelectedDns: String = "",
    val lastDnsReason: String = "",
)

enum class AiProposalKind {
    DOMAIN_RULE,
    DNS_PRESET,
    WORKERS_COUNT,
    ADBLOCK_TOGGLE,
    BOOST_TUNNEL,
    ROLLBACK,
}

enum class AiProposalState {
    PENDING,
    APPLIED,
    DISMISSED,
}

/** Предложенное нейросетью правило, которое пользователь может принять или отклонить в чате. */
data class AiProposedAction(
    val kind: AiProposalKind,
    val summary: String,
    val domain: String = "",
    val region: AiRegion = AiRegion.UNKNOWN,
    val contentKind: AiContentKind = AiContentKind.CONTENT,
    val route: AiRouteAction = AiRouteAction.VPN,
    val adAction: AiAdAction = AiAdAction.IGNORE,
    val dnsPreset: String = "auto",
    val extraBlockDomains: List<String> = emptyList(),
    val intParam: Int = 0,
    val boolParam: Boolean = false,
)

/** Сообщение во встроенном чате с MRTT Smart AI. */
data class AiChatMessage(
    val id: String,
    val timestampMs: Long,
    val fromUser: Boolean,
    val text: String,
    val siteSummary: String = "",
    val proposal: AiProposedAction? = null,
    val proposalState: AiProposalState = AiProposalState.PENDING,
)
