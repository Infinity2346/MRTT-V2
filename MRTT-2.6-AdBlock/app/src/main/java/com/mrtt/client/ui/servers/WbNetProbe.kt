package com.mrtt.client.ui

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Проверка, доходит ли телефон до серверов звонков WB.
 *
 * Звонок внутри приложения обрывается на первом шаге: страница открывает
 * `wss://calls.wb.ru/v1/connect` и сразу закрывает. Из обычной сети этот адрес
 * отвечает («101 Switching Protocols»), поэтому нужно понять, чья это сторона —
 * сеть телефона (оператор, VPN, блокировка порта) или сама страница WB.
 *
 * Проверка идёт мимо страницы, обычными сокетами приложения, и пишется в запись:
 * «сеть: calls.wb.ru:443 — соединение за 120 мс».
 */
internal object WbNetProbe {
    private val hosts = listOf(
        "chat.wb.ru" to 443,
        "calls.wb.ru" to 443,
        "calls-n1.wb.ru" to 4443,
        "calls-n2.wb.ru" to 4443,
    )

    /** Занимает до ~20 секунд, звать только из фонового потока. */
    fun run(): List<String> {
        val out = ArrayList<String>()
        for ((host, port) in hosts) {
            val started = System.currentTimeMillis()
            val text = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), TIMEOUT_MS)
                    "соединение за " + (System.currentTimeMillis() - started) + " мс"
                }
            }.getOrElse { error -> "нет соединения: " + reason(error) }
            out += "$host:$port — $text"
        }
        out += callChannel()
        return out
    }

    /** Настоящее рукопожатие с каналом звонков: так видно, отвечает ли WB. */
    private fun callChannel(): String {
        val client = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val latch = CountDownLatch(1)
        val started = System.currentTimeMillis()
        var result = "канал звонков молчит " + (TIMEOUT_MS / 1000) + " секунд"
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                result = "канал звонков открылся за " + (System.currentTimeMillis() - started) + " мс"
                latch.countDown()
                runCatching { webSocket.close(1000, null) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (bytes.size > 0) {
                    result = "канал звонков открылся, WB прислал " + bytes.size + " байт"
                    latch.countDown()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                result = "канал звонков не открылся: " + reason(t)
                latch.countDown()
            }
        }
        val socket = runCatching {
            client.newWebSocket(Request.Builder().url("wss://calls.wb.ru/v1/connect").build(), listener)
        }.getOrElse { error -> return "канал звонков: " + reason(error) }
        runCatching { latch.await(TIMEOUT_MS.toLong() + 2000, TimeUnit.MILLISECONDS) }
        runCatching { socket.cancel() }
        runCatching { client.dispatcher.executorService.shutdown() }
        return result
    }

    private fun reason(error: Throwable): String {
        val text = error.message ?: error.javaClass.simpleName
        return text.replace(Regex("\\s+"), " ").trim().take(120).ifEmpty { "без пояснения" }
    }

    private const val TIMEOUT_MS = 4000
}
