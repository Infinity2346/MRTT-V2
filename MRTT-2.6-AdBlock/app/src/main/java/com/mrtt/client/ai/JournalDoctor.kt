package com.mrtt.client

/** Разбор журнала по правилам: на телефоне, без интернета и без модели. */
internal object JournalDoctor {
    enum class Fix { NONE, RECONNECT, AUTO_DNS }

    /** [line] — строка журнала, на которой основан вывод. */
    data class Finding(val what: String, val why: String, val todo: String, val fix: Fix, val line: String)

    private class Rule(val marks: List<String>, val what: String, val why: String, val todo: String, val fix: Fix = Fix.NONE)

    // Порядок — от причин, из-за которых подключиться нельзя совсем, к временным.
    private val rules = listOf(
        Rule(listOf("неверный пароль подключения"), "Сервер не пустил телефон.", "Пароль в конфиге не подходит или его уже поменяли.",
            "Попросите у владельца сервера новую ссылку или QR и добавьте её вместо старой."),
        Rule(listOf("срок действия пароля истёк"), "Сервер не пустил телефон.", "Срок этого доступа закончился.",
            "Попросите владельца сервера продлить доступ. Ссылка останется прежней."),
        Rule(listOf("пароль привязан к другому устройству", "лимит устройств"), "Сервер не пустил телефон.",
            "Доступ уже занят другими устройствами.", "На сервере удалите старое устройство или увеличьте число устройств."),
        Rule(listOf("FATAL_AUTH: доступ запрещён"), "Сервер не пустил телефон.", "Сервер запретил этот доступ.",
            "Проверьте на сервере, что доступ включён."),
        Rule(listOf("Критическое отсутствие сети"), "Связь пропала.", "Телефон долго не мог никуда достучаться.",
            "Проверьте интернет без MRTT и подключитесь снова.", Fix.RECONNECT),
        Rule(listOf("Flood Control", "Flood control", "HTTP 429", "сервер привязки TURN временно занят"), "Сервис не дал подключиться.",
            "Он ограничил частые запросы. Обычно это проходит само.", "Подождите 10–15 минут или выберите другой сервис."),
        Rule(listOf("не привязан аккаунт", "не привязан на этом устройстве", "Свой аккаунт не привязан", "отклонил сессию привязки",
            "Ключ привязки недоступен"), "Нет доступа к сервису.", "Аккаунт не привязан, или сервис завершил его вход.",
            "Привяжите аккаунт заново: на сервере в разделе привязок или у себя на вкладке «Транспорт»."),
        Rule(listOf("сертификат сервера привязки не совпадает", "неверный отпечаток сервера привязки"), "Сервер не узнан.",
            "Его сертификат не совпал с конфигом. Так бывает после переустановки сервера.", "Получите новую ссылку с сервера и добавьте её."),
        Rule(listOf("WB не принял вход", "Token validation failed"), "WB Chat не пустил.",
            "WB закрыл звонки для сторонних программ: вход верный, но доступ он больше не выдаёт.",
            "Выберите VK, MAX или OK: через WB сейчас не подключиться."),
        Rule(listOf("HTTP 502", "сейчас не выдаёт TURN-доступ", "не выдал TURN-доступ"), "Сервер не получил звонок от сервиса.",
            "Вход в аккаунт на сервере мог устареть, или сервис временно не отвечает.",
            "Подключитесь ещё раз. Если не поможет, привяжите аккаунт на сервере заново.", Fix.RECONNECT),
        Rule(listOf("IP Mismatch"), "Соединение сбросилось.", "У телефона сменился адрес, например при переходе с Wi-Fi на мобильную сеть.",
            "Подключитесь заново.", Fix.RECONNECT),
        Rule(listOf("сервер привязки TURN недоступен", "таймаут handshake", "таймаут — сервер не отвечает", "Таймаут — сервер не отвечает",
            "Сервер не отвечает"), "Сервер молчит.", "Он выключен, перегружен, или к нему нет дороги из этой сети.",
            "Проверьте, что сервер включён, и подключитесь снова.", Fix.RECONNECT),
        Rule(listOf("[DNS] Выбранный DNS не отвечает"), "Сайты могут не открываться.", "Выбранный DNS не отвечает.",
            "Поставьте Авто DNS: он сам найдёт рабочий.", Fix.AUTO_DNS),
        Rule(listOf("Ни одна группа не получила доступ TURN"), "Подключиться не вышло.", "Ни один сервис не дал звонок.",
            "Подключитесь ещё раз или выберите другой сервис.", Fix.RECONNECT),
    )

    private const val READY = "[READY]"
    private val aboutConnection = listOf("не подключ", "не коннект", "не соедин", "обрыв", "отвалил", "отключается", "отключился", "вылетает")
    private val asking = listOf("почему", "не работает", "что случилось", "что с ", "что не так", "разбер")
    private val subject = listOf("vpn", "впн", "туннел", "подключ", "соединен", "mrtt", "мртт", "интернет")
    private val journalWord = Regex("(?<![а-яa-z])(журнал|логи?|лога|логах)(?![а-яa-z])")

    fun asksAbout(lower: String): Boolean = journalWord.containsMatchIn(lower) || aboutConnection.any { it in lower } ||
        (asking.any { it in lower } && subject.any { it in lower })

    /** После удачного подключения прежние ошибки уже ни при чём. */
    private fun current(journal: String): List<String> {
        val lines = journal.lines()
        return lines.drop(lines.indexOfLast { READY in it } + 1)
    }

    fun diagnose(journal: String): Finding? {
        val lines = current(journal)
        for (rule in rules) {
            val line = lines.lastOrNull { line -> rule.marks.any { it in line } } ?: continue
            return Finding(rule.what, rule.why, rule.todo, rule.fix, line.trim().take(240))
        }
        return null
    }

    private val trouble = listOf("ошибка", "не удалось", "не получ", "отказ", "таймаут", "timeout", "fail", "error", "denied", "refused", "отклон", "❌", "⚠")

    /** Короткая выжимка для модели: разные ошибки и последние строки, без адресов и имён. */
    fun digest(journal: String, limit: Int = 24): String {
        val lines = current(journal).ifEmpty { journal.lines() }.filter { it.isNotBlank() && "[СТАТИСТИКА]" !in it }
        val picked = LinkedHashMap<String, String>()
        for (line in lines.asReversed()) {
            if (picked.size >= limit) break
            val clean = redact(line).take(200)
            val shape = clean.replace(Regex("\\d+"), "#")
            if (picked.size < 6 || trouble.any { it in line.lowercase() }) picked.putIfAbsent(shape, clean)
        }
        return picked.values.toList().asReversed().joinToString("\n")
    }

    private val hidden = listOf(
        Regex("[a-zA-Z][a-zA-Z0-9+.-]*://\\S+") to "<ссылка>",
        Regex("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+") to "<почта>",
        Regex("(?<![\\d.])\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?") to "<адрес>",
        Regex("(?<![\\w:])\\[?(?:[0-9a-fA-F]{0,4}:){3,7}[0-9a-fA-F]{0,4}]?(:\\d+)?") to "<адрес>",
        Regex("«[^»]*»|\"[^\"]*\"|'[^']*'") to "<имя>",
        Regex("(?iu)((?:аккаунт|account|профиль|конфиг|пользователь|звонок|звонке|link)\\p{L}*\\s*[:=]?\\s+)(?!<)[^\\s,;)]+") to "$1<имя>",
        Regex("(?iu)(?<![\\p{L}\\d])(?:[\\p{L}\\d_](?:[\\p{L}\\d_-]*[\\p{L}\\d_])?\\.)+(?:xn--[a-z0-9-]+|\\p{L}{2,})(:\\d+)?") to "<сайт>",
        Regex("[A-Za-z0-9_+/=-]{20,}") to "<ключ>",
    )

    fun redact(line: String): String = hidden.fold(line) { text, (what, with) -> what.replace(text, with) }
}
