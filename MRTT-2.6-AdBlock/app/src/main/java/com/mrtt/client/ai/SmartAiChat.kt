package com.mrtt.client

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Локальный диалоговый движок MRTT Smart AI:
 * - понимает команды на русском и английском;
 * - умеет реально заходить на сайты (через активный MRTT VPN или напрямую)
 *   и анализировать HTTP-статус, <title>, редиректы, задержку и тип контента;
 * - формирует структурированные предложения правил ([AiProposedAction]) с
 *   подтверждением пользователя («Добавить это правило» / «Отклонить»).
 */
internal object SmartAiChat {
    private val URL_OR_DOMAIN_REGEX = Regex(
        """(?:https?://)?([a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+)(?:/[^\s]*)?"""
    )
    private val TITLE_REGEX = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val CYRILLIC_REGEX = Regex("""[А-Яа-яЁё]{3,}""")

    data class SiteProbe(
        val reachable: Boolean,
        val statusCode: Int = 0,
        val latencyMs: Int = 0,
        val viaTunnel: Boolean = false,
        val finalHost: String = "",
        val title: String = "",
        val contentType: String = "",
        val hasRussianText: Boolean = false,
        val error: String = "",
    ) {
        fun shortSummary(): String = if (reachable) {
            buildString {
                append("HTTP $statusCode · ${latencyMs} мс")
                append(if (viaTunnel) " (через MRTT)" else " (напрямую)")
                if (title.isNotBlank()) append(" · «${title.take(60)}»")
            }
        } else {
            "Недоступен: ${error.take(90)}"
        }
    }

    private fun buildProbeClient(proxy: TunnelProxyConfig?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(7, TimeUnit.SECONDS)
        if (proxy != null) {
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && !proxy.password.isNullOrEmpty()) {
                val credential = Credentials.basic(proxy.username.orEmpty(), proxy.password)
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", credential).build()
                }
            }
        }
        return builder.build()
    }

    suspend fun probeWebsite(domain: String): SiteProbe = withContext(Dispatchers.IO) {
        val proxy = TunnelProxy.current()
        // Сначала пробуем напрямую, если не вышло и есть активный туннель — через MRTT.
        val direct = runSingleProbe(domain, null)
        if (direct.reachable || proxy == null) return@withContext direct
        val tunneled = runSingleProbe(domain, proxy)
        if (tunneled.reachable) tunneled else direct
    }

    private fun runSingleProbe(domain: String, proxy: TunnelProxyConfig?): SiteProbe {
        val client = buildProbeClient(proxy)
        var lastError = ""
        for (scheme in listOf("https", "http")) {
            val started = SystemClock.elapsedRealtime()
            try {
                val req = Request.Builder()
                    .url("$scheme://$domain/")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val elapsed = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                    val contentType = resp.header("Content-Type").orEmpty()
                    val snippet = resp.body?.source()?.let { src ->
                        src.request(24_576L)
                        src.buffer.clone().readUtf8(minOf(src.buffer.size, 24_576L))
                    }.orEmpty()
                    val rawTitle = TITLE_REGEX.find(snippet)?.groupValues?.getOrNull(1).orEmpty()
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val hasRu = CYRILLIC_REGEX.containsMatchIn(rawTitle) || CYRILLIC_REGEX.containsMatchIn(snippet.take(4000))
                    return SiteProbe(
                        reachable = true,
                        statusCode = resp.code,
                        latencyMs = elapsed,
                        viaTunnel = proxy != null,
                        finalHost = resp.request.url.host,
                        title = rawTitle,
                        contentType = contentType.substringBefore(';'),
                        hasRussianText = hasRu,
                    )
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }
        return SiteProbe(reachable = false, viaTunnel = proxy != null, error = lastError)
    }

    private fun extractDomain(text: String): String? {
        for (match in URL_OR_DOMAIN_REGEX.findAll(text)) {
            val candidate = ListParser.domainFromInput(match.groupValues[1])
            if (candidate != null) return candidate
        }
        return null
    }

    private fun detectDnsPresetInText(lower: String): String? {
        val mapping = listOf(
            "doh-cloudflare" to listOf("doh cloudflare", "doh-cloudflare"),
            "doh-yandex" to listOf("doh yandex", "doh яндекс", "doh-yandex"),
            "doh-google" to listOf("doh google", "doh-google"),
            "doh-adguard" to listOf("doh adguard", "doh-adguard"),
            "cloudflare" to listOf("cloudflare", "1.1.1.1", "клаудфлер"),
            "yandex" to listOf("yandex", "яндекс", "77.88.8.8"),
            "google" to listOf("google", "8.8.8.8", "гугл"),
            "adguard" to listOf("adguard", "адгард"),
            "nsdi" to listOf("nsdi", "нсди"),
            "quad9" to listOf("quad9", "9.9.9.9"),
            "auto" to listOf("авто dns", "auto dns", "автоднс"),
            "operator" to listOf("операторский", "operator"),
        )
        for ((id, keys) in mapping) {
            if (keys.any { lower.contains(it) }) return id
        }
        return null
    }

    suspend fun respond(context: Context, userText: String): AiChatMessage {
        val trimmed = userText.trim()
        val lower = trimmed.lowercase()
        val domain = extractDomain(trimmed)

        // 1. Запрос отката
        if (lower.contains("откат") || lower.contains("верни настройк") || lower.contains("rollback")) {
            val proposal = AiProposedAction(
                kind = AiProposalKind.ROLLBACK,
                summary = "Восстановить предыдущие настройки MRTT из последнего снимка отката",
            )
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "Могу откатить последнее применённое изменение AI и вернуть предыдущие настройки MRTT. Подтвердите действие ниже.",
                proposal = proposal,
            )
        }

        // 2. Статистика / помощь
        if (domain == null && (lower.contains("статист") || lower.contains("статус") || lower.contains("помощ") || lower.contains("help") || lower.contains("что умеешь"))) {
            val st = SmartAiEngine.stats.value
            val reply = buildString {
                appendLine("Текущая статистика MRTT Smart AI:")
                appendLine("• В памяти: ${st.memorizedDomains} сайтов (РФ: ${st.russianCount}, Заруб.: ${st.foreignCount})")
                appendLine("• Маршруты: Напрямую ${st.directRoutesCount} / VPN ${st.vpnRoutesCount}")
                appendLine("• Реклама: ${st.adsDetectedCount}, Медиа защищено: ${st.mediaProtectedCount}, Шагов обучения: ${st.trainingStepsCount}")
                appendLine()
                append("Напишите, например:\n• «Зайди на gosuslugi.ru и проверь»\n• «Сделай чтобы ozon.ru шёл напрямую»\n• «Пусти youtube.com через VPN»\n• «Заблокируй рекламу an.yandex.ru»\n• «Проверь лучший DNS»")
            }
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = reply,
            )
        }

        // 3. Проверка / смена DNS (без конкретного домена)
        if (domain == null && (lower.contains("dns") || lower.contains("днс"))) {
            val requestedPreset = detectDnsPresetInText(lower)
            if (requestedPreset != null && (lower.contains("постав") || lower.contains("выбер") || lower.contains("сделай") || lower.contains("переключ") || lower.contains("исправ"))) {
                val title = SettingsStore.goDnsDisplay(requestedPreset).title
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Подготовил переключение DNS MRTT на «$title» (перед применением выполню проверку доступности через GoDnsProbe и сохраню снимок для автоотката).",
                    proposal = AiProposedAction(
                        kind = AiProposalKind.DNS_PRESET,
                        summary = "Переключить DNS MRTT на $title",
                        dnsPreset = requestedPreset,
                    ),
                )
            }
            val best = SmartAiEngine.runSmartDnsBenchmarkAndSelect(context, applyBest = false)
            if (best == null) {
                return AiChatMessage(
                    id = UUID.randomUUID().toString().take(8),
                    timestampMs = System.currentTimeMillis(),
                    fromUser = false,
                    text = "Проверил DNS-пресеты MRTT, но ни один сейчас не ответил. Текущий DNS оставлен без изменений.",
                )
            }
            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = "Проверил доступные DNS MRTT. Лучший результат показал «${best.title}» (${best.latencyMs} мс, рейтинг ${best.score.toInt()}). Хотите применить его?",
                proposal = AiProposedAction(
                    kind = AiProposalKind.DNS_PRESET,
                    summary = "Применить лучший DNS: ${best.title} (${best.latencyMs} мс)",
                    dnsPreset = best.presetId,
                ),
            )
        }

        // 4. Работа с конкретным сайтом / доменом: реальный заход на сайт + анализ + предложение правила
        if (domain != null) {
            val shouldVisit = lower.contains("зайд") || lower.contains("открой") || lower.contains("посмотр") ||
                lower.contains("провер") || lower.contains("анализ") || lower.contains("что за") ||
                (!lower.contains("заблок") && !lower.contains("разреш"))
            val probe = if (shouldVisit) probeWebsite(domain) else null
            val analyzed = SmartAiEngine.analyzeDomain(context, domain, allowAutoApply = false)

            var region = analyzed?.region ?: AiRegion.UNKNOWN
            if (probe != null && probe.hasRussianText && region == AiRegion.UNKNOWN) {
                region = AiRegion.RUSSIAN
            }
            var contentKind = analyzed?.contentKind ?: AiContentKind.CONTENT
            if (probe != null && (probe.contentType.startsWith("video/") || probe.contentType.startsWith("image/"))) {
                contentKind = AiContentKind.MEDIA
            }
            var route = analyzed?.route ?: AiRouteAction.VPN
            var adAction = analyzed?.adAction ?: AiAdAction.IGNORE
            var dnsPreset = analyzed?.dnsPreset ?: "auto"

            // Применяем явные пожелания пользователя из команды:
            val wantsDirect = lower.contains("напрям") || lower.contains("мимо vpn") || lower.contains("без vpn") || lower.contains("direct")
            val wantsVpn = lower.contains("через vpn") || lower.contains("в vpn") || lower.contains("через впн") || lower.contains("vpn") && !wantsDirect
            val wantsBlock = lower.contains("заблок") || lower.contains("блокир") || lower.contains("убери реклам") || lower.contains("в adblock")
            val wantsAllow = lower.contains("разреш") || lower.contains("не блок") || lower.contains("исключен") || lower.contains("белый список")
            val wantsRu = lower.contains("российск") || lower.contains("рф")
            val wantsForeign = lower.contains("зарубеж") || lower.contains("иностран")
            val wantsMedia = lower.contains("видео") || lower.contains("картин") || lower.contains("медиа")
            val requestedDns = detectDnsPresetInText(lower)

            if (wantsDirect) route = AiRouteAction.DIRECT
            if (wantsVpn) route = AiRouteAction.VPN
            if (wantsBlock) {
                adAction = AiAdAction.BLOCK
                contentKind = AiContentKind.AD_TRACKER
            }
            if (wantsAllow) {
                adAction = AiAdAction.ALLOW
                if (contentKind == AiContentKind.AD_TRACKER) contentKind = AiContentKind.CONTENT
            }
            if (wantsRu) region = AiRegion.RUSSIAN
            if (wantsForeign) region = AiRegion.FOREIGN
            if (wantsMedia) {
                contentKind = AiContentKind.MEDIA
                if (!wantsBlock) adAction = AiAdAction.ALLOW
            }
            if (requestedDns != null) dnsPreset = requestedDns

            val dnsTitle = SettingsStore.goDnsDisplay(dnsPreset).title
            val summary = "$domain -> ${route.label}, ${region.label}, AdBlock: ${adAction.label}, DNS: $dnsTitle"
            val reply = buildString {
                if (probe != null) {
                    appendLine("Проверил сайт $domain:")
                    if (probe.reachable) {
                        appendLine("• Ответ: HTTP ${probe.statusCode} за ${probe.latencyMs} мс (${if (probe.viaTunnel) "через MRTT VPN" else "напрямую"})")
                        if (probe.title.isNotBlank()) appendLine("• Заголовок: «${probe.title.take(80)}»")
                        if (probe.finalHost.isNotBlank() && !probe.finalHost.equals(domain, ignoreCase = true)) {
                            appendLine("• Редирект на: ${probe.finalHost}")
                        }
                        if (probe.hasRussianText) appendLine("• Обнаружен русскоязычный контент")
                    } else {
                        appendLine("• Сайт не ответил (${probe.error.take(100)})")
                    }
                }
                appendLine("Подготовлено правило для $domain:")
                appendLine("• Регион: ${region.label} · Контент: ${contentKind.label}")
                appendLine("• Маршрут: ${route.label} · AdBlock: ${adAction.label}")
                append("• DNS: $dnsTitle. Нажмите «Добавить это правило», чтобы применить и дообучить нейросеть.")
            }

            return AiChatMessage(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = System.currentTimeMillis(),
                fromUser = false,
                text = reply,
                siteSummary = probe?.shortSummary().orEmpty(),
                proposal = AiProposedAction(
                    kind = AiProposalKind.DOMAIN_RULE,
                    summary = summary,
                    domain = domain,
                    region = region,
                    contentKind = contentKind,
                    route = route,
                    adAction = adAction,
                    dnsPreset = dnsPreset,
                ),
            )
        }

        // 5. Свободное общение и ответы на вопросы пользователя с учётом живого состояния MRTT
        val freeReply = answerConversationalQuestion(trimmed, lower)
        return AiChatMessage(
            id = UUID.randomUUID().toString().take(8),
            timestampMs = System.currentTimeMillis(),
            fromUser = false,
            text = freeReply,
        )
    }

    private fun answerConversationalQuestion(original: String, lower: String): String {
        val st = SmartAiEngine.stats.value
        val model = SmartAiEngine.modelStatus.value
        val vpnOn = TunnelManager.running.value
        val cfg = SmartAiEngine.settings.value

        return when {
            lower.matches(Regex("^(привет|здравствуй|хай|ку|hello|hi|добрый день|доброе утро|добрый вечер)[!.,?\\s]*$")) ||
                lower.startsWith("привет ") -> {
                "Привет! Я MRTT Smart AI (${model.modelId}, статус: ${model.phase.label}). " +
                    "VPN сейчас ${if (vpnOn) "подключён" else "выключен"}, в моей памяти ${st.memorizedDomains} сайтов. " +
                    "Спрашивай что угодно или напиши сайт/команду — могу зайти на сайт, проверить DNS или настроить маршрут."
            }
            lower.contains("как дела") || lower.contains("как ты") -> {
                "Всё отлично, работаю локально прямо на телефоне! Проанализировано ${st.totalAnalyzed} решений, " +
                    "шагов дообучения: ${st.trainingStepsCount}. Чем помочь?"
            }
            lower.contains("кто ты") || lower.contains("что ты") -> {
                "Я встроенный локальный AI-помощник MRTT. Работаю без облака прямо на устройстве: " +
                    "анализирую домены и сайты, отличаю российские ресурсы от зарубежных и рекламу от видео/картинок, " +
                    "выбираю лучший DNS из списка MRTT, настраиваю обход VPN и учусь на твоих исправлениях."
            }
            lower.contains("бел") && lower.contains("спис") -> {
                "При белых списках провайдер режет прямые подключения к зарубежным IP, но пропускает звонки VK/MAX и Яндекс Диск. " +
                    "В MRTT для этого работают VK Teams / MAX TURN, Яндекс Маяк и автоматический переход панели сервера и SSH через активный туннель MRTT. " +
                    "Для DNS при белых списках лучше всего использовать «Авто DNS (умный)», «Яндекс» или «НСДИ (РФ)» — напиши «проверь лучший DNS», чтобы протестировать прямо сейчас."
            }
            lower.contains("маяк") || lower.contains("яндекс диск") -> {
                "Яндекс Маяк хранит зашифрованный AES-256-GCM пул стартовых TURN-кредов на Яндекс Диске, который открыт при белых списках. " +
                    "Сервер обновляет файл каждые 2 минуты параллельно, а клиент кэширует и повторяет скачивание при сбоях, чтобы подключение срабатывало быстро."
            }
            lower.contains("модел") || lower.contains("qwen") || lower.contains("gguf") -> {
                "Сейчас выбрана модель ${model.modelId} (${model.phase.label}, RAM: ${model.ramUsageMb} МБ / лимит ${cfg.maxRamMb} МБ). " +
                    "По умолчанию используется компактная Qwen3-0.6B-Q4_K_M (~378 МБ), но во вкладке «Обзор» можно нажать «Своя модель (ссылка)» и указать прямую ссылку на любой другой GGUF-файл."
            }
            lower.contains("реклам") || lower.contains("adblock") || lower.contains("видео") -> {
                "Ad Detection в Smart AI использует списки AdBlock MRTT как дополнительный сигнал, но дополнительно проверяет структуру домена: " +
                    "рекламные/трекерные домены (an.yandex.ru, doubleclick и т.п.) предлагает блокировать, а видео- и медиа-CDN (googlevideo, ytimg, vkuservideo) защищает от ложной блокировки. " +
                    "Если нужно настроить конкретный сайт — просто напиши, например: «заблокируй рекламу ads.example.com» или «разреши media.example.com»."
            }
            lower.contains("маршрут") || lower.contains("напрям") || lower.contains("обход") || lower.contains("bypass") -> {
                "Smart Routing направляет российские сайты напрямую (через BypassRoutes MRTT), а зарубежные и заблокированные ресурсы (YouTube, Telegram, Discord, OpenAI и др.) — строго через VPN. " +
                    "Критичные зарубежные домены защищены от случайного исключения из VPN. Напиши «сделай чтобы <сайт> шёл напрямую» или «через VPN», и я предложу правило с подтверждением."
            }
            lower.contains("батар") || lower.contains("ram") || lower.contains("памят") || lower.contains("cpu") -> {
                "Сейчас заданы лимиты: RAM ${cfg.maxRamMb} МБ, потоков CPU: ${cfg.cpuThreads}, экономия батареи: ${if (cfg.batterySaverMode) "вкл" else "выкл"}. " +
                    "При режиме энергосбережения или заряде <= 15% фоновый анализ автоматически ставится на паузу. Все параметры можно изменить во вкладке «Настройки»."
            }
            lower.contains("спасиб") || lower.contains("круто") || lower.contains("супер") -> {
                "Всегда рад помочь! Если понадобится проверить сайт, подобрать DNS или настроить правило — просто напиши сюда."
            }
            else -> {
                "Понял тебя («${original.take(80)}»). Сейчас VPN ${if (vpnOn) "активен" else "выключен"}, " +
                    "модель ${model.modelId} (${model.phase.label}), в памяти ${st.memorizedDomains} доменов.\n\n" +
                    "Ты можешь:\n" +
                    "• спросить про DNS, маршрутизацию, белые списки, рекламу, Яндекс Маяк или модели;\n" +
                    "• написать «Зайди на <сайт> и проверь» — я открою его и разберу;\n" +
                    "• написать «Сделай чтобы <сайт> шёл напрямую / через VPN / заблокируй рекламу» — я предложу правило с кнопкой подтверждения."
            }
        }
    }
}
