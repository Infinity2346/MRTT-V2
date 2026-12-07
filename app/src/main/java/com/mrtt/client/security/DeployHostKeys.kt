package com.mrtt.client

import android.content.Context
import android.os.Looper
import android.util.Base64
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class DeployHostKeys(context: Context) : HostKeyRepository {
    private val trust = context.applicationContext.getSharedPreferences("deploy_ssh_hosts", Context.MODE_PRIVATE)

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val fingerprint = "SHA256:" + Base64.encodeToString(digest, Base64.NO_PADDING or Base64.NO_WRAP)
        trust.getString(host, null)?.let { stored ->
            return if (stored == fingerprint) HostKeyRepository.OK else HostKeyRepository.CHANGED
        }
        if (!confirm(host, fingerprint)) return HostKeyRepository.NOT_INCLUDED
        return synchronized(pinLock) {
            when (trust.getString(host, null)) {
                fingerprint -> HostKeyRepository.OK
                null -> if (trust.edit().putString(host, fingerprint).commit()) {
                    HostKeyRepository.OK
                } else {
                    HostKeyRepository.NOT_INCLUDED
                }
                else -> HostKeyRepository.CHANGED
            }
        }
    }

    override fun add(hostkey: HostKey?, userinfo: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "MRTT deploy"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()

    private fun confirm(host: String, fingerprint: String): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false

        val prompt = Confirmation(host, fingerprint)
        if (!pending.compareAndSet(null, prompt)) return false
        return try {
            prompt.await()
        } finally {
            pending.compareAndSet(prompt, null)
        }
    }

    internal class Confirmation(val host: String, val fingerprint: String) {
        private val approved = AtomicBoolean(false)
        private val finished = CountDownLatch(1)
        fun answer(trusted: Boolean) { approved.set(trusted); finished.countDown() }
        fun await() = finished.await(90, TimeUnit.SECONDS) && approved.get()
    }

    internal companion object {
        private val pinLock = Any()
        private val pending = MutableStateFlow<Confirmation?>(null)
        val confirmation = pending.asStateFlow()
    }
}
