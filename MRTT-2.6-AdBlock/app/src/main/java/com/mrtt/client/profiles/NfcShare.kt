package com.mrtt.client

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/** Конфиг через NFC: запись на метку или передача на телефон рядом. */
internal object NfcShare {
    /** Сколько байт помещается на обычные наклейки. */
    private val tags = listOf("NTAG213" to 137, "NTAG215" to 480, "NTAG216" to 850)

    fun adapter(context: Context): NfcAdapter? = runCatching { NfcAdapter.getDefaultAdapter(context) }.getOrNull()

    fun message(link: String): NdefMessage = NdefMessage(arrayOf(NdefRecord.createUri(link)))

    /** Самая маленькая подходящая наклейка; null — ссылка не влезет ни на одну обычную. */
    fun smallestTag(bytes: Int): String? = tags.firstOrNull { bytes <= it.second }?.first

    /** Может ли телефон сам притвориться меткой. */
    fun canBeTag(context: Context) = context.packageManager.hasSystemFeature("android.hardware.nfc.hce")

    fun listen(activity: Activity, onTag: (Tag) -> Unit) {
        adapter(activity)?.enableReaderMode(activity, { onTag(it) },
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V,
            Bundle().apply { putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 500) })
    }

    fun stopListening(activity: Activity) = runCatching { adapter(activity)?.disableReaderMode(activity) }

    /** Пишет ссылку и сверяет записанное. Возвращает готовый текст для экрана. */
    fun write(tag: Tag, link: String): Result<Unit> = runCatching {
        val message = message(link)
        val size = message.toByteArray().size
        val ndef = Ndef.get(tag)
        if (ndef != null) {
            ndef.use {
                it.connect()
                check(it.isWritable) { "Эта метка закрыта от записи. Возьмите другую." }
                check(size <= it.maxSize) { "Метка мала: на ней ${it.maxSize} байт, а нужно $size. Возьмите метку с большей памятью." }
                it.writeNdefMessage(message)
                check(it.ndefMessage?.toByteArray()?.contentEquals(message.toByteArray()) == true) { "Метка записалась не полностью. Приложите ещё раз." }
            }
            return@runCatching
        }
        val blank = NdefFormatable.get(tag) ?: error("Эта метка не подходит для ссылок.")
        blank.use { it.connect(); it.format(message) }
    }.recoverCatching { problem ->
        throw if (problem is IllegalStateException) problem
        else IllegalStateException("Не получилось. Подержите телефон у метки дольше и не двигайте.", problem)
    }

    /** Телефон отвечает как метка, только пока открыто окно передачи. */
    @Volatile
    internal var offered: Type4Tag? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun offer(activity: Activity, link: String) {
        val tag = Type4Tag(message(link).toByteArray())
        offered = tag
        enableTag(activity, true)
        // О включённой службе система узнаёт не сразу.
        for (delay in longArrayOf(0, 500, 1_500)) main.postDelayed({
            if (offered === tag) runCatching {
                CardEmulation.getInstance(adapter(activity)).setPreferredService(activity, ComponentName(activity, NfcShareService::class.java))
            }
        }, delay)
    }

    /** Выключенной службы для Android нет: телефон не отвечает от имени MRTT ни одному считывателю. */
    fun enableTag(context: Context, on: Boolean) {
        runCatching {
            val service = ComponentName(context, NfcShareService::class.java)
            val packages = context.packageManager
            val enabled = packages.getComponentEnabledSetting(service) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            if (enabled != on) packages.setComponentEnabledSetting(
                service,
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    /** Ссылка MRTT с метки или с телефона рядом. */
    fun read(tag: Tag): Result<String> = runCatching {
        val ndef = Ndef.get(tag) ?: error("На этой метке нет ссылки MRTT.")
        val message = ndef.cachedNdefMessage ?: ndef.use { it.connect(); it.ndefMessage }
        message?.records?.firstNotNullOfOrNull { record -> record.toUri()?.takeIf(::isConfig)?.toString() }
            ?: error("На этой метке нет ссылки MRTT.")
    }.recoverCatching { problem ->
        throw if (problem is IllegalStateException) problem
        else IllegalStateException("Не получилось. Подержите телефоны вместе дольше и не двигайте.", problem)
    }

    private fun isConfig(uri: Uri) = uri.scheme?.lowercase() in setOf("mrtt", "mrttsub")

    fun stopOffering(activity: Activity) {
        if (offered == null) return
        offered = null
        runCatching { CardEmulation.getInstance(adapter(activity)).unsetPreferredService(activity) }
        enableTag(activity, false)
    }
}

/** Ответы обычной метки NFC Forum Type 4. Другому телефону не нужно ничего нажимать. */
internal class Type4Tag(message: ByteArray) {
    private val file = byteArrayOf((message.size shr 8).toByte(), message.size.toByte()) + message
    private val about = byteArrayOf(0, 15, 0x20, 0, 0xFF.toByte(), 0, 0x34, 4, 6, 0xE1.toByte(), 4,
        (file.size shr 8).toByte(), file.size.toByte(), 0, 0xFF.toByte())
    private var open: ByteArray? = null

    init { require(message.size <= MAX_MESSAGE) { "Ссылка слишком длинная" } }

    @Synchronized
    fun answer(command: ByteArray): ByteArray {
        if (command.size < 4 || command[0] != 0.toByte()) return NOT_SUPPORTED
        return when (command[1].toInt() and 0xFF) {
            0xA4 -> select(command)
            0xB0 -> read(command)
            else -> NOT_SUPPORTED
        }
    }

    private fun select(command: ByteArray): ByteArray {
        if (command.size < 5) return NOT_FOUND
        val length = command[4].toInt() and 0xFF
        if (command.size < 5 + length) return NOT_FOUND
        val name = command.copyOfRange(5, 5 + length)
        if (command[2].toInt() == 4) {
            open = null
            return if (name.contentEquals(APP)) OK else NOT_FOUND
        }
        open = when {
            name.contentEquals(byteArrayOf(0xE1.toByte(), 3)) -> about
            name.contentEquals(byteArrayOf(0xE1.toByte(), 4)) -> file
            else -> return NOT_FOUND
        }
        return OK
    }

    private fun read(command: ByteArray): ByteArray {
        val data = open ?: return NOT_FOUND
        val offset = ((command[2].toInt() and 0xFF) shl 8) or (command[3].toInt() and 0xFF)
        if (offset > data.size) return WRONG_OFFSET
        val wanted = if (command.size > 4) (command[4].toInt() and 0xFF).let { if (it == 0) 256 else it } else 256
        return data.copyOfRange(offset, minOf(data.size, offset + minOf(wanted, 255))) + OK
    }

    companion object {
        const val MAX_MESSAGE = 32_000
        private val APP = byteArrayOf(0xD2.toByte(), 0x76, 0, 0, 0x85.toByte(), 1, 1)
        private val OK = byteArrayOf(0x90.toByte(), 0)
        internal val NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        private val WRONG_OFFSET = byteArrayOf(0x6B, 0)
        private val NOT_SUPPORTED = byteArrayOf(0x6D, 0)
    }
}

class NfcShareService : HostApduService() {
    override fun processCommandApdu(command: ByteArray, extras: Bundle?): ByteArray = NfcShare.offered?.answer(command) ?: Type4Tag.NOT_FOUND
    override fun onDeactivated(reason: Int) = Unit
}
