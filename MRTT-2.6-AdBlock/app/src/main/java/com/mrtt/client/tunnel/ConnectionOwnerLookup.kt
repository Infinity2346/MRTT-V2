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
        if (uid >= 0 || proto != OsConstants.IPPROTO_UDP) return uid

        // AOSP уже пробует partial match по исходному address+port внутри
        // первого вызова. Здесь нужен только случай socket, привязанного к
        // 0.0.0.0: wildcard и по local, и по remote (unconnected sendto).
        val wildcardRemote = InetSocketAddress(0)
        val wildcardLocal = InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), sport)
        return cm.getConnectionOwnerUid(proto, wildcardLocal, wildcardRemote)
    }
}
