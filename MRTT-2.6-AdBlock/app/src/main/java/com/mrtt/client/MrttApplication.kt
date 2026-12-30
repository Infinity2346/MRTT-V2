package com.mrtt.client

import android.app.Application

class MrttApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureTunnelChannel(this)
        DeployManager.init(this)
        AppShortcuts.refreshAsync(this)
        LookReceiver.schedule(this)
        // Процесс могли закрыть прямо во время передачи.
        NfcShare.enableTag(this, false)
    }
}
