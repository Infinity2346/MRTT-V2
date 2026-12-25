package com.mrtt.client

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Координатор MRTT Smart AI.
 *
 * Интегрируется с уже существующими компонентами MRTT без дублирования:
 * - DNS: [SettingsStore.DNS_PRESETS], [SettingsStore.saveGoDns], [GoDnsProbe], [NetworkDns]
 * - Маршрутизация: [RuDomainLists], [BypassRoutes], [SettingsStore.bypassRoutes]
 * - Блокировка рекламы: [AdBlock], [DnsRules], живые DNS-запросы из [AdBlockVpnService]
 *
 * Гарантии безопасности:
 * - При `settings.enabled == false` ничего не делает и не влияет на MRTT.
 * - Перед любым изменением DNS / маршрутов / AdBlock сохраняется снимок отката.
 * - Перед переключением DNS новый пресет обязательно проверяется через [GoDnsProbe];
 *   при ошибке или потере доступности выполняется автоматический откат.
 */
object SmartAiEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val liveAnalysisSemaphore = Semaphore(6)
    private val recentLiveSeen = ConcurrentHashMap<String, Long>()
    private val stateLock = Any()

    // Кэш правил AdBlock (чтобы не перечитывать 50 000+ строк с диска на каждом живом домене).
    private val adRulesLock = Any()
    @Volatile private var cachedAdRules: DnsRules = DnsRules.EMPTY
    @Volatile private var cachedAdStamp: Long = -1L
    @Volatile private var cachedAdAllow: Set<String> = emptySet()
    @Volatile private var lastDiskSaveMs: Long = 0L

    @Volatile private var initialized = false
    @Volatile private var appContext: Context? = null
    private lateinit var store: SmartAiStore
    private lateinit var net: OnDeviceDomainNet

    private val memoryMap = LinkedHashMap<String, AiDomainMemory>()
    private val historyList = mutableListOf<AiDecisionRecord>()
    private val logsList = mutableListOf<AiLogEntry>()
    private val snapshotsList = mutableListOf<AiRollbackSnapshot>()
    private val apiProvidersList = mutableListOf<AiApiProviderConfig>()

    private val _settings = MutableStateFlow(SmartAiSettings())
    val settings: StateFlow<SmartAiSettings> = _settings.asStateFlow()

    private val _memory = MutableStateFlow<List<AiDomainMemory>>(emptyList())
    val memory: StateFlow<List<AiDomainMemory>> = _memory.asStateFlow()

    private val _history = MutableStateFlow<List<AiDecisionRecord>>(emptyList())
    val history: StateFlow<List<AiDecisionRecord>> = _history.asStateFlow()

    private val _logs = MutableStateFlow<List<AiLogEntry>>(emptyList())
    val logs: StateFlow<List<AiLogEntry>> = _logs.asStateFlow()

    private val _dnsBenchmark = MutableStateFlow<List<AiDnsProbeScore>>(emptyList())
    val dnsBenchmark: StateFlow<List<AiDnsProbeScore>> = _dnsBenchmark.asStateFlow()

    private val _stats = MutableStateFlow(SmartAiStats())
    val stats: StateFlow<SmartAiStats> = _stats.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<AiChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<AiChatMessage>> = _chatMessages.asStateFlow()

    private val _apiProviders = MutableStateFlow<List<AiApiProviderConfig>>(emptyList())
    val apiProviders: StateFlow<List<AiApiProviderConfig>> = _apiProviders.asStateFlow()

    val modelStatus: StateFlow<AiModelStatus> = GgufModelManager.status

    @Volatile private var dnsSwitchesCount = 0
    @Volatile private var rollbacksCount = 0
    @Volatile private var lastSelectedDns = ""
    @Volatile private var lastDnsReason = ""

    private val PROTECTED_NEVER_BYPASS = setOf(
        "telegram.org", "t.me", "youtube.com", "youtu.be", "googlevideo.com",
        "ytimg.com", "instagram.com", "facebook.com", "x.com", "twitter.com",
        "discord.com", "openai.com", "chatgpt.com", "cloudflare.com", "google.com",
    )

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(stateLock) {
            if (initialized) return
            val ctx = context.applicationContext
            appContext = ctx
            store = SmartAiStore(ctx)
            net = OnDeviceDomainNet(store.weightsFile)
            val loadedSettings = store.loadSettings()
            _settings.value = loadedSettings
            memoryMap.clear()
            memoryMap.putAll(store.loadMemory())
            historyList.clear()
            historyList.addAll(store.loadHistory())
            logsList.clear()
            logsList.addAll(store.loadLogs())
            snapshotsList.clear()
            snapshotsList.addAll(store.loadSnapshots())
            apiProvidersList.clear()
            apiProvidersList.addAll(store.loadApiProviders())
            _apiProviders.value = apiProvidersList.toList()
            GgufModelManager.configureModel(ctx, loadedSettings.customModelUrl, loadedSettings.customModelName)
            publishLocked()
            initialized = true
        }
    }

    fun isEnabled(): Boolean = _settings.value.enabled

    @Volatile private var offOnDisk = false

    /**
     * Включён ли AI, не загружая его память, журнал и сеть. Пока он выключен, туннель их
     * не трогает. Включают его только через [updateSettings], а он загружает всё сам.
     */
    fun isEnabled(context: Context): Boolean {
        if (initialized) return _settings.value.enabled
        if (offOnDisk) return false
        val enabled = SmartAiStore(context).loadSettings().enabled
        offOnDisk = !enabled
        return enabled
    }

    fun activeApiProvider(): AiApiProviderConfig? {
        val id = _settings.value.activeApiProviderId
        if (id.isBlank()) return null
        return _apiProviders.value.firstOrNull { it.id == id }
    }

    fun addOrUpdateApiProvider(
        context: Context,
        config: AiApiProviderConfig,
        selectNow: Boolean = true,
    ) {
        ensureInitialized(context)
        synchronized(stateLock) {
            val idx = apiProvidersList.indexOfFirst { it.id == config.id }
            if (idx >= 0) apiProvidersList[idx] = config else apiProvidersList.add(0, config)
            store.saveApiProviders(apiProvidersList)
            _apiProviders.value = apiProvidersList.toList()
        }
        if (selectNow) {
            updateSettings(context) { it.copy(activeApiProviderId = config.id) }
        }
        appendLog(AiLogCategory.SYSTEM, "", "Сохранён API-провайдер: ${config.name}", "Модель: ${config.model}")
    }

    fun deleteApiProvider(context: Context, providerId: String) {
        ensureInitialized(context)
        synchronized(stateLock) {
            apiProvidersList.removeAll { it.id == providerId }
            store.saveApiProviders(apiProvidersList)
            _apiProviders.value = apiProvidersList.toList()
        }
        if (_settings.value.activeApiProviderId == providerId) {
            updateSettings(context) { it.copy(activeApiProviderId = "") }
        }
        appendLog(AiLogCategory.SYSTEM, "", "Удалён API-провайдер", providerId)
    }

    fun selectApiProvider(context: Context, providerIdOrEmptyForLocal: String) {
        ensureInitialized(context)
        updateSettings(context) { it.copy(activeApiProviderId = providerIdOrEmptyForLocal.trim()) }
        val label = activeApiProvider()?.let { "${it.name} (${it.model})" } ?: "Локальная модель (GGUF)"
        appendLog(AiLogCategory.SYSTEM, "", "Выбран движок чата AI: $label", "")
    }

    suspend fun refreshApiProviderModels(context: Context, providerId: String): String {
        ensureInitialized(context)
        val prov = _apiProviders.value.firstOrNull { it.id == providerId } ?: return "Провайдер не найден"
        val res = SmartAiApiClient.fetchLiveModels(prov.baseUrl, prov.apiKey)
        return res.fold(
            onSuccess = { live ->
                if (live.isEmpty()) return "Ни одна чат-модель не ответила на тестовый запрос"
                // Сохраняем ТОЛЬКО реально ответившие модели (отсортированы от самой быстрой!)
                val nextModel = live.first()
                addOrUpdateApiProvider(
                    context,
                    prov.copy(model = nextModel, availableModels = live),
                    selectNow = _settings.value.activeApiProviderId == prov.id,
                )
                "Проверено и добавлено рабочих моделей: ${live.size} (быстрейшая: $nextModel)"
            },
            onFailure = { "Не удалось загрузить список моделей: ${it.message}" },
        )
    }

    fun updateSettings(context: Context, transform: (SmartAiSettings) -> SmartAiSettings) {
        ensureInitialized(context)
        val prev = _settings.value
        val next = transform(prev)
        if (next == prev) return
        _settings.value = next
        store.saveSettings(next)
        if (prev.enabled != next.enabled) {
            TunnelManager.setSmartAiEnabled(next.enabled)
            appendLog(
                AiLogCategory.SYSTEM,
                "",
                if (next.enabled) "MRTT Smart AI включён" else "MRTT Smart AI выключен (обычный режим MRTT)",
                "Smart DNS=${next.smartDnsEnabled}, Smart Routing=${next.smartRoutingEnabled}, Ad Detection=${next.adDetectionEnabled}",
            )
            if (!next.enabled) {
                GgufModelManager.unload()
            }
        }
        recomputeStats()
    }

    // ───────────── Управление моделью Qwen3 0.6B GGUF ─────────────

    fun downloadModel(context: Context) {
        ensureInitialized(context)
        GgufModelManager.startDownload(context) { cat, msg, det -> appendLog(cat, "", msg, det) }
    }

    fun stopModelDownload(context: Context) {
        ensureInitialized(context)
        GgufModelManager.stopOrCancel()
        appendLog(AiLogCategory.SYSTEM, "", "Загрузка/работа модели остановлена", "")
    }

    fun loadModel(context: Context) {
        ensureInitialized(context)
        val cfg = _settings.value
        scope.launch {
            GgufModelManager.loadModel(context, cfg.maxRamMb, cfg.cpuThreads) { cat, msg, det -> appendLog(cat, "", msg, det) }
        }
    }

    fun unloadModel(context: Context) {
        ensureInitialized(context)
        GgufModelManager.unload { cat, msg, det -> appendLog(cat, "", msg, det) }
    }

    fun deleteModel(context: Context) {
        ensureInitialized(context)
        GgufModelManager.deleteModel(context) { cat, msg, det -> appendLog(cat, "", msg, det) }
    }

    fun setCustomModel(context: Context, rawUrl: String, customName: String = "", startDownloadNow: Boolean = false): String {
        ensureInitialized(context)
        val cleanUrl = rawUrl.trim()
        if (cleanUrl.isNotEmpty() && !cleanUrl.startsWith("https://", ignoreCase = true) && !cleanUrl.startsWith("http://", ignoreCase = true)) {
            return "Ссылка должна начинаться с https:// или http://"
        }
        updateSettings(context) {
            it.copy(customModelUrl = cleanUrl, customModelName = customName.trim())
        }
        GgufModelManager.configureModel(context, cleanUrl, customName.trim())
        if (cleanUrl.isEmpty()) {
            appendLog(AiLogCategory.SYSTEM, "", "Выбрана модель по умолчанию: Qwen3-0.6B-Q4_K_M", "")
            return "Возвращена модель по умолчанию (Qwen3-0.6B-Q4_K_M)"
        }
        appendLog(AiLogCategory.SYSTEM, "", "Настроена своя модель GGUF", cleanUrl)
        if (startDownloadNow) {
            GgufModelManager.startDownload(context) { cat, msg, det -> appendLog(cat, "", msg, det) }
            return "Начата загрузка своей модели…"
        }
        return "Ссылка на свою модель сохранена"
    }

    // ───────────── Живое наблюдение за DNS-запросами (из AdBlockVpnService) ─────────────

    fun observeLiveDomain(context: Context, rawDomain: String, blockedByExistingFilter: Boolean) {
        if (!isEnabled(context)) return
        ensureInitialized(context)
        if (!_settings.value.enabled) return
        val domain = ListParser.domainFromInput(rawDomain) ?: return
        if (shouldThrottleForBattery(context)) return
        val adHitNow = AdSignatureEngine.match(domain).isAd
        // Сразу пропускаем мёртвый сайт в circuit-breaker кэше, чтобы не тратить CPU/DNS/туннель!
        if (!adHitNow && SmartAiTrafficGuardian.isDomainInDeadCache(domain)) return
        val now = SystemClock.elapsedRealtime()
        val prev = recentLiveSeen[domain]
        // Если внезапно появилась реклама — не ждём cooldown, вырезаем мгновенно!
        if (!adHitNow && prev != null && now - prev < 20_000L) return
        recentLiveSeen[domain] = now
        if (recentLiveSeen.size > 4000) recentLiveSeen.clear()

        scope.launch {
            if (!liveAnalysisSemaphore.tryAcquire()) return@launch
            try {
                analyzeDomain(
                    context = context,
                    rawInput = domain,
                    allowAutoApply = true,
                    observedBlocked = blockedByExistingFilter,
                )
            } catch (e: Exception) {
                appendLog(AiLogCategory.ERROR, domain, "Ошибка анализа живого домена", e.message.orEmpty())
            } finally {
                liveAnalysisSemaphore.release()
            }
        }
    }

    private val logsSavePending = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun cachedAdVerdict(adBlock: AdBlock, domain: String): Pair<Boolean, Boolean> {
        val activeFile = adBlock.active
        val stamp = if (activeFile.isFile) activeFile.lastModified() xor activeFile.length() else 0L
        if (stamp != cachedAdStamp) {
            synchronized(adRulesLock) {
                if (stamp != cachedAdStamp) {
                    cachedAdRules = if (activeFile.isFile) runCatching { DnsRules.load(activeFile) }.getOrDefault(DnsRules.EMPTY) else DnsRules.EMPTY
                    cachedAdAllow = runCatching { adBlock.allowDomains().map { it.lowercase() }.toSet() }.getOrDefault(emptySet())
                    cachedAdStamp = stamp
                }
            }
        }
        val allow = domain in cachedAdAllow
        val blocked = !allow && cachedAdRules.matches(domain)
        return blocked to allow
    }

    // ───────────── Анализ домена / сайта и принятие решения ─────────────

    suspend fun analyzeDomain(
        context: Context,
        rawInput: String,
        allowAutoApply: Boolean = false,
        observedBlocked: Boolean? = null,
    ): AiDecisionRecord? = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val cfg = _settings.value
        val domain = ListParser.domainFromInput(rawInput) ?: return@withContext null

        val adBlock = AdBlock(context.filesDir)
        val settingsStore = SettingsStore(context)
        val currentBypass = runCatching { settingsStore.bypassRoutes.first() }.getOrDefault("")
        // Разбор списка кэшируется: строки длинные, а проверка идёт на каждый домен.
        val bypassSet = BypassRuleSet.of(currentBypass)

        val inRuLists = RuDomainLists.isStrictlyRussianDomain(domain)
        val (cachedBlocked, inAdAllow) = cachedAdVerdict(adBlock, domain)
        val inAdBlock = observedBlocked ?: cachedBlocked
        val inBypass = domain in bypassSet

        val features = OnDeviceDomainNet.Features(
            domain = domain,
            inRuLists = inRuLists,
            inAdBlockLists = inAdBlock,
            inAdBlockAllow = inAdAllow,
            inBypassRoutes = inBypass,
        )
        val pred = net.predict(features)
        val existing = synchronized(stateLock) { memoryMap[domain] }

        // Если пользователь ранее вручную исправил этот домен — уважаем его выбор и подкрепляем память.
        val region: AiRegion
        val contentKind: AiContentKind
        val route: AiRouteAction
        val adAction: AiAdAction
        val dnsPreset: String
        val confidence: Float
        val signals = pred.signals.toMutableList()

        val adSig = AdSignatureEngine.match(domain)
        if (adSig.signature.isNotBlank()) signals.add(0, adSig.signature)

        var adaptiveDecision: SmartAiTrafficGuardian.AdaptiveDecision? = null

        if (existing != null && existing.userCorrected && !adSig.isAd) {
            region = existing.region
            contentKind = existing.contentKind
            route = existing.route
            adAction = existing.adAction
            dnsPreset = existing.preferredDnsPreset
            confidence = 0.99f
            signals.add(0, "Ручное исправление пользователя в памяти AI")
        } else {
            val isRussianGuess = pred.pRussian >= 0.58f || inRuLists
            val isGeoAi = SmartAiDnsRacer.isGeoAiDomain(domain)
            val isProtectedForeign = PROTECTED_NEVER_BYPASS.any { domain == it || domain.endsWith(".$it") } || isGeoAi
            val isMediaGuess = !adSig.isAd && pred.pMedia >= 0.55f

            val currentGlobalDns = runCatching { settingsStore.goDnsPreset.first() }.getOrDefault("auto")
            // Живой трафик: DNS каждому сайту подбирает Go, сравнивая, с каким сайт
            // реально открывается (go_client/site_dns.go). Своя гонка — только для ручной проверки.
            val pickDnsHere = cfg.smartDnsEnabled && observedBlocked == null
            val raced = if (pickDnsHere && !isMediaGuess) {
                SmartAiDnsRacer.pickFastestDnsForDomain(
                    domain = domain,
                    isRussian = isRussianGuess,
                    preferUnlockDns = isGeoAi,
                )
            } else null

            val activeDnsFailed = raced != null && raced.presetId != currentGlobalDns &&
                SmartAiTrafficGuardian.isDnsDegraded(currentGlobalDns)
            if (raced != null) {
                SmartAiTrafficGuardian.recordDnsOutcome(raced.presetId, domain, ok = true, latencyMs = raced.latencyMs)
                signals.add("Быстрый DNS для $domain: ${raced.title} (${raced.latencyMs} мс)")
            } else if (pickDnsHere) {
                SmartAiTrafficGuardian.recordDnsOutcome(currentGlobalDns, domain, ok = false, latencyMs = 1500)
            }

            // Проверяем реальный доступ к сайту: если сайт не пускает (403/451/обрыв/блок),
            // Smart AI увидит это и автоматически переключит DNS!
            var directOk = true
            var directMs = 0
            var tunnelOk = true
            var nxDomain = false
            var httpStatus = 200
            val inGameMode = SmartAiTrafficGuardian.isGameModeActive()
            val shouldProbeAccess = !adSig.isAd && !isMediaGuess && !inGameMode && allowAutoApply &&
                (isGeoAi || isRussianGuess || activeDnsFailed)
            if (shouldProbeAccess) {
                if (isGeoAi) {
                    val probe = SmartAiChat.probeWebsite(domain)
                    httpStatus = if (probe.reachable) probe.statusCode else 0
                    directOk = probe.reachable && !probe.viaTunnel && probe.statusCode < 400
                    tunnelOk = probe.reachable && probe.statusCode < 500
                    directMs = probe.latencyMs
                    if (!probe.reachable || probe.statusCode == 403 || probe.statusCode == 451) {
                        SmartAiTrafficGuardian.recordDnsOutcome(currentGlobalDns, domain, ok = false, latencyMs = 1500)
                    }
                } else if (isRussianGuess && !isProtectedForeign) {
                    val resolvedIp = runCatching { java.net.InetAddress.getByName(domain).hostAddress }.getOrNull()
                    if (resolvedIp == null) {
                        nxDomain = true
                        directOk = false
                        tunnelOk = false
                    } else {
                        val quickProbe = runCatching {
                            val t0 = SystemClock.elapsedRealtime()
                            java.net.Socket().use { s ->
                                s.connect(java.net.InetSocketAddress(resolvedIp, 443), 900)
                            }
                            (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
                        }.getOrDefault(-1)
                        directOk = quickProbe > 0
                        directMs = if (quickProbe > 0) quickProbe else 2600
                        if (!directOk) {
                            val probe = SmartAiChat.probeWebsite(domain)
                            httpStatus = if (probe.reachable) probe.statusCode else 0
                            tunnelOk = probe.reachable && probe.statusCode < 500
                        }
                    }
                }
            }

            // Если сайт отказал в доступе (403/451/блок) — принудительно ищем ДРУГОЙ рабочий DNS!
            val siteRefusedAccess = httpStatus == 403 || httpStatus == 451 || (isGeoAi && httpStatus == 0)
            val effectiveRaced = if (siteRefusedAccess && pickDnsHere) {
                SmartAiDnsRacer.pickFastestDnsForDomain(
                    domain = domain,
                    isRussian = isRussianGuess,
                    preferUnlockDns = true,
                    forceRefresh = true,
                ) ?: raced
            } else raced

            val decision = SmartAiTrafficGuardian.evaluateScenario(
                SmartAiTrafficGuardian.LiveTrafficSignal(
                    domain = domain,
                    isRussian = isRussianGuess,
                    isProtectedForeign = isProtectedForeign,
                    isGeoAi = isGeoAi,
                    isMedia = isMediaGuess,
                    directReachable = directOk,
                    directLatencyMs = directMs,
                    tunnelReachable = tunnelOk,
                    dnsNxDomain = nxDomain,
                    httpStatus = httpStatus,
                    activeDnsId = currentGlobalDns,
                    activeDnsFailed = activeDnsFailed || siteRefusedAccess,
                    fastestDnsId = effectiveRaced?.presetId.orEmpty(),
                    fastestDnsMs = effectiveRaced?.latencyMs ?: 0,
                    inAdAllow = inAdAllow,
                    repeatCount = (existing?.hitCount ?: 0) + 1,
                )
            )
            adaptiveDecision = decision
            signals.add(0, "${decision.scenario.label}: ${decision.reason}")

            region = when {
                isRussianGuess -> AiRegion.RUSSIAN
                pred.pRussian <= 0.42f || isProtectedForeign -> AiRegion.FOREIGN
                else -> AiRegion.UNKNOWN
            }
            contentKind = decision.contentKind
            route = decision.route
            adAction = decision.adAction
            dnsPreset = decision.dnsPreset

            val margin = maxOf(
                kotlin.math.abs(pred.pRussian - 0.5f),
                kotlin.math.abs(pred.pAdTracker - 0.5f),
                kotlin.math.abs(pred.pDirect - 0.5f),
            )
            confidence = if (adSig.isAd) adSig.confidence else (0.55f + margin * 0.88f).coerceIn(0.55f, 0.98f)

            // Непрерывное online-дообучение нейросети прямо на реальном трафике!
            if (cfg.selfLearningEnabled) {
                net.trainOnline(
                    f = features,
                    targetRussian = decision.trainTargetRussian,
                    targetAdTracker = decision.trainTargetAd,
                    targetMedia = decision.trainTargetMedia,
                    targetDirect = decision.trainTargetDirect,
                    learningRate = 0.04f,
                    epochs = 1,
                )
            }
        }

        if (cfg.enabled && region != AiRegion.UNKNOWN && confidence >= 0.8f) {
            TunnelManager.sendSiteRegion(domain, russian = region == AiRegion.RUSSIAN)
        }

        val reason = buildString {
            append("${region.label}, ${contentKind.label} -> ${route.label}")
            if (adAction == AiAdAction.BLOCK) append(", AdBlock: Блокировать")
            else if (contentKind == AiContentKind.MEDIA) append(", медиа защищено от ложной блокировки")
            if (dnsPreset.isNotBlank() && observedBlocked == null) append("; DNS: ${SettingsStore.goDnsDisplay(dnsPreset).title}")
            if (signals.isNotEmpty()) {
                append(" (${signals.take(3).joinToString("; ")})")
            }
        }

        var applied = false
        var rolledBack = false
        var outcome = "Рекомендация сформирована"

        if (allowAutoApply && cfg.enabled && (confidence >= cfg.minAutoApplyConfidence || adaptiveDecision?.shouldAutoBlockAd == true)) {
            // Внутри туннеля рекламу распознаёт Go по нескольким признакам сразу;
            // одного похожего имени мало, так закрывались и обычные сайты.
            if (!TunnelManager.running.value && cfg.adDetectionEnabled && (cfg.adDetectionAutoApply || adaptiveDecision?.shouldAutoBlockAd == true) && adAction == AiAdAction.BLOCK && !inAdBlock && !inAdAllow) {
                val ok = safeApplyAdBlock(adBlock, domain, block = true, cfg.autoRollbackEnabled)
                if (ok) {
                    applied = true
                    outcome = "Реклама вырезана в AdBlock MRTT"
                }
            }
            if (adaptiveDecision?.scenario == SmartAiTrafficGuardian.TrafficScenario.GAME_DIRECT_LOW_PING && !inBypass) {
                if (safeApplyDirectRoute(settingsStore, domain, cfg.autoRollbackEnabled, direct = true)) {
                    applied = true
                    outcome = "Игра: прямой путь к серверу (минимальный пинг)"
                }
            }
            if ((adaptiveDecision?.scenario == SmartAiTrafficGuardian.TrafficScenario.GAME_BROKEN_DOMAIN_VPN_BYPASS ||
                adaptiveDecision?.scenario == SmartAiTrafficGuardian.TrafficScenario.GAME_PING_SPIKE_STABILIZE) && inBypass
            ) {
                if (safeApplyDirectRoute(settingsStore, domain, cfg.autoRollbackEnabled, direct = false)) {
                    applied = true
                    outcome = "Игра: обход через VPN для стабильного пинга"
                }
            }
            if (adaptiveDecision?.scenario == SmartAiTrafficGuardian.TrafficScenario.RU_SLOW_FALLBACK_VPN && inBypass) {
                if (safeApplyDirectRoute(settingsStore, domain, cfg.autoRollbackEnabled, direct = false)) {
                    applied = true
                    outcome = "РФ-сайт тормозит напрямую -> переведён на VPN"
                }
            }
            if (adaptiveDecision?.shouldBoostTunnel == true) {
                boostTunnelForSlowMedia(context, domain)
                applied = true
                outcome = "Туннель ускорен для загрузки медиа/файла"
            }
            if (cfg.smartRoutingEnabled && cfg.smartRoutingAutoApply && route == AiRouteAction.DIRECT && !inBypass &&
                !PROTECTED_NEVER_BYPASS.any { domain == it || domain.endsWith(".$it") }
            ) {
                val ok = safeApplyDirectRoute(settingsStore, domain, cfg.autoRollbackEnabled)
                if (ok) {
                    applied = true
                    outcome = "Добавлен в прямой маршрут (BypassRoutes)"
                } else if (cfg.autoRollbackEnabled) {
                    rolledBack = true
                    outcome = "Откат небезопасного маршрута"
                }
            }
        }

        // Самостоятельное обучение: подкрепляем веса нейросети по уверенному/подтверждённому результату.
        if (cfg.selfLearningEnabled && !rolledBack && (existing?.userCorrected != true) && confidence >= 0.78f) {
            net.trainOnline(
                f = features,
                targetRussian = if (region == AiRegion.RUSSIAN) 1f else 0f,
                targetAdTracker = if (contentKind == AiContentKind.AD_TRACKER) 1f else 0f,
                targetMedia = if (contentKind == AiContentKind.MEDIA) 1f else 0f,
                targetDirect = if (route == AiRouteAction.DIRECT) 1f else 0f,
                learningRate = cfg.learningRate * 0.35f,
                epochs = 1,
            )
        }

        val updatedMemory = AiDomainMemory(
            domain = domain,
            region = region,
            contentKind = contentKind,
            route = route,
            adAction = adAction,
            preferredDnsPreset = dnsPreset,
            confidence = confidence,
            reason = reason,
            signals = signals,
            hitCount = (existing?.hitCount ?: 0) + 1,
            successCount = (existing?.successCount ?: 0) + if (!rolledBack) 1 else 0,
            failureCount = (existing?.failureCount ?: 0) + if (rolledBack) 1 else 0,
            avgLatencyMs = existing?.avgLatencyMs ?: 0,
            userCorrected = existing?.userCorrected == true,
            updatedAtMs = System.currentTimeMillis(),
        )
        val record = AiDecisionRecord(
            id = UUID.randomUUID().toString().take(8),
            timestampMs = System.currentTimeMillis(),
            domain = domain,
            region = region,
            contentKind = contentKind,
            route = route,
            adAction = adAction,
            dnsPreset = dnsPreset,
            confidence = confidence,
            applied = applied,
            rolledBack = rolledBack,
            userCorrected = existing?.userCorrected == true,
            reason = reason,
            signals = signals,
            outcome = outcome,
        )

        synchronized(stateLock) {
            memoryMap[domain] = updatedMemory
            historyList.add(0, record)
            if (historyList.size > 500) historyList.subList(500, historyList.size).clear()
            val nowMs = SystemClock.elapsedRealtime()
            if (!allowAutoApply || nowMs - lastDiskSaveMs >= 4000L) {
                store.saveMemory(memoryMap)
                store.saveHistory(historyList)
                lastDiskSaveMs = nowMs
            }
            publishLocked()
        }

        val cat = when {
            rolledBack -> AiLogCategory.ROLLBACK
            adAction == AiAdAction.BLOCK -> AiLogCategory.ADBLOCK
            else -> AiLogCategory.ROUTING
        }
        appendLog(cat, domain, "${route.label} · ${region.label} · ${contentKind.label} (${(confidence * 100).toInt()}%)", reason)
        record
    }

    // ───────────── Smart DNS: бенчмарк существующих DNS-пресетов MRTT + безопасный выбор + откат ─────────────

    /**
     * Сравнивает DNS и показывает самый быстрый. DNS в настройках не меняет: свой DNS
     * выбирает пользователь, а при «Авто DNS» он подбирается каждому сайту отдельно.
     */
    suspend fun runSmartDnsBenchmarkAndSelect(
        context: Context,
    ): AiDnsProbeScore? = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        if (_busy.value) return@withContext null
        _busy.value = true
        try {
            val settingsStore = SettingsStore(context)
            val networkDns = NetworkDns.current(context)
            val candidateIds = listOf(
                "auto", "operator", "yandex", "nsdi", "cloudflare", "google",
                "adguard", "doh-yandex", "doh-cloudflare", "doh-google",
            )
            val scores = coroutineScope {
                candidateIds.map { id ->
                    async {
                        val started = SystemClock.elapsedRealtime()
                        val res = GoDnsProbe.checkPreset(id, timeoutMs = 2000, networkDns = networkDns)
                        val elapsed = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                        val latencyPenalty = (elapsed / 25f).coerceAtMost(60f)
                        val bonus = when {
                            id == "auto" -> 12f
                            id.startsWith("doh-") -> 8f
                            id == "yandex" || id == "nsdi" -> 6f
                            else -> 0f
                        }
                        val score = if (res.reachable) (100f - latencyPenalty + bonus).coerceIn(1f, 120f) else 0f
                        AiDnsProbeScore(
                            presetId = id,
                            title = SettingsStore.goDnsDisplay(id).title,
                            reachable = res.reachable,
                            latencyMs = elapsed,
                            score = score,
                            detail = res.statusText,
                        )
                    }
                }.awaitAll()
            }.sortedByDescending { it.score }

            _dnsBenchmark.value = scores
            val best = scores.firstOrNull { it.reachable }
            if (best == null) {
                appendLog(AiLogCategory.DNS, "", "Ни один из проверенных DNS-пресетов не ответил", "Текущий DNS оставлен без изменений")
                return@withContext null
            }
            lastSelectedDns = best.presetId
            lastDnsReason = "Быстрее всех ${best.title}: доступен (${best.latencyMs} мс, рейтинг ${best.score.toInt()})"
            appendLog(AiLogCategory.DNS, "", lastDnsReason, best.detail)

            recomputeStats()
            best
        } finally {
            _busy.value = false
        }
    }

    private suspend fun safeApplyDnsPreset(
        context: Context,
        settingsStore: SettingsStore,
        newPreset: String,
        networkDns: List<String>,
    ): Boolean {
        val prevPreset = runCatching { settingsStore.goDnsPreset.first() }.getOrDefault("operator")
        if (prevPreset == newPreset) return true

        val snapshot = AiRollbackSnapshot(
            timestampMs = System.currentTimeMillis(),
            kind = "dns",
            previousGoDnsPreset = prevPreset,
            reason = "Smart DNS: $prevPreset -> $newPreset",
        )
        pushSnapshot(snapshot)

        return try {
            settingsStore.saveGoDns(newPreset)
            // Пост-проверка после применения: если туннель выключен и DNS недоступен — откат.
            // При активном туннеле (под белыми списками прямой UDP к 1.1.1.1/Xbox может резаться оператором)
            // не делаем ложный откат рабочего туннельного DNS.
            val verify = GoDnsProbe.checkPreset(newPreset, timeoutMs = 2500, networkDns = networkDns)
            if (!verify.reachable && !TunnelManager.running.value && _settings.value.autoRollbackEnabled) {
                settingsStore.saveGoDns(prevPreset)
                rollbacksCount++
                appendLog(
                    AiLogCategory.ROLLBACK,
                    "",
                    "Автооткат DNS: $newPreset -> $prevPreset",
                    "Проверка после применения не прошла (${verify.statusText})",
                )
                recomputeStats()
                false
            } else {
                dnsSwitchesCount++
                appendLog(
                    AiLogCategory.DNS,
                    "",
                    "Применён DNS-пресет: ${SettingsStore.goDnsDisplay(newPreset).title}",
                    "Предыдущий ($prevPreset) сохранён в снимке отката",
                )
                recomputeStats()
                true
            }
        } catch (e: Exception) {
            if (_settings.value.autoRollbackEnabled) {
                runCatching { settingsStore.saveGoDns(prevPreset) }
                rollbacksCount++
                appendLog(AiLogCategory.ROLLBACK, "", "Автооткат DNS после ошибки", e.message.orEmpty())
                recomputeStats()
            }
            false
        }
    }

    private fun safeApplyAdBlock(adBlock: AdBlock, domain: String, block: Boolean, autoRollback: Boolean): Boolean {
        return try {
            if (block) {
                adBlock.addCustom(domain)
                appendLog(AiLogCategory.ADBLOCK, domain, "Добавлен в AdBlock MRTT", "Автоматическое применение AI")
            } else {
                adBlock.addAllow(domain)
                appendLog(AiLogCategory.ADBLOCK, domain, "Добавлен в исключения AdBlock MRTT", "Защита от ложного срабатывания")
            }
            true
        } catch (e: Exception) {
            if (autoRollback) {
                runCatching { if (block) adBlock.removeCustom(domain) else adBlock.removeAllow(domain) }
            }
            false
        }
    }

    private suspend fun safeApplyDirectRoute(
        settingsStore: SettingsStore,
        domain: String,
        autoRollback: Boolean,
        direct: Boolean = true,
    ): Boolean {
        if (direct && PROTECTED_NEVER_BYPASS.any { domain == it || domain.endsWith(".$it") }) {
            appendLog(AiLogCategory.ROLLBACK, domain, "Заблокировано опасное исключение из VPN", "Защищённый зарубежный сервис")
            return false
        }
        // «Только выбранные сайты через VPN» — выбор пользователя, ИИ его не меняет.
        if (runCatching { settingsStore.routeWhitelist.first() }.getOrDefault(false)) return false
        // Действует сразу для новых соединений; запись ниже — для следующих подключений.
        TunnelManager.sendSiteRoute(domain, direct)
        val prev = runCatching { settingsStore.bypassRoutes.first() }.getOrDefault("")
        val lines = prev.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val alreadyPresent = lines.any { it.equals(domain, ignoreCase = true) }
        if (direct && alreadyPresent) return true
        if (!direct && !alreadyPresent) return true
        if (direct && lines.size >= BypassRoutes.MAX_RULES) return false

        pushSnapshot(
            AiRollbackSnapshot(
                timestampMs = System.currentTimeMillis(),
                kind = "routing",
                previousBypassRoutes = prev,
                targetDomain = domain,
                reason = if (direct) "Smart Routing: прямой маршрут для $domain" else "Smart Routing: перевод $domain на VPN",
            )
        )
        return try {
            if (direct) {
                lines.add(domain)
            } else {
                lines.removeAll { it.equals(domain, ignoreCase = true) }
            }
            settingsStore.saveBypassRoutes(lines.joinToString("\n"))
            appendLog(
                AiLogCategory.ROUTING,
                domain,
                if (direct) "Добавлен в прямой маршрут (BypassRoutes)" else "Удалён из BypassRoutes (переведён на VPN)",
                "Снимок предыдущих маршрутов сохранён",
            )
            true
        } catch (e: Exception) {
            if (autoRollback) {
                runCatching { settingsStore.saveBypassRoutes(prev) }
                rollbacksCount++
                appendLog(AiLogCategory.ROLLBACK, domain, "Автооткат BypassRoutes после ошибки", e.message.orEmpty())
                recomputeStats()
            }
            false
        }
    }

    /** Ручной откат последнего сохранённого изменения AI. */
    suspend fun rollbackLastChange(context: Context): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val snap = synchronized(stateLock) {
            if (snapshotsList.isEmpty()) return@withContext "Нет сохранённых снимков для отката"
            snapshotsList.removeAt(0).also { store.saveSnapshots(snapshotsList) }
        }
        val settingsStore = SettingsStore(context)
        when (snap.kind) {
            "dns" -> if (snap.previousGoDnsPreset.isNotBlank()) {
                settingsStore.saveGoDns(snap.previousGoDnsPreset)
            }
            "routing" -> {
                settingsStore.saveBypassRoutes(snap.previousBypassRoutes)
                if (snap.targetDomain.isNotBlank()) {
                    val wasDirect = BypassRuleSet.of(snap.previousBypassRoutes).contains(snap.targetDomain.trim().lowercase())
                    TunnelManager.sendSiteRoute(snap.targetDomain, wasDirect)
                }
            }
            "workers" -> if (snap.previousWorkers > 0) {
                settingsStore.saveTransportWorkers(settingsStore.currentProfileId.first(), snap.previousWorkers)
            }
            "adblock" -> if (snap.previousAdBlockMaster >= 0) {
                AdBlock(context.filesDir).change(enabled = snap.previousAdBlockMaster == 1)
            }
        }
        rollbacksCount++
        appendLog(AiLogCategory.ROLLBACK, snap.targetDomain, "Восстановлены предыдущие настройки (${snap.kind})", snap.reason)
        recomputeStats()
        "Откат выполнен: ${snap.reason}"
    }

    // ───────────── Ручное исправление решения пользователем + немедленное дообучение нейросети ─────────────

    suspend fun applyManualCorrection(
        context: Context,
        rawDomain: String,
        region: AiRegion,
        contentKind: AiContentKind,
        route: AiRouteAction,
        adAction: AiAdAction,
        dnsPreset: String,
        applyToMrttNow: Boolean = true,
    ): AiDomainMemory? = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val domain = ListParser.domainFromInput(rawDomain) ?: return@withContext null
        val settingsStore = SettingsStore(context)
        val adBlock = AdBlock(context.filesDir)

        val currentBypass = runCatching { settingsStore.bypassRoutes.first() }.getOrDefault("")
        val features = OnDeviceDomainNet.Features(
            domain = domain,
            inRuLists = RuDomainLists.isStrictlyRussianDomain(domain),
            inAdBlockLists = runCatching { adBlock.verdict(domain).blocked }.getOrDefault(false),
            inAdBlockAllow = runCatching { adBlock.verdict(domain).allowed }.getOrDefault(false),
            inBypassRoutes = BypassRuleSet.of(currentBypass).contains(domain.lowercase()),
        )

        val loss = net.trainOnline(
            f = features,
            targetRussian = if (region == AiRegion.RUSSIAN) 1f else 0f,
            targetAdTracker = if (contentKind == AiContentKind.AD_TRACKER || adAction == AiAdAction.BLOCK) 1f else 0f,
            targetMedia = if (contentKind == AiContentKind.MEDIA) 1f else 0f,
            targetDirect = if (route == AiRouteAction.DIRECT) 1f else 0f,
            learningRate = _settings.value.learningRate,
            epochs = 5,
        )

        if (applyToMrttNow) {
            when (adAction) {
                AiAdAction.BLOCK -> runCatching { adBlock.addCustom(domain) }
                AiAdAction.ALLOW -> runCatching { adBlock.addAllow(domain) }
                AiAdAction.IGNORE -> Unit
            }
            if (route == AiRouteAction.DIRECT) {
                safeApplyDirectRoute(settingsStore, domain, _settings.value.autoRollbackEnabled)
            } else {
                TunnelManager.sendSiteRoute(domain, direct = false)
                // Убираем домен из BypassRoutes, если пользователь перевёл его на VPN.
                val filtered = currentBypass.lines().map { it.trim() }
                    .filter { it.isNotEmpty() && !it.equals(domain, ignoreCase = true) }
                if (filtered.size != currentBypass.lines().count { it.isNotBlank() }) {
                    settingsStore.saveBypassRoutes(filtered.joinToString("\n"))
                }
            }
        }

        val reason = "Исправлено вручную: ${region.label}, ${contentKind.label}, ${route.label}, AdBlock=${adAction.label}, DNS=${SettingsStore.goDnsDisplay(dnsPreset).title}"
        val existing = synchronized(stateLock) { memoryMap[domain] }
        val updated = AiDomainMemory(
            domain = domain,
            region = region,
            contentKind = contentKind,
            route = route,
            adAction = adAction,
            preferredDnsPreset = dnsPreset,
            confidence = 1.0f,
            reason = reason,
            signals = listOf("Подтверждено пользователем", "Веса нейросети дообучены (loss=${"%.3f".format(loss)})"),
            hitCount = (existing?.hitCount ?: 0) + 1,
            successCount = (existing?.successCount ?: 0) + 1,
            failureCount = existing?.failureCount ?: 0,
            userCorrected = true,
            updatedAtMs = System.currentTimeMillis(),
        )
        val record = AiDecisionRecord(
            id = UUID.randomUUID().toString().take(8),
            timestampMs = System.currentTimeMillis(),
            domain = domain,
            region = region,
            contentKind = contentKind,
            route = route,
            adAction = adAction,
            dnsPreset = dnsPreset,
            confidence = 1.0f,
            applied = applyToMrttNow,
            userCorrected = true,
            reason = reason,
            signals = updated.signals,
            outcome = "Обучено по ручному исправлению",
        )
        synchronized(stateLock) {
            memoryMap[domain] = updated
            historyList.add(0, record)
            store.saveMemory(memoryMap)
            store.saveHistory(historyList)
            publishLocked()
        }
        appendLog(AiLogCategory.LEARNING, domain, "Ручное исправление применено и нейросеть дообучена", "loss=${"%.3f".format(loss)}, шаг #${net.trainingSteps}")
        updated
    }

    // ───────────── Удаление отдельных решений и чат с нейросетью ─────────────

    fun deleteDomainMemory(context: Context, domain: String) {
        ensureInitialized(context)
        val key = domain.trim().lowercase()
        synchronized(stateLock) {
            if (memoryMap.remove(key) != null) {
                store.saveMemory(memoryMap)
                publishLocked()
            }
        }
        appendLog(AiLogCategory.SYSTEM, key, "Домен удалён из памяти AI", "")
    }

    fun deleteDecisionHistory(context: Context, decisionId: String) {
        ensureInitialized(context)
        synchronized(stateLock) {
            val removed = historyList.removeAll { it.id == decisionId }
            if (removed) {
                store.saveHistory(historyList)
                publishLocked()
            }
        }
    }

    fun clearChat() {
        _chatMessages.value = emptyList()
    }

    fun observeLiveAppPackage(context: Context, packageName: String) {
        if (!_settings.value.enabled) return
        val match = GameSignatureEngine.matchPackage(packageName)
        if (match.isGame) {
            SmartAiTrafficGuardian.activateGameMode()
            appendLog(AiLogCategory.ROUTING, packageName, "Включён игровой режим по Android-пакету", match.label)
        }
    }

    suspend fun runVpsSelfCheck(context: Context): String {
        ensureInitialized(context)
        val rep = SmartAiVpsMonitor.inspectServer(context)
        appendLog(AiLogCategory.SYSTEM, rep.host, rep.summary, rep.advice)
        return rep.summary
    }

    suspend fun sendChatMessage(context: Context, rawText: String) {
        ensureInitialized(context)
        val text = rawText.trim()
        if (text.isEmpty()) return
        val userMsg = AiChatMessage(
            id = UUID.randomUUID().toString().take(8),
            timestampMs = System.currentTimeMillis(),
            fromUser = true,
            text = text,
        )
        val streamId = UUID.randomUUID().toString().take(8)
        val placeholder = AiChatMessage(
            id = streamId,
            timestampMs = System.currentTimeMillis(),
            fromUser = false,
            text = "…",
        )
        _chatMessages.value = (_chatMessages.value + userMsg + placeholder).takeLast(80)
        _busy.value = true
        try {
            val reply = SmartAiChat.respond(context, text) { partial ->
                _chatMessages.value = _chatMessages.value.map {
                    if (it.id == streamId) it.copy(text = partial) else it
                }
            }
            _chatMessages.value = _chatMessages.value.map {
                if (it.id == streamId) reply.copy(id = streamId) else it
            }
        } finally {
            _busy.value = false
        }
    }

    suspend fun confirmChatProposal(context: Context, messageId: String, accept: Boolean): String {
        ensureInitialized(context)
        val current = _chatMessages.value
        val msg = current.firstOrNull { it.id == messageId } ?: return "Сообщение не найдено"
        val proposal = msg.proposal ?: return "Нет предложенного правила"
        if (msg.proposalState != AiProposalState.PENDING) return "Уже обработано"

        if (!accept) {
            _chatMessages.value = current.map {
                if (it.id == messageId) it.copy(proposalState = AiProposalState.DISMISSED) else it
            }
            appendLog(AiLogCategory.SYSTEM, proposal.domain, "Предложение AI отклонено в чате", proposal.summary)
            return "Правило отклонено"
        }

        val outcome = when (proposal.kind) {
            AiProposalKind.DOMAIN_RULE -> {
                applyManualCorrection(
                    context = context,
                    rawDomain = proposal.domain,
                    region = proposal.region,
                    contentKind = proposal.contentKind,
                    route = proposal.route,
                    adAction = proposal.adAction,
                    dnsPreset = proposal.dnsPreset,
                    applyToMrttNow = true,
                )
                var blockedAds = 0
                if (proposal.extraBlockDomains.isNotEmpty()) {
                    val adBlock = AdBlock(context.filesDir)
                    for (adDom in proposal.extraBlockDomains) {
                        if (runCatching { adBlock.addCustom(adDom) }.isSuccess) {
                            blockedAds++
                        }
                    }
                }
                if (blockedAds > 0) "Правило добавлено, заблокировано рекламных доменов: $blockedAds"
                else "Правило добавлено и нейросеть дообучена"
            }
            AiProposalKind.DNS_PRESET -> {
                val settingsStore = SettingsStore(context)
                val ok = safeApplyDnsPreset(context, settingsStore, proposal.dnsPreset, NetworkDns.current(context))
                if (ok) "DNS переключён на ${SettingsStore.goDnsDisplay(proposal.dnsPreset).title}"
                else "DNS не прошёл проверку — выполнен откат"
            }
            AiProposalKind.WORKERS_COUNT -> {
                val settingsStore = SettingsStore(context.applicationContext)
                val profileId = settingsStore.currentProfileId.first()
                val prev = settingsStore.transportWorkers(profileId).first() ?: settingsStore.workersPerHash.first()
                val target = proposal.intParam.coerceIn(1, 100)
                pushSnapshot(
                    AiRollbackSnapshot(
                        timestampMs = System.currentTimeMillis(),
                        kind = "workers",
                        previousWorkers = prev,
                        reason = "Воркеры: $prev -> $target",
                    )
                )
                settingsStore.saveTransportWorkers(profileId, target)
                appendLog(AiLogCategory.SYSTEM, "", "Изменено число воркеров MRTT: $prev -> $target", "Можно откатить")
                "Установлено воркеров: $target (переподключите туннель для применения)"
            }
            AiProposalKind.ADBLOCK_TOGGLE -> {
                val adBlock = AdBlock(context.filesDir)
                val prevOn = adBlock.status().enabled
                pushSnapshot(
                    AiRollbackSnapshot(
                        timestampMs = System.currentTimeMillis(),
                        kind = "adblock",
                        previousAdBlockMaster = if (prevOn) 1 else 0,
                        reason = "AdBlock: ${if (prevOn) "вкл" else "выкл"} -> ${if (proposal.boolParam) "вкл" else "выкл"}",
                    )
                )
                adBlock.change(enabled = proposal.boolParam)
                appendLog(AiLogCategory.ADBLOCK, "", "AdBlock MRTT ${if (proposal.boolParam) "включён" else "выключен"} через AI", "Можно откатить")
                "AdBlock MRTT ${if (proposal.boolParam) "включён" else "выключен"}"
            }
            AiProposalKind.BOOST_TUNNEL -> boostTunnelForSlowMedia(context, proposal.domain)
            AiProposalKind.ROLLBACK -> rollbackLastChange(context)
            AiProposalKind.RECONNECT -> {
                if (TunnelManager.running.value) {
                    TunnelManager.reconnectAll("по кнопке «Исправить»", force = true)
                } else if (android.net.VpnService.prepare(context) != null) {
                    context.startActivity(android.content.Intent(context, VpnPermissionActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    TunnelControl.startFromSavedSettings(context)
                }
                "Подключаюсь заново"
            }
            AiProposalKind.SEND_JOURNAL -> {
                _busy.value = true
                try {
                    val reply = SmartAiChat.explainJournal(proposal.payload)
                    _chatMessages.value = (_chatMessages.value + reply).takeLast(80)
                } finally {
                    _busy.value = false
                }
                "Готово"
            }
        }
        _chatMessages.value = _chatMessages.value.map {
            if (it.id == messageId) it.copy(proposalState = AiProposalState.APPLIED) else it
        }
        return outcome
    }

    // ───────────── Память и экспорт логов (TXT / JSON / CSV) ─────────────

    fun clearLogs(context: Context) {
        ensureInitialized(context)
        synchronized(stateLock) {
            logsList.clear()
            store.saveLogs(logsList)
            _logs.value = emptyList()
        }
    }

    /** Ускорение туннеля при долгой загрузке картинок/файлов: выбирает самый быстрый DNS и гарантирует проход медиа. */
    suspend fun boostTunnelForSlowMedia(context: Context, domain: String = ""): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val best = runSmartDnsBenchmarkAndSelect(context)
        if (domain.isNotBlank()) {
            val adBlock = AdBlock(context.filesDir)
            runCatching { adBlock.addAllow(domain) }
        }
        val msg = if (best != null) {
            "Быстрее всех сейчас отвечает ${best.title} (${best.latencyMs} мс). DNS из настроек не изменён"
        } else {
            "Выполнена проверка туннеля для ускорения загрузки медиа/файлов"
        }
        appendLog(AiLogCategory.DNS, domain, msg, "Защита медиа от ложной блокировки + подбор быстрого DNS")
        msg
    }

    fun clearMemory(context: Context, resetNeuralWeights: Boolean = false) {
        ensureInitialized(context)
        synchronized(stateLock) {
            memoryMap.clear()
            historyList.clear()
            store.clearMemoryAndHistory()
            if (resetNeuralWeights) net.resetWeights()
            publishLocked()
        }
        appendLog(
            AiLogCategory.LEARNING,
            "",
            if (resetNeuralWeights) "Память и веса нейросети сброшены" else "Память сайтов и история решений очищены",
            "",
        )
    }

    fun exportLogsAndShareIntent(context: Context, format: String): Pair<File, Intent> {
        ensureInitialized(context)
        val snapshot = synchronized(stateLock) { logsList.toList() }
        val file = store.exportLogs(snapshot, format)
        val mime = when (format.lowercase()) {
            "json" -> "application/json"
            "csv" -> "text/csv"
            else -> "text/plain"
        }
        appendLog(AiLogCategory.SYSTEM, "", "Экспорт логов AI (${format.uppercase()})", file.name)
        return file to store.buildShareIntent(file, mime, "Логи MRTT Smart AI (${format.uppercase()})")
    }

    fun exportMemoryAndShareIntent(context: Context): Pair<File, Intent> {
        ensureInitialized(context)
        val (mem, hist) = synchronized(stateLock) { memoryMap.values.toList() to historyList.toList() }
        val file = store.exportMemory(mem, hist, _settings.value, net.trainingSteps)
        appendLog(AiLogCategory.SYSTEM, "", "Экспорт памяти AI (JSON)", "${mem.size} доменов -> ${file.name}")
        return file to store.buildShareIntent(file, "application/json", "Память MRTT Smart AI")
    }

    // ───────────── Вспомогательные методы ─────────────

    private fun recommendDnsForRegion(region: AiRegion): String {
        val bench = _dnsBenchmark.value.filter { it.reachable }
        if (bench.isNotEmpty()) {
            val preferred = when (region) {
                AiRegion.RUSSIAN -> bench.firstOrNull { it.presetId in setOf("yandex", "nsdi", "doh-yandex", "auto") }
                AiRegion.FOREIGN -> bench.firstOrNull { it.presetId in setOf("cloudflare", "doh-cloudflare", "google", "doh-google", "auto") }
                AiRegion.UNKNOWN -> bench.firstOrNull()
            }
            if (preferred != null) return preferred.presetId
        }
        return when (region) {
            AiRegion.RUSSIAN -> "yandex"
            AiRegion.FOREIGN -> "cloudflare"
            AiRegion.UNKNOWN -> "auto"
        }
    }

    private fun shouldThrottleForBattery(context: Context): Boolean {
        if (!_settings.value.batterySaverMode) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isPowerSaveMode == true) return true
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return false
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        return !plugged && level in 0..15 && (level * 100 / scale) <= 15
    }

    private fun pushSnapshot(snapshot: AiRollbackSnapshot) {
        synchronized(stateLock) {
            snapshotsList.add(0, snapshot)
            if (snapshotsList.size > 30) snapshotsList.subList(30, snapshotsList.size).clear()
            store.saveSnapshots(snapshotsList)
        }
    }

    private fun appendLog(category: AiLogCategory, domain: String, message: String, details: String) {
        val entry = AiLogEntry(
            timestampMs = System.currentTimeMillis(),
            category = category,
            domain = domain,
            message = message,
            details = details,
        )
        synchronized(stateLock) {
            logsList.add(0, entry)
            if (logsList.size > 1500) logsList.subList(1500, logsList.size).clear()
            _logs.value = logsList.toList()
        }
        saveLogsSoon()
    }

    /** Файл журнала пишется целиком, поэтому не на каждую запись, а раз в 10 секунд. */
    private fun saveLogsSoon() {
        if (!logsSavePending.compareAndSet(false, true)) return
        scope.launch {
            delay(10_000L)
            logsSavePending.set(false)
            synchronized(stateLock) { store.saveLogs(logsList) }
        }
    }

    private fun recomputeStats() {
        synchronized(stateLock) { publishLocked() }
    }

    private fun publishLocked() {
        val memList = memoryMap.values.sortedByDescending { it.updatedAtMs }
        _memory.value = memList
        _history.value = historyList.toList()
        _logs.value = logsList.toList()
        val avgConf = if (memList.isEmpty()) 0f else memList.map { it.confidence }.average().toFloat()
        _stats.value = SmartAiStats(
            totalAnalyzed = historyList.size,
            memorizedDomains = memList.size,
            russianCount = memList.count { it.region == AiRegion.RUSSIAN },
            foreignCount = memList.count { it.region == AiRegion.FOREIGN },
            directRoutesCount = memList.count { it.route == AiRouteAction.DIRECT },
            vpnRoutesCount = memList.count { it.route == AiRouteAction.VPN },
            adsDetectedCount = memList.count { it.contentKind == AiContentKind.AD_TRACKER },
            mediaProtectedCount = memList.count { it.contentKind == AiContentKind.MEDIA },
            dnsSwitchesCount = dnsSwitchesCount,
            rollbacksCount = rollbacksCount,
            manualCorrectionsCount = memList.count { it.userCorrected },
            trainingStepsCount = if (::net.isInitialized) net.trainingSteps else 0,
            avgConfidence = avgConf,
            lastSelectedDns = lastSelectedDns,
            lastDnsReason = lastDnsReason,
        )
    }
}

/**
 * Разобранный список обходных маршрутов. Раньше одни и те же строки разбирались
 * заново на каждый домен (и на каждое решение ИИ) — на длинном списке это заметный
 * CPU и лишний мусор в памяти. Кэш один: список меняется редко.
 */
private object BypassRuleSet {
    private const val EMPTY = "\u0000"

    @Volatile private var text: String = EMPTY
    @Volatile private var rules: Set<String> = emptySet()

    fun of(raw: String): Set<String> {
        if (raw == text) return rules
        val parsed = HashSet<String>(raw.length / 16 + 8)
        var start = 0
        while (start <= raw.length) {
            var end = raw.indexOf('\n', start)
            if (end < 0) end = raw.length
            val line = raw.substring(start, end).trim()
            if (line.isNotEmpty()) parsed += line.lowercase()
            start = end + 1
        }
        text = raw
        rules = parsed
        return parsed
    }
}

