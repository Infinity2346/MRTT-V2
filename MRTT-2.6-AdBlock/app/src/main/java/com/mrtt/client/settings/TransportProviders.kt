package com.mrtt.client

/** Сервисы, через которые идут воркеры, в порядке показа. */
internal val TRANSPORT_SERVICES = listOf("vk", "max", "ok", "wb")

/** Сервисы режимов из нескольких сервисов. WB Chat работает только отдельно. */
private val JOINT_SERVICES = TRANSPORT_SERVICES - "wb"

/** VK + MAX. На сервере так же называется любая пара привязанных сервисов. */
internal const val PROVIDER_BOTH = "both"

/** VK + MAX + OK (Beta). */
internal const val PROVIDER_ALL = "all"

internal fun isMultiProvider(provider: String): Boolean = provider == PROVIDER_BOTH || provider == PROVIDER_ALL

internal fun isTransportProvider(provider: String): Boolean = provider in TRANSPORT_SERVICES || isMultiProvider(provider)

/** Возможен ли режим при этих привязанных сервисах. */
internal fun providerFits(provider: String, bound: Collection<String>): Boolean = when (provider) {
    PROVIDER_ALL -> JOINT_SERVICES.all { it in bound }
    PROVIDER_BOTH -> JOINT_SERVICES.count { it in bound } >= 2
    else -> provider in bound
}

/** Какие сервисы реально работают в режиме. «VK + MAX» никогда не берёт OK, если привязаны оба. */
internal fun providerServices(provider: String, bound: Collection<String> = TRANSPORT_SERVICES): List<String> = when {
    provider == PROVIDER_ALL -> JOINT_SERVICES.filter { it in bound }
    provider == PROVIDER_BOTH && "vk" in bound && "max" in bound -> listOf("vk", "max")
    provider == PROVIDER_BOTH -> JOINT_SERVICES.filter { it in bound }.take(2)
    else -> listOf(provider)
}

/** Самый полный режим для этих сервисов: три — все сразу, два — пара, один — он сам, WB — если других нет. */
internal fun widestProvider(bound: Collection<String>): String? {
    val services = JOINT_SERVICES.filter { it in bound }
    return when (services.size) {
        0 -> sortServices(bound).firstOrNull()
        1 -> services.first()
        2 -> PROVIDER_BOTH
        else -> PROVIDER_ALL
    }
}

internal fun sortServices(services: Collection<String>): List<String> = TRANSPORT_SERVICES.filter { it in services }

internal fun transportProviderTitle(provider: String, bound: Collection<String> = TRANSPORT_SERVICES): String = when (provider) {
    "vk" -> "VK"
    "max" -> "MAX"
    "ok" -> "OK (Beta)"
    "wb" -> "WB не работает"
    PROVIDER_BOTH, PROVIDER_ALL -> providerServices(provider, bound).joinToString(" + ") { transportProviderTitle(it) }
    else -> provider.uppercase()
}

/** «vk:4,max:3» из статистики клиента. */
internal fun parseServiceWorkers(text: String): Map<String, Int> = text.split(',').mapNotNull { part ->
    val service = part.substringBefore(':').trim()
    val count = part.substringAfter(':', "").trim().toIntOrNull() ?: return@mapNotNull null
    if (service in TRANSPORT_SERVICES && count > 0) service to count else null
}.toMap()
