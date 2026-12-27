package com.mrtt.client

import com.mrtt.client.network.ParallelDownload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Многоисточниковый фильтр рекламы и трекеров.
 *
 * Результат работы — единый файл [active], который читает Go-клиент
 * (переменная MRTT_ADBLOCK в TunnelManager) и локальный DNS-фильтр [AdBlockVpnService].
 * Включённые списки, пользовательские домены и исключения объединяются в этот файл;
 * при выключении файл удаляется.
 *
 * Поддерживаются списки в форматах: domain-set MetaCubeX («+.example.com»), hosts,
 * AdBlock («||example.com^»), Clash («DOMAIN-SUFFIX,…») и простой список доменов.
 */
internal class AdBlock(private val dir: File) {
    /** Файл, который читает нативный фильтр DNS. */
    val active = File(dir, "adblock.list")

    private val listsDir = File(dir, "adblock-lists")
    private val stateFile = File(dir, "adblock.state.json")

    enum class Kind(val title: String) {
        ADS("Реклама"),
        TRACKERS("Трекеры"),
        MALWARE("Вредоносные"),
        CUSTOM("Свои"),
    }

    /** Один файл правил из сети. [urls] — зеркала одного и того же файла. */
    data class Part(
        val id: String,
        val name: String,
        val urls: List<String>,
        /** Голые домены в списке — это маски «домен + поддомены». */
        val wildcard: Boolean = false,
    )

    /** Пункт на экране: один вид блокировки, собранный из всех своих [parts]. */
    data class Source(
        val id: String,
        val name: String,
        val description: String,
        val kind: Kind,
        val parts: List<Part>,
        val enabledByDefault: Boolean = false,
        val custom: Boolean = false,
    ) {
        val urls: List<String> get() = parts.flatMap { it.urls }
    }

    data class SourceState(
        val source: Source,
        val enabled: Boolean,
        val downloaded: Boolean,
        val rules: Int,
        val updated: Long,
        /** Части списка, которые ещё не удалось скачать. */
        val missing: List<String> = emptyList(),
    )

    data class Status(
        val enabled: Boolean,
        val rules: Int,
        val updated: Long,
        val sources: List<SourceState>,
        val customRules: Int,
        val allowRules: Int = 0,
        val autoUpdateHours: Int = 0,
    ) {
        val summary: String
            get() = buildString {
                append("Правил — $rules")
                if (updated > 0) {
                    append("\nОбновлено ")
                    append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(updated)))
                }
            }
    }

    data class Verdict(val blocked: Boolean, val rule: String?, val allowed: Boolean)

    // ───────────── Состояние ─────────────

    /** Синхронизирует файл [active] с состоянием master и возвращает true, если фильтр реально включён. */
    fun syncAndCheckEnabled(): Boolean = synchronized(lock) {
        val state = readState()
        if (!state.master) {
            if (active.exists()) {
                removeActiveFile()
                notifyChanged()
            }
            false
        } else {
            if (state.stale) runCatching { commit(state) }
            active.isFile
        }
    }

    /** Возвращает true, если главный выключатель AdBlock включён и активный список существует. */
    fun isMasterEnabled(): Boolean = synchronized(lock) {
        val state = readState()
        if (!state.master && active.exists()) {
            removeActiveFile()
        }
        state.master && active.isFile
    }

    fun status(): Status = synchronized(lock) {
        val state = readState()
        if (!state.master && active.exists()) {
            removeActiveFile()
        }
        val activeReady = state.master && active.isFile
        val sources = allSources(state).map { source ->
            val (ready, missing) = source.parts.partition { partFile(it).isFile }
            SourceState(
                source = source,
                enabled = source.id in state.enabled,
                downloaded = ready.isNotEmpty(),
                rules = state.counts[source.id]?.takeIf { source.id in state.enabled && activeReady }
                    ?: ready.sumOf { countLines(partFile(it)) },
                updated = ready.maxOfOrNull { partFile(it).lastModified() } ?: 0L,
                missing = missing.map { it.name },
            )
        }
        Status(
            enabled = activeReady,
            rules = if (activeReady) countLines(active) else 0,
            updated = if (activeReady) active.lastModified() else 0L,
            sources = sources,
            customRules = state.custom.size,
            allowRules = state.allow.size,
            autoUpdateHours = state.autoUpdateHours,
        )
    }

    /** Включить/выключить весь фильтр. */
    fun change(enabled: Boolean? = null): Status {
        val (gen, snapshot, turnOn) = synchronized(lock) {
            val g = masterGeneration.incrementAndGet()
            val s = readState()
            val target = enabled ?: !(s.master && active.isFile)
            Triple(g, s, target)
        }
        if (turnOn) {
            // При первом включении скачиваем включённые списки, которых ещё нет.
            for (source in allSources(snapshot).filter { it.id in snapshot.enabled && !isReady(it) }) {
                if (masterGeneration.get() != gen) break
                runCatching { fetch(source) }
            }
        }
        return synchronized(lock) {
            if (masterGeneration.get() != gen) return@synchronized status()
            val state = readState()
            state.master = turnOn
            if (!turnOn) localEnabledMaster = false
            commit(state)
            status()
        }
    }

    /** Включить/выключить отдельный список без автоматического включения главного фильтра. */
    fun setSource(id: String, enabled: Boolean): Status {
        val source = requireNotNull(findSource(id)) { "Неизвестный список" }
        if (enabled && synchronized(lock) { readState().master }) fetch(source, onlyMissing = true)
        return synchronized(lock) {
            val state = readState()
            if (enabled) {
                state.enabled.add(source.id)
            } else {
                state.enabled.remove(source.id)
            }
            commit(state)
            status()
        }
    }

    /** Скачать список заново (обновить). */
    fun refresh(id: String): Status {
        val source = requireNotNull(findSource(id)) { "Неизвестный список" }
        check(source.urls.isNotEmpty()) { "У списка нет адреса — загрузите файл заново" }
        val failed = fetch(source)
        val result = synchronized(lock) {
            commit(readState())
            status()
        }
        if (failed.isNotEmpty()) throw java.io.IOException("Не скачалось: ${failed.joinToString()}")
        return result
    }

    /**
     * Докачивает недостающие части включённых списков и убирает файлы, которых больше нет
     * в каталоге. Нужно после обновления приложения и если часть списков не скачалась.
     */
    fun completeDownloads(): Boolean {
        val state = synchronized(lock) { readState() }
        if (!state.master) return false
        val known = allSources(state).flatMap { it.parts }.mapTo(hashSetOf()) { "${it.id}.list" }
        listsDir.listFiles()?.forEach { if (it.isFile && it.name.endsWith(".list") && it.name !in known) it.delete() }
        val incomplete = allSources(state).filter { source ->
            source.id in state.enabled && source.parts.any { it.urls.isNotEmpty() && !partFile(it).isFile }
        }
        if (incomplete.isEmpty()) return false
        val added = incomplete.count { source ->
            val before = source.parts.count { partFile(it).isFile }
            runCatching { fetch(source, onlyMissing = true) }
            source.parts.count { partFile(it).isFile } > before
        }
        if (added == 0) return false
        synchronized(lock) { commit(readState()) }
        return true
    }

    fun refreshAll(): Status {
        val snapshot = synchronized(lock) { readState() }
        val failures = mutableListOf<String>()
        for (source in allSources(snapshot).filter { it.id in snapshot.enabled && it.urls.isNotEmpty() }) {
            runCatching { failures += fetch(source) }.onFailure { failures += source.name }
        }
        val result = synchronized(lock) {
            val state = readState()
            state.lastAuto = System.currentTimeMillis()
            commit(state)
            status()
        }
        if (failures.isNotEmpty()) throw java.io.IOException("Не обновлены: ${failures.joinToString()}")
        return result
    }

    /** Обновить списки, если с прошлого обновления прошло больше заданного числа часов. */
    fun autoUpdateIfStale(): Boolean {
        val state = synchronized(lock) {
            val s = readState()
            if (!s.master && active.exists()) {
                removeActiveFile()
                notifyChanged()
            }
            s
        }
        if (!state.master || state.autoUpdateHours <= 0) return false
        val age = System.currentTimeMillis() - state.lastAuto
        if (age < state.autoUpdateHours * 3_600_000L) return false
        return runCatching { refreshAll() }.isSuccess
    }

    fun setAutoUpdateHours(hours: Int): Status = synchronized(lock) {
        val state = readState()
        state.autoUpdateHours = hours.coerceIn(0, 24 * 30)
        writeState(state)
        notifyChanged()
        status()
    }

    // ───────────── Свои домены и исключения ─────────────

    fun customDomains(): List<String> = synchronized(lock) { readState().custom.toList() }

    fun allowDomains(): List<String> = synchronized(lock) { readState().allow.toList() }

    fun addCustom(raw: String): Status = synchronized(lock) {
        val domain = ListParser.domainFromInput(raw)
        check(domain != null) { "Некорректный домен" }
        val state = readState()
        check(domain !in state.custom) { "Уже в списке" }
        check(state.custom.size < MAX_CUSTOM) { "Лимит пользовательских доменов — $MAX_CUSTOM" }
        state.custom.add(domain)
        state.allow.remove(domain)
        commit(state)
        status()
    }

    /** Реклама, которую Go распознал сам: в следующий раз она закрыта сразу, до первого запроса. */
    fun addFound(raw: String) = synchronized(lock) {
        val domain = ListParser.domainFromInput(raw) ?: return@synchronized
        val state = readState()
        // Место в списке оставляем и для доменов, которые пользователь добавит сам.
        if (!state.master || domain in state.custom || domain in state.allow || state.custom.size >= MAX_CUSTOM - 100) return@synchronized
        state.custom.add(domain)
        // Go уже закрыл этот домен сам. Общий файл в сотни тысяч правил ради одного
        // домена не пересобираем: он обновится при следующем запуске или правке.
        state.stale = true
        writeState(state)
        notifyChanged()
    }

    fun removeCustom(raw: String): Status = synchronized(lock) {
        val state = readState()
        state.custom.remove(ListParser.domainFromInput(raw) ?: raw.trim())
        commit(state)
        status()
    }

    fun addAllow(raw: String): Status = synchronized(lock) {
        val domain = ListParser.domainFromInput(raw)
        check(domain != null) { "Некорректный домен" }
        val state = readState()
        check(domain !in state.allow) { "Уже в исключениях" }
        check(state.allow.size < MAX_CUSTOM) { "Лимит исключений — $MAX_CUSTOM" }
        state.allow.add(domain)
        state.custom.remove(domain)
        commit(state)
        status()
    }

    fun removeAllow(raw: String): Status = synchronized(lock) {
        val state = readState()
        state.allow.remove(ListParser.domainFromInput(raw) ?: raw.trim())
        commit(state)
        status()
    }

    /** Проверка домена по текущему объединённому фильтру. */
    fun verdict(raw: String): Verdict {
        val domain = ListParser.domainFromInput(raw) ?: throw IllegalStateException("Некорректный домен")
        val (activeReady, own) = synchronized(lock) {
            val state = readState()
            if (!state.master && active.exists()) removeActiveFile()
            (state.master && active.isFile) to DnsRules(emptySet(), state.custom.toSet(), state.allow.toSet())
        }
        val allowed = own.isAllowed(domain)
        if (!activeReady) return Verdict(blocked = false, rule = null, allowed = allowed)
        val rule = if (allowed) null else own.explain(domain) ?: DnsRules.load(active).explain(domain)
        return Verdict(blocked = rule != null, rule = rule, allowed = allowed)
    }

    // ───────────── Свои списки ─────────────

    /** Добавить список по ссылке и сразу скачать. */
    fun addCustomList(name: String, rawUrl: String): Status {
        val url = rawUrl.trim()
        val uri = runCatching { URI.create(url) }.getOrNull()
        check(uri != null && uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
            "Нужна ссылка вида https://…"
        }
        val source = customSource(
            id = "c-" + UUID.randomUUID().toString().take(8),
            name = name.trim().ifEmpty { uri.host.orEmpty() }.take(60),
            description = uri.host.orEmpty() + uri.path.orEmpty().take(40),
            url = url,
        )
        return registerCustom(source) { fetch(source) }
    }

    /** Добавить список из текста (импорт из файла). */
    fun importList(name: String, text: String): Status {
        val source = customSource(
            id = "c-" + UUID.randomUUID().toString().take(8),
            name = name.trim().ifEmpty { "Свой список" }.take(60),
            description = "Импортировано из файла",
            url = "",
        )
        return registerCustom(source) {
            val rules = linkedSetOf<String>()
            text.lineSequence().forEach { line -> ListParser.parse(line, wildcardPlain = true)?.let(rules::add) }
            check(rules.isNotEmpty()) { "В файле нет доменов" }
            check(rules.size <= MAX_SOURCE_RULES) { "Слишком много правил — ${rules.size}" }
            save(source.parts.first(), rules)
        }
    }

    fun removeCustomList(id: String): Status = synchronized(lock) {
        val state = readState()
        val target = state.customLists.firstOrNull { it.id == id }
        if (target != null) {
            state.customLists.remove(target)
            state.enabled.remove(id)
            File(listsDir, "$id.list").delete()
        }
        commit(state)
        status()
    }

    private fun registerCustom(source: Source, load: () -> Unit): Status {
        load()
        return synchronized(lock) {
            val state = readState()
            check(state.customLists.size < MAX_CUSTOM_LISTS) { "Лимит своих списков — $MAX_CUSTOM_LISTS" }
            state.customLists.add(source)
            state.enabled.add(source.id)
            try {
                commit(state)
            } catch (e: Exception) {
                File(listsDir, "${source.id}.list").delete()
                throw e
            }
            status()
        }
    }

    // ───────────── Внутренности ─────────────

    private fun allSources(state: State): List<Source> = CATALOG + state.customLists

    private fun findSource(id: String): Source? =
        CATALOG.firstOrNull { it.id == id } ?: synchronized(lock) { readState() }.customLists.firstOrNull { it.id == id }

    private fun partFile(part: Part) = File(listsDir, "${part.id}.list")

    private fun isReady(source: Source) = source.parts.any { partFile(it).isFile }

    private fun customSource(id: String, name: String, description: String, url: String) = Source(
        id = id,
        name = name,
        description = description,
        kind = Kind.CUSTOM,
        parts = listOf(Part(id, name, if (url.isBlank()) emptyList() else listOf(url), wildcard = true)),
        custom = true,
    )

    private fun countLines(file: File): Int {
        val key = file.absolutePath
        val stamp = file.lastModified() xor file.length()
        countCache[key]?.let { (cachedStamp, count) -> if (cachedStamp == stamp) return count }
        val count = file.useLines { it.count() }
        countCache[key] = stamp to count
        return count
    }

    /** Пересобрать объединённый файл и только после успеха записать состояние. */
    private fun commit(state: State) {
        rebuild(state)
        writeState(state)
        notifyChanged()
    }

    private fun removeActiveFile() {
        if (active.exists() && !active.delete()) {
            runCatching { active.writeText("") }
        }
        countCache.remove(active.absolutePath)
    }

    private fun rebuild(state: State) {
        if (!state.master) {
            removeActiveFile()
            return
        }
        val exact = HashSet<String>()
        val suffix = HashSet<String>()
        state.counts.clear()
        for (source in allSources(state)) {
            if (source.id !in state.enabled) continue
            val own = HashSet<String>()
            for (part in source.parts) {
                val file = partFile(part)
                if (!file.isFile) continue
                file.useLines { lines ->
                    lines.map(String::trim).filter { it.isNotEmpty() && own.add(it) }.forEach { rule ->
                        if (rule.startsWith("+.")) suffix.add(rule.substring(2)) else exact.add(rule)
                    }
                }
            }
            if (own.isNotEmpty()) state.counts[source.id] = own.size
        }
        suffix.addAll(state.custom)
        // Списки сильно пересекаются: домен, уже закрытый правилом выше, второй раз не нужен.
        fun coveredByParent(domain: String): Boolean {
            var dot = domain.indexOf('.')
            while (dot >= 0) {
                if (domain.substring(dot + 1) in suffix) return true
                dot = domain.indexOf('.', dot + 1)
            }
            return false
        }
        val wide = suffix.filterNot(::coveredByParent)
        val single = exact.filterNot { it in suffix || coveredByParent(it) }
        check(wide.size + single.size <= MAX_RULES) {
            "Слишком много правил (${wide.size + single.size} из $MAX_RULES) — отключите часть списков"
        }
        dir.mkdirs()
        val temp = File.createTempFile("adblock-merge-", ".tmp", dir)
        try {
            temp.bufferedWriter().use { out ->
                wide.forEach { out.append("+.").append(it).append('\n') }
                single.forEach { out.append(it).append('\n') }
                state.allow.forEach { out.append("@@").append(it).append('\n') }
            }
            check(temp.renameTo(active)) { "Не удалось сохранить список фильтра" }
            countCache.remove(active.absolutePath)
            state.stale = false
        } finally {
            temp.delete()
        }
    }

    /**
     * Скачивает все части списка (или только недостающие) и возвращает названия тех, что
     * не скачались. Прежний файл такой части остаётся. Ошибка — только если нет ни одной.
     */
    private fun fetch(source: Source, onlyMissing: Boolean = false): List<String> {
        val wanted = source.parts.filter { it.urls.isNotEmpty() && !(onlyMissing && partFile(it).isFile) }
        if (wanted.isEmpty()) return emptyList()
        listsDir.mkdirs()
        val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(PARALLEL_DOWNLOADS, wanted.size))
        try {
            wanted.map { part ->
                pool.submit(Runnable {
                    runCatching { download(part) }.onFailure { errors[part.name] = it.message.orEmpty() }
                })
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        if (!isReady(source)) {
            throw java.io.IOException("Не удалось загрузить «${source.name}»: ${errors.values.firstOrNull().orEmpty()}")
        }
        return wanted.map { it.name }.filter(errors::containsKey)
    }

    /** Скачивает один файл, приводит его к правилам и атомарно сохраняет. Без общей блокировки. */
    private fun download(part: Part) {
        var lastError: Exception? = null
        // Через работающий туннель, а если он не ответил — напрямую.
        val tunnel = TunnelHttpConnection.route(limit = MAX_DOWNLOAD_BYTES.toInt())
        val direct = { url: java.net.URL -> url.openConnection() as HttpURLConnection }
        val routes = if (TunnelManager.running.value) listOf(tunnel, direct) else listOf(direct)
        for (route in routes) for (url in part.urls) {
            var connection: HttpURLConnection? = null
            try {
                val target = URI.create(url).toURL()
                connection = route(target)
                connection.connectTimeout = 12_000
                connection.readTimeout = 60_000
                connection.useCaches = false
                connection.setRequestProperty("User-Agent", "MRTT-AdBlock")
                val code = connection.responseCode
                if (code != 200 && code != 206) throw java.io.IOException("HTTP $code")
                // Тело скачаем кусками в несколько соединений: один поток к GitHub
                // упирается в 350–450 КБ/с, и это не вина телефона.
                connection.disconnect()
                connection = null
                listsDir.mkdirs()
                val raw = File.createTempFile("adblock-raw-", ".tmp", listsDir)
                try {
                    // Скачивание уже идёт на рабочем потоке — ждём его здесь.
                    kotlinx.coroutines.runBlocking {
                        ParallelDownload.toFile(
                            connect = route,
                            url = target,
                            target = raw,
                            maxBytes = MAX_DOWNLOAD_BYTES,
                            connections = PARALLEL_CONNECTIONS,
                        )
                    }
                    val rules = linkedSetOf<String>()
                    var bytes = 0L
                    raw.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            bytes += line.length + 1
                            check(bytes <= MAX_DOWNLOAD_BYTES) { "Список слишком большой" }
                            ListParser.parse(line, part.wildcard)?.let(rules::add)
                        }
                    }
                    check(rules.size >= MIN_SOURCE_RULES) { "Список ${part.name} неполный (${rules.size} правил)" }
                    check(rules.size <= MAX_SOURCE_RULES) { "Список ${part.name} слишком большой (${rules.size} правил)" }
                    save(part, rules)
                    return
                } finally {
                    raw.delete()
                }
            } catch (e: java.io.IOException) {
                lastError = e
            } catch (e: IllegalStateException) {
                lastError = e
            } finally {
                connection?.disconnect()
            }
        }
        throw java.io.IOException(lastError?.message ?: "нет ответа", lastError)
    }

    private fun save(part: Part, rules: Set<String>) {
        listsDir.mkdirs()
        val temp = File.createTempFile("adblock-download-", ".tmp", listsDir)
        try {
            temp.writeText(rules.joinToString("\n") + "\n")
            check(temp.renameTo(partFile(part))) { "Не удалось сохранить список ${part.name}" }
        } finally {
            temp.delete()
        }
    }

    private fun readState(): State {
        val text = runCatching { stateFile.readText() }.getOrDefault("{}")
        val json = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        val customLists = json.optJSONArray("customLists")?.let { arr ->
            (0 until arr.length()).mapNotNull { index ->
                val item = arr.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id")
                if (!id.startsWith("c-")) return@mapNotNull null
                customSource(id, item.optString("name", id), item.optString("description"), item.optString("url"))
            }.toMutableList()
        } ?: mutableListOf()
        val known = (CATALOG.map { it.id } + customLists.map { it.id }).toSet()
        val defaults = CATALOG.filter { it.enabledByDefault }.map { it.id }.toSet()
        val hasSavedEnabled = json.optJSONArray("enabled") != null
        val enabled = json.optJSONArray("enabled")?.let { arr ->
            readStrings(arr).map { LEGACY_IDS[it] ?: it }.filter { it in known }.toMutableSet()
        } ?: defaults.toMutableSet()
        val seenDefaults = json.optJSONArray("seenDefaults")?.let { arr ->
            readStrings(arr).map { LEGACY_IDS[it] ?: it }.filter { it in known }.toMutableSet()
        } ?: defaults.toMutableSet()
        if (hasSavedEnabled) {
            // Подключаем только по-настоящему новые источники по умолчанию, появившиеся после обновления;
            // списки, которые пользователь уже видел и выключил вручную, обратно не включаем.
            val addedDefaults = defaults - seenDefaults
            enabled.addAll(addedDefaults)
            seenDefaults.addAll(defaults)
        }
        return State(
            master = json.optBoolean("master", false),
            enabled = enabled,
            seenDefaults = seenDefaults,
            custom = readStrings(json.optJSONArray("custom")),
            allow = readStrings(json.optJSONArray("allow")),
            customLists = customLists,
            autoUpdateHours = json.optInt("autoUpdateHours", 0),
            lastAuto = json.optLong("lastAuto", 0L),
            counts = json.optJSONObject("counts")?.let { map ->
                map.keys().asSequence().associateWith { map.optInt(it) }.toMutableMap()
            } ?: mutableMapOf(),
            // Файл прежней сборки мог содержать лишнее: списки разбирались иначе.
            stale = json.optBoolean("stale", false) || json.optInt("format", 1) < STATE_FORMAT,
        )
    }

    private fun readStrings(arr: JSONArray?): MutableList<String> =
        arr?.let { a -> (0 until a.length()).mapNotNull { runCatching { a.getString(it) }.getOrNull() }.toMutableList() }
            ?: mutableListOf()

    private fun writeState(state: State) {
        val json = JSONObject()
            .put("master", state.master)
            .put("enabled", JSONArray(state.enabled.toList()))
            .put("seenDefaults", JSONArray(state.seenDefaults.sorted()))
            .put("custom", JSONArray(state.custom))
            .put("allow", JSONArray(state.allow))
            .put("autoUpdateHours", state.autoUpdateHours)
            .put("lastAuto", state.lastAuto)
            .put("counts", JSONObject(state.counts.toMap()))
            .put("stale", state.stale)
            .put("format", STATE_FORMAT)
            .put(
                "customLists",
                JSONArray(state.customLists.map {
                    JSONObject().put("id", it.id).put("name", it.name).put("description", it.description)
                        .put("url", it.urls.firstOrNull().orEmpty())
                }),
            )
        dir.mkdirs()
        val temp = File.createTempFile("adblock-state-", ".tmp", dir)
        try {
            temp.writeText(json.toString())
            check(temp.renameTo(stateFile)) { "Не удалось сохранить состояние фильтра" }
        } finally {
            temp.delete()
        }
    }

    private data class State(
        var master: Boolean,
        val enabled: MutableSet<String>,
        val seenDefaults: MutableSet<String>,
        val custom: MutableList<String>,
        val allow: MutableList<String>,
        val customLists: MutableList<Source>,
        var autoUpdateHours: Int,
        var lastAuto: Long,
        /** Сколько разных правил в каждом включённом списке. */
        val counts: MutableMap<String, Int>,
        /** Файл [active] отстаёт от состояния и должен быть пересобран. */
        var stale: Boolean,
    )

    companion object {
        private val lock = Any()
        private val countCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
        private val masterGeneration = AtomicLong(0L)
        private val changeSeq = AtomicLong(0L)
        private val _changes = MutableStateFlow(0L)

        /** Счётчик изменений состояния AdBlock для синхронизации всех экранов приложения. */
        val changes: StateFlow<Long> = _changes.asStateFlow()

        /** true, если главный выключатель был включён автоматически при запуске «Без VPN-туннеля». */
        @Volatile
        var localEnabledMaster: Boolean = false

        private fun notifyChanged() {
            _changes.value = changeSeq.incrementAndGet()
        }

        private const val MIN_SOURCE_RULES = 10
        private const val MAX_SOURCE_RULES = 300_000
        private const val MAX_RULES = 600_000
        private const val PARALLEL_DOWNLOADS = 3
        /** Соединений на один файл: куски по 4 МиБ качаются параллельно. */
        private const val PARALLEL_CONNECTIONS = 8
        private const val STATE_FORMAT = 2
        private const val MAX_CUSTOM = 500
        private const val MAX_CUSTOM_LISTS = 20
        private const val MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024

        private const val RAW = "https://raw.githubusercontent.com"

        private fun geosite(name: String) = listOf(
            "$RAW/MetaCubeX/meta-rules-dat/meta/geo/geosite/$name.list",
            "https://cdn.jsdelivr.net/gh/MetaCubeX/meta-rules-dat@meta/geo/geosite/$name.list",
        )

        private fun github(path: String, vararg mirrors: String) = listOf("$RAW/$path") + mirrors.toList()

        private fun hagezi(name: String) = github(
            "hagezi/dns-blocklists/main/wildcard/$name-onlydomains.txt",
            "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@latest/wildcard/$name-onlydomains.txt",
        )

        private fun adguard(file: String, id: Int) = github(
            "AdguardTeam/FiltersRegistry/master/filters/$file/filter.txt",
            "https://filters.adtidy.org/extension/chromium/filters/$id.txt",
        )

        /** Каталог: один пункт на вид блокировки, внутри — все его списки сразу. */
        val CATALOG: List<Source> = listOf(
            Source(
                "ads", "Реклама", "Мировая и российская: MetaCubeX, AdGuard, HaGeZi, OISD", Kind.ADS,
                listOf(
                    Part("ads", "MetaCubeX", geosite("category-ads-all")),
                    Part("ru-ads", "MetaCubeX Россия", geosite("category-ru@ads")),
                    Part("adguard-dns", "AdGuard DNS", adguard("filter_15_DnsFilter", 15)),
                    Part("adguard-russian", "AdGuard Russian", adguard("filter_1_Russian", 1)),
                    Part("adguard-mobile", "AdGuard Mobile", adguard("filter_11_Mobile", 11)),
                    Part("hagezi-pro", "HaGeZi Pro", hagezi("pro"), wildcard = true),
                    Part(
                        "oisd-small", "OISD",
                        github("sjhgvr/oisd/main/domainswild2_small.txt", "https://small.oisd.nl/domainswild2"),
                        wildcard = true,
                    ),
                ),
                enabledByDefault = true,
            ),
            Source(
                "trackers", "Трекеры и телеметрия",
                "Счётчики, аналитика, слежка сайтов, Windows, телефонов и ТВ: MetaCubeX, AdGuard, HaGeZi", Kind.TRACKERS,
                listOf(
                    Part("trackers", "MetaCubeX", geosite("category-ads-and-telemetry")),
                    Part("telemetry", "MetaCubeX телеметрия", geosite("category-telemetry")),
                    Part("public-tracker", "MetaCubeX трекеры", geosite("category-public-tracker")),
                    Part("ru-telemetry", "MetaCubeX Россия", geosite("category-ru@telemetry")),
                    Part("win-spy", "MetaCubeX Windows", geosite("win-spy")),
                    Part("adguard-spyware", "AdGuard Tracking", adguard("filter_3_Spyware", 3)),
                    Part("spy-hosts", "WindowsSpyBlocker", github("crazy-max/WindowsSpyBlocker/master/data/hosts/spy.txt")),
                    Part("smarttv", "Smart TV", github("Perflyst/PiHoleBlocklist/master/SmartTV.txt")),
                    Part("android-tracking", "Android", github("Perflyst/PiHoleBlocklist/master/android-tracking.txt")),
                ) + listOf(
                    "samsung" to "Samsung", "xiaomi" to "Xiaomi", "huawei" to "Huawei", "oppo-realme" to "OnePlus, OPPO, realme",
                    "vivo" to "vivo", "apple" to "Apple", "tiktok" to "TikTok", "amazon" to "Amazon",
                    "winoffice" to "Windows и Office", "lgwebos" to "LG TV", "roku" to "Roku",
                ).map { (id, name) -> Part("native-$id", name, hagezi("native.$id"), wildcard = true) },
                enabledByDefault = true,
            ),
            Source(
                "malware", "Вирусы и мошенники", "Вредоносные, фишинговые и поддельные сайты: HaGeZi, Dandelion Sprout",
                Kind.MALWARE,
                listOf(
                    Part("threat", "HaGeZi Threat", hagezi("tif.mini"), wildcard = true),
                    Part("fake", "HaGeZi Fake", hagezi("fake"), wildcard = true),
                    Part(
                        "antimalware", "Anti-Malware",
                        github("DandelionSprout/adfilt/master/Alternate%20versions%20Anti-Malware%20List/AntiMalwareHosts.txt"),
                    ),
                ),
            ),
        )

        /** Прежние отдельные списки → общий пункт, в который они вошли. */
        private val LEGACY_IDS = mapOf(
            "ru-ads" to "ads", "adguard-ru" to "ads", "adguard-dns" to "ads", "hagezi-pro" to "ads",
            "stevenblack" to "ads", "anudeep" to "ads",
            "telemetry" to "trackers", "ru-telemetry" to "trackers", "ph00lt0" to "trackers", "win-spy" to "trackers",
            "spy-hosts" to "trackers", "smarttv" to "trackers",
            "antimalware" to "malware",
        )
    }
}
