package com.mrtt.client

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy

internal data class TunnelProxyConfig(
    val type: Proxy.Type,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    val cacheKey: String
        get() = "${type.name}:$host:$port:${username.orEmpty()}:${password.orEmpty().hashCode()}"

    fun toJavaProxy(): Proxy = Proxy(type, InetSocketAddress(host, port))
}

/**
 * Возвращает локальный прокси активного туннеля MRTT (HTTP CONNECT поверх RAW
 * через закрытый unix-сокет [TunnelManager.serviceHttpSocket] или активный SOCKS5),
 * чтобы служебные запросы приложения (Admin API, SSH) шли через туннель,
 * несмотря на исключение самого приложения из Android VPN.
 */
internal object TunnelProxy {
    private val cacheLock = Any()
    private var cachedSocketPath: String? = null
    private var cachedConfig: TunnelProxyConfig? = null

    fun invalidate() {
        synchronized(cacheLock) {
            cachedSocketPath = null
            cachedConfig = null
        }
    }

    fun current(): TunnelProxyConfig? {
        if (!TunnelManager.running.value && !TunnelManager.isReconnecting.value) {
            invalidate()
            return null
        }
        val socketPath = TunnelManager.serviceHttpSocket
        if (!socketPath.isNullOrBlank()) {
            synchronized(cacheLock) {
                if (cachedSocketPath == socketPath && cachedConfig != null) {
                    return cachedConfig
                }
            }
            val queried = queryConnectProxy(socketPath)
            if (queried != null) {
                synchronized(cacheLock) {
                    cachedSocketPath = socketPath
                    cachedConfig = queried
                }
                return queried
            }
        }
        val socks = TunnelManager.activeSocksEndpoint()
        if (socks != null) {
            return TunnelProxyConfig(
                type = Proxy.Type.SOCKS,
                host = socks.host,
                port = socks.port,
                username = socks.username,
                password = socks.password,
            )
        }
        return null
    }

    private fun queryConnectProxy(socketPath: String): TunnelProxyConfig? {
        val channel = LocalSocket()
        return try {
            channel.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            channel.soTimeout = 2_000
            channel.outputStream.write("{\"proxy\":true}\n".toByteArray(Charsets.UTF_8))
            val stream = channel.inputStream.buffered()
            val line = ByteArrayOutputStream()
            while (true) {
                val b = stream.read()
                if (b == -1) return null
                if (b == 10) break
                if (line.size() >= 8_192) return null
                line.write(b)
            }
            val json = JSONObject(line.toString(Charsets.UTF_8.name()))
            if (json.optString("error").isNotEmpty()) return null
            val port = json.optInt("port", 0)
            val token = json.optString("token", "")
            if (port !in 1..65535 || token.isBlank()) return null
            TunnelProxyConfig(
                type = Proxy.Type.HTTP,
                host = "127.0.0.1",
                port = port,
                username = "mrtt",
                password = token,
            )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { channel.close() }
        }
    }
}
