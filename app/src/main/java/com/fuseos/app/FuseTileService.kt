package com.fuseos.app

import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class FuseTileService : TileService() {
    private val prefs by lazy { getSharedPreferences("fuseos_v3_prefs", Context.MODE_PRIVATE) }

    override fun onStartListening() {
        super.onStartListening()
        refreshTile(prefs.getBoolean("tile_active", false))
    }

    override fun onClick() {
        super.onClick()
        val next = !prefs.getBoolean("tile_active", false)
        if (next) {
            val btOn = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
            val wifiOn = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
            if (!btOn || !wifiOn) {
                openPanel(if (!btOn) Settings.ACTION_BLUETOOTH_SETTINGS else Settings.Panel.ACTION_WIFI)
                refreshTile(false)
                return
            }
            FuseCoreService.start(applicationContext)
            refreshTile(true)
        } else {
            FuseCoreService.stop(applicationContext)
            refreshTile(false)
        }
    }

    private fun refreshTile(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "FuseOS"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "BLE + WFD Ready" else "Off"
        }
        tile.updateTile()
    }

    private fun openPanel(action: String) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
