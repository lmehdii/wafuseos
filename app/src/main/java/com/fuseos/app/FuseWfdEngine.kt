package com.fuseos.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class WfdGroupReady(
    val ssid: String,
    val passphrase: String,
    val ownerIp: String,
    val ownerMac: String,
    val freqMhz: Int
)

/**
 * Pure Peer-to-Peer Wi-Fi Direct engine (zero normal router dependency, zero visible Hotspot toggle).
 *  - Forces non-DFS 5 GHz (matching Windows active channel for SCC when available -> RTL8821CE optimal!).
 *  - Registers DNS-SD _fuseos._udp service record so Windows WinRT WiFiDirect finds it reliably.
 *  - Supports reverse connect (joining Windows Autonomous WFD GO) if OEM driver prefers PC-as-GO.
 */
@SuppressLint("MissingPermission")
class FuseWfdEngine(
    context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var activeService: WifiP2pDnsSdServiceInfo? = null

    private fun ensureChannel(): WifiP2pManager.Channel? {
        val m = mgr ?: return null
        return channel ?: m.initialize(appContext, Looper.getMainLooper(), null).also { channel = it }
    }

    /** Creates a concurrent hidden non-DFS 5 GHz Wi-Fi Direct Group Owner on p2p0. */
    fun startGroupOwner(
        preferredFreqMhz: Int?,
        cidHex: String,
        onReady: (WfdGroupReady) -> Unit,
        onError: (String) -> Unit
    ) {
        val m = mgr ?: run { onError("Wi-Fi Direct unsupported."); return }
        val ch = ensureChannel() ?: run { onError("Wi-Fi Direct init failed."); return }
        val targetFreq = when {
            preferredFreqMhz != null && preferredFreqMhz in FuseProtocol.NON_DFS_5GHZ_FREQS -> preferredFreqMhz
            else -> 5180 // Non-DFS Ch 36 — avoids 2.4 GHz BT collision on RTL8821CE!
        }

        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                scope.launch(Dispatchers.Main) {
                    delay(180)
                    registerDnsSd(m, ch, cidHex)
                    createWithFallback(m, ch, targetFreq, step = 0, onReady, onError)
                }
            }
            override fun onFailure(reason: Int) {
                registerDnsSd(m, ch, cidHex)
                createWithFallback(m, ch, targetFreq, step = 0, onReady, onError)
            }
        })
    }

    private fun registerDnsSd(m: WifiP2pManager, ch: WifiP2pManager.Channel, cidHex: String) {
        activeService?.let { runCatching { m.removeLocalService(ch, it, null) } }
        val info = WifiP2pDnsSdServiceInfo.newInstance(
            "fuseos",
            "_fuseos._udp",
            mapOf("c" to cidHex.take(8))
        )
        activeService = info
        runCatching { m.addLocalService(ch, info, null) }
    }

    private fun createWithFallback(
        m: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        targetFreq: Int,
        step: Int,
        onReady: (WfdGroupReady) -> Unit,
        onError: (String) -> Unit
    ) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                pollGroup(m, ch, attempts = 10, usedFreq = targetFreq, onReady, onError)
            }
            override fun onFailure(reason: Int) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && step < 2) {
                    createWithFallback(m, ch, targetFreq, step + 1, onReady, onError)
                } else {
                    onError("Wi-Fi Direct GO failed (code $reason).")
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val suffix = FuseCrypto.randBytes(2).joinToString("") { "%02X".format(it) }
            val pass = FuseCrypto.b64uEnc(FuseCrypto.randBytes(12))
            val builder = WifiP2pConfig.Builder()
                .setNetworkName("DIRECT-FS-$suffix")
                .setPassphrase(pass)
            when (step) {
                0 -> builder.setGroupOperatingFrequency(targetFreq) // Ideal: SCC non-DFS 5 GHz
                1 -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                else -> builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
            }
            m.createGroup(ch, builder.build(), listener)
        } else {
            m.createGroup(ch, listener)
        }
    }

    private fun pollGroup(
        m: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        attempts: Int,
        usedFreq: Int,
        onReady: (WfdGroupReady) -> Unit,
        onError: (String) -> Unit
    ) {
        m.requestGroupInfo(ch) { group ->
            if (group != null && !group.networkName.isNullOrBlank() && !group.passphrase.isNullOrBlank()) {
                m.requestConnectionInfo(ch) { info ->
                    val ip = info?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                    val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) group.frequency else usedFreq
                    val mac = group.owner?.deviceAddress.orEmpty()
                    onReady(WfdGroupReady(group.networkName, group.passphrase, ip, mac, freq))
                }
            } else if (attempts > 0) {
                scope.launch(Dispatchers.Main) {
                    delay(180)
                    pollGroup(m, ch, attempts - 1, usedFreq, onReady, onError)
                }
            } else {
                onError("Timed out reading WFD group info.")
            }
        }
    }

    /** Reverse fallback: joins Windows' Autonomous Wi-Fi Direct GO (no primary Wi-Fi change on PC!). */
    fun connectToWindowsGo(
        ssid: String,
        passphrase: String,
        onConnected: (goIp: String) -> Unit,
        onError: (String) -> Unit
    ) {
        val m = mgr ?: run { onError("Wi-Fi Direct unsupported."); return }
        val ch = ensureChannel() ?: run { onError("Wi-Fi Direct init failed."); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cfg = WifiP2pConfig.Builder()
                .setNetworkName(ssid)
                .setPassphrase(passphrase)
                .enablePersistentMode(false)
                .build()
            m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    pollClientConnection(m, ch, attempts = 16, onConnected, onError)
                }
                override fun onFailure(reason: Int) = onError("WFD join failed (code $reason).")
            })
        } else {
            val cfg = WifiP2pConfig().apply { wps.setup = WpsInfo.PBC }
            m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = pollClientConnection(m, ch, 16, onConnected, onError)
                override fun onFailure(reason: Int) = onError("WFD join failed (code $reason).")
            })
        }
    }

    private fun pollClientConnection(
        m: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        attempts: Int,
        onConnected: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        m.requestConnectionInfo(ch) { info ->
            val goIp = info?.groupOwnerAddress?.hostAddress
            if (info?.groupFormed == true && !goIp.isNullOrBlank()) {
                onConnected(goIp)
            } else if (attempts > 0) {
                scope.launch(Dispatchers.Main) {
                    delay(250)
                    pollClientConnection(m, ch, attempts - 1, onConnected, onError)
                }
            } else {
                onError("Timed out joining Windows WFD GO.")
            }
        }
    }

    fun teardown() {
        val m = mgr ?: return
        val ch = channel ?: return
        activeService?.let { runCatching { m.removeLocalService(ch, it, null) } }
        activeService = null
        runCatching { m.removeGroup(ch, null) }
    }
}
