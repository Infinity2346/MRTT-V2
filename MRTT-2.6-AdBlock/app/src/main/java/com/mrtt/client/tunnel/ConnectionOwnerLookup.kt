package com.mrtt.client

import android.net.ConnectivityManager
import android.system.OsConstants
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Android API 29+: возвращает UID владельца TCP/UDP-сокета или -1, если
 * соединение не найдено. Для UDP sendto без connect() kernel может хранить только
 * локальный порт, поэтому после точного tuple ищем частичный match.
 *
 * AOSP для UDP сама делает fallback с wildcard remote. Явно повторяем его и
 * для wildcard local: это помогает на OEM-прошивках, где inet_diag не совпадает
 * с socket, созданный через sendto.
 */
internal object ConnectionOwnerLookup {
    private val ipv4Any: InetAddress = InetAddress.getByAddress(ByteArray(4))
    private val ipv6Any: InetAddress = InetAddress.getByAddress(ByteArray(16))

    private fun toIpv4MappedIpv6(addr: InetAddress): InetAddress? {
        val raw = addr.address
        if (raw.size != 4) return null
        val mapped = ByteArray(16)
        mapped[10] = 0xff.toByte()
        mapped[11] = 0xff.toByte()
        System.arraycopy(raw, 0, mapped, 12, 4)
        return InetAddress.getByAddress(mapped)
    }

    fun resolve(
        cm: ConnectivityManager,
        proto: Int,
        src: InetAddress,
        sport: Int,
        dst: InetAddress,
        dport: Int,
    ): Int {
        val local = InetSocketAddress(src, sport)
        val remote = InetSocketAddress(dst, dport)
        val uid = cm.getConnectionOwnerUid(proto, local, remote)
        if (uid >= 0) return uid

        if (proto != OsConstants.IPPROTO_UDP) {
            // Dual-stack AF_INET6 TCP sockets sending IPv4 traffic appear in inet6_diag
            // with IPv4-mapped IPv6 addresses on Android 10+.
            val src6 = toIpv4MappedIpv6(src)
            val dst6 = toIpv4MappedIpv6(dst)
            if (src6 != null && dst6 != null) {
                val uid6 = cm.getConnectionOwnerUid(proto, InetSocketAddress(src6, sport), InetSocketAddress(dst6, dport))
                if (uid6 >= 0) return uid6
            }
            return uid
        }

        // Unconnected UDP sendto sockets bound to 0.0.0.0 (IPv4 wildcard).
        val wildcardRemote4 = InetSocketAddress(ipv4Any, 0)
        val wildcardLocal4 = InetSocketAddress(ipv4Any, sport)
        val uid4 = cm.getConnectionOwnerUid(proto, wildcardLocal4, wildcardRemote4)
        if (uid4 >= 0) return uid4

        // Dual-stack AF_INET6 UDP sockets (used by netd, Cronet, OkHttp/Java on Android 10–16)
        // store their local/remote addresses in inet6_diag as :: or ::ffff:a.b.c.d.
        val src6 = toIpv4MappedIpv6(src)
        val dst6 = toIpv4MappedIpv6(dst)
        if (src6 != null && dst6 != null) {
            val uidMapped = cm.getConnectionOwnerUid(proto, InetSocketAddress(src6, sport), InetSocketAddress(dst6, dport))
            if (uidMapped >= 0) return uidMapped
        }
        val wildcardRemote6 = InetSocketAddress(ipv6Any, 0)
        val wildcardLocal6 = InetSocketAddress(ipv6Any, sport)
        return cm.getConnectionOwnerUid(proto, wildcardLocal6, wildcardRemote6)
    }
}
