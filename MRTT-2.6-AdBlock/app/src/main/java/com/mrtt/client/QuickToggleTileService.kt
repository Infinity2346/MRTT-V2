package com.mrtt.client

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class QuickToggleTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        runCatching {
            if (TunnelManager.running.value || TunnelManager.isConnecting.value) {
                TunnelControl.stop(applicationContext)
                updateTile(false)
                return
            }

            val appContext = applicationContext
            val needsVpnPermission = runCatching {
                VpnService.prepare(this@QuickToggleTileService) != null
            }.getOrDefault(true)

            TunnelManager.scope.launch {
                try {
                    val missing = withContext(Dispatchers.IO) { AppRouting.missingTunnelAppsError(appContext) }
                    val mode = if (missing == null && needsVpnPermission) {
                        SettingsStore(appContext).connectionMode.first()
                    } else {
                        null
                    }
                    withContext(Dispatchers.Main) {
                        if (TunnelManager.running.value || TunnelManager.isConnecting.value) return@withContext
                        if (missing != null) {
                            Toast.makeText(appContext, missing, Toast.LENGTH_LONG).show()
                            updateTile(false)
                        } else if (!needsVpnPermission || mode == SettingsStore.CONNECTION_MODE_SOCKS) {
                            TunnelControl.startFromSavedSettings(appContext)
                            updateTileConnecting()
                        } else {
                            Toast.makeText(
                                this@QuickToggleTileService,
                                "Разрешите MRTT создать VPN-подключение",
                                Toast.LENGTH_LONG,
                            ).show()
                            openVpnPermissionActivity()
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "QS tile start failed", e)
                }
            }
        }.onFailure { e ->
            Log.e(TAG, "QS tile onClick failed", e)
        }
    }

    /** В праздник у плитки другой рисунок. Цвет задаёт Android по состоянию. */
    private fun showIcon() {
        val look = LookStore.get(this)
        val art = (if (look.holidayWidget) look.holidayOn()?.art else null) ?: R.drawable.ic_tile_custom
        qsTile?.icon = Icon.createWithResource(this, art)
    }

    private fun updateTileState() {
        if (TunnelManager.isConnecting.value || TunnelManager.isReconnecting.value) {
            updateTileConnecting()
        } else {
            updateTile(TunnelManager.running.value)
        }
    }

    private fun updateTileConnecting() {
        val tile = qsTile ?: return
        showIcon()
        tile.state = Tile.STATE_UNAVAILABLE
        tile.label = "MRTT"
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = "Подключение…"
        }
        tile.updateTile()
    }

    private fun updateTile(running: Boolean) {
        val tile = qsTile ?: return
        showIcon()
        if (running) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "MRTT: Вкл"
            if (Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = "Активен"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "MRTT: Выкл"
            if (Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = "Отключен"
            }
        }
        tile.updateTile()
    }

    private fun openVpnPermissionActivity() {
        openActivity(Intent(this, VpnPermissionActivity::class.java), 101)
    }

    private fun openActivity(intent: Intent, requestCode: Int) {
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.onFailure { e ->
            Log.e(TAG, "Failed to open activity", e)
        }
    }

    companion object {
        private const val TAG = "QuickToggleTile"

        fun requestTileUpdate(context: Context) {
            if (Build.VERSION.SDK_INT >= 24) {
                try {
                    requestListeningState(
                        context,
                        ComponentName(context, QuickToggleTileService::class.java),
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "requestListeningState failed", e)
                }
            }
        }
    }
}
