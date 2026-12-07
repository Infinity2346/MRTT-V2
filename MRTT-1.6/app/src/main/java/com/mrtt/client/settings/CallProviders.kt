package com.mrtt.client

/**
 * Транспорты, которые берут TURN по гостевой ссылке на звонок: Яндекс Телемост
 * и Одноклассники. Креды получает Go-клиент (go_client/creds_telemost.go,
 * creds_okru.go), приложению нужно только передать ему ссылки.
 */
internal object CallProviders {
    const val TELEMOST = "telemost"
    const val OK = "ok"

    /** Потоки на один звонок — как у VK (go_client/group.go, workersPerGroup). */
    private const val WORKERS_PER_CALL = 10
    const val TELEMOST_MAX_WORKERS = 3 * WORKERS_PER_CALL
    const val OK_MAX_WORKERS = 100
    const val MAX_LINKS = 10

    fun isCallProvider(provider: String?) = provider == TELEMOST || provider == OK

    fun title(provider: String) = when (provider) {
        TELEMOST -> "Телемост"
        OK -> "Одноклассники"
        "max" -> "MAX"
        else -> "VK"
    }

    fun maxWorkers(provider: String) = if (provider == TELEMOST) TELEMOST_MAX_WORKERS else OK_MAX_WORKERS

    fun hint(provider: String) = when (provider) {
        TELEMOST -> "Вставьте ссылку на встречу вида telemost.yandex.ru/j/…, созданную без входа в аккаунт для гостей. " +
            "Потоки делятся на участников по 10: чем больше потоков, тем больше «гостей» в вашей встрече."
        else -> "Гостевой вход поддерживает готовые ссылки ok.ru/call/… и ok.ru/messages/join/…; создание звонка в аккаунте автоматически не выполняется."
    }

    private val telemostLink = Regex("""(?i)^(?:https?://)?telemost(?:\.360)?\.yandex\.[a-z.]+/j/([A-Za-z0-9_-]{4,96})(?:[/?#].*)?$""")
    private val okLink = Regex("""(?i)^(?:https?://)?(?:www\.|m\.)?(?:ok|odnoklassniki)\.ru/(?:calls?/(?:join/)?|messages/join/)([A-Za-z0-9_-]{4,96})(?:[/?#].*)?$""")

    /** Ссылки, разобранные из текста: до [MAX_LINKS] без повторов. Неподходящие пропускаются. */
    fun parseLinks(provider: String, raw: String): List<String> {
        val pattern = if (provider == TELEMOST) telemostLink else okLink
        val prefix = if (provider == TELEMOST) "tm:" else "ok:"
        return raw.split(Regex("[,;\\s]+"))
            .map { it.trim().trim('<', '>', '"', '\'') }
            .mapNotNull { pattern.find(it)?.groupValues?.get(1) ?: it.removePrefix(prefix).takeIf { id ->
                it.startsWith(prefix) && Regex("^[A-Za-z0-9_-]{4,96}$").matches(id)
            } }
            .distinct().take(MAX_LINKS)
            .map { prefix + it }
    }

    /** Сколько ссылок в тексте не распознано: для подсказки в настройках. */
    fun rejectedCount(provider: String, raw: String): Int {
        val total = raw.split(Regex("[,;\\s]+")).count { it.isNotBlank() }
        return (total - parseLinks(provider, raw).size).coerceAtLeast(0)
    }
}
