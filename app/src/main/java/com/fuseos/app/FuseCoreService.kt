package com.fuseos.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.fuseos.app.FuseCrypto.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.util.ArrayDeque
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap

data class FuseTelemetry(
    val fps: Int = 0,
    val queuingDelayMs: Double = 0.0,
    val cwndKb: Int = 0,
    val lossPct: Double = 0.0,
    val fecParity: Int = 1,
    val fecRecovered: Long = 0L,
    val deltaSavedBytes: Long = 0L,
    val activePath: String = "Off",
    val ptaBlePaused: Boolean = false
)

data class FuseUiState(
    val serviceRunning: Boolean = false,
    val linkMode: String = "Off",
    val statusText: String = "Tap FuseOS in Control Center or Start below",
    val bleLive: Boolean = false,
    val wfdLive: Boolean = false,
    val pairedName: String = "",
    val pendingPairName: String = "",
    val pendingPairSas: String = "",
    val lastClip: String = "",
    val lastTransfer: String = "",
    val streaming: Boolean = false,
    val videoAspect: Float = 16f / 9f,
    val localCursorX: Float = -1f,
    val localCursorY: Float = -1f,
    val telemetry: FuseTelemetry = FuseTelemetry()
)

/** Global process-wide runtime handle shared by MainActivity and FuseTileService (headless!). */
object FuseRuntime {
    val _state = MutableStateFlow(FuseUiState())
    val state: StateFlow<FuseUiState> = _state.asStateFlow()
    @Volatile var serviceRef: FuseCoreService? = null
}

class FuseCoreService : Service() {
    companion object {
        const val CHANNEL_ID = "fuseos_pure_radio"
        const val NOTIF_ID = 7703
        const val ACTION_START = "com.fuseos.app.START_CORE"
        const val ACTION_STOP = "com.fuseos.app.STOP_CORE"

        fun start(context: Context) {
            val i = Intent(context, FuseCoreService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, i) }
        }

        fun stop(context: Context) {
            runCatching { context.startService(Intent(context, FuseCoreService::class.java).setAction(ACTION_STOP)) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { getSharedPreferences("fuseos_v3_prefs", Context.MODE_PRIVATE) }
    private val clipboard by lazy { getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    private val tmpDir by lazy { File(cacheDir, "fuseos_v3_tmp").apply { mkdirs() } }
    private val deviceName = Build.MODEL?.take(32) ?: "Android"

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var psk: ByteArray? = null
    private var pairedName = ""
    private var pairKp: KeyPair? = null
    private var pairPub = ""
    private var pairShared: ByteArray? = null
    private var pairRemotePub = ""
    private var pairRemoteName = ""
    private var localUserApproved = false
    private var remoteConfirmed = false

    private var sesKey: ByteArray? = null
    private var cid: ByteArray? = null
    private var bleCrypto: TransportCryptoState? = null
    private var udpCrypto: TransportCryptoState? = null
    @Volatile private var wfdActive = false
    @Volatile private var authenticated = false

    private var lastNormX = 0.5f
    private var lastNormY = 0.5f
    private val ledbat = FuseLedbat()
    private var fecBlockSeq = 0L
    private var lastFrameCount = 0

    private val qLock = Any()
    private val qReflex = ArrayDeque<ByteArray>()
    private val qCtrl = ArrayDeque<ByteArray>()
    private val qMedia = ArrayDeque<ByteArray>()
    private val qBulk = ArrayDeque<ByteArray>()
    private val qSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    private data class IncomingDeltaFile(
        val id: String, val name: String, val root: ByteArray,
        val leaves: List<ByteArray>, val offsets: LongArray, val lengths: IntArray,
        val received: BitSet, val file: File
    )
    private val incomingFiles = ConcurrentHashMap<String, IncomingDeltaFile>()

    private val videoDecoder = FuseVideoDecoder { enqueueCtrl(JSONObject().put("kind", "media:idr")) }
    private lateinit var bleServer: FuseBleServer
    private lateinit var wfdEngine: FuseWfdEngine
    private lateinit var udpTransport: FuseUdpTransport

    private var beaconJob: Job? = null
    private var schedulerJob: Job? = null
    private var telemetryJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        FuseRuntime.serviceRef = this
        psk = prefs.getString("psk", null)?.let { runCatching { FuseCrypto.b64uDec(it) }.getOrNull() }
        pairedName = prefs.getString("remote_name", "") ?: ""

        udpTransport = FuseUdpTransport(
            scope = scope,
            getCrypto = { udpCrypto },
            onOpenedFrame = { frame, sender -> handleUdpFrame(frame, sender) },
            onPathValidated = { addr -> onWfdPathLive(addr) }
        ).also {
            it.onRecoveredPayload = { inner ->
                if (inner.isNotEmpty()) handleLane(inner[0].toInt() and 0xFF, inner.copyOfRange(1, inner.size))
            }
        }
        wfdEngine = FuseWfdEngine(this, scope)
        bleServer = FuseBleServer(
            context = this,
            onMessage = { kind, body -> handleBleMessage(kind, body) },
            onConnectionState = { connected ->
                if (!connected) {
                    authenticated = false; bleCrypto = null
                    if (!wfdActive) {
                        val tag = psk?.let { FuseCrypto.bleEpochTag(it) } ?: FuseProtocol.UNPAIRED_TAG
                        bleServer.resumeAdvertising(tag)
                    }
                    FuseRuntime._state.update { it.copy(bleLive = false, linkMode = if (wfdActive) "5GHz WFD" else "Beacon", statusText = if (wfdActive) "WFD live (BLE asleep)" else "Advertising invisible BLE…") }
                } else {
                    FuseRuntime._state.update { it.copy(bleLive = true, linkMode = "BLE Whisper", statusText = "BLE connected · authenticating…") }
                }
            },
            onError = { err -> FuseRuntime._state.update { it.copy(statusText = err) } }
        )
        FuseRuntime._state.update { it.copy(pairedName = pairedName, serviceRunning = true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.edit().putBoolean("tile_active", false).apply()
            shutdownRadios()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        prefs.edit().putBoolean("tile_active", true).apply()
        startFgNotification("Pure BLE + concurrent 5 GHz WFD ready")
        acquireLocks()
        startRadios()
        return START_STICKY
    }

    private fun startFgNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "FuseOS Radio", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("FuseOS Pure Radio")
            .setContentText(text)
            .setOngoing(true).setSilent(true).build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fuseos:core").apply { acquire(4L * 3600L * 1000L) }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "fuseos:wfd_ll").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun startRadios() {
        val tag = psk?.let { FuseCrypto.bleEpochTag(it) } ?: FuseProtocol.UNPAIRED_TAG
        bleServer.start(tag)
        udpTransport.start(FuseProtocol.UDP_DATA_PORT)
        schedulerJob?.cancel(); schedulerJob = scope.launch { runScheduler() }
        telemetryJob?.cancel(); telemetryJob = scope.launch { runTelemetryLoop() }
        beaconJob?.cancel(); beaconJob = scope.launch {
            while (true) {
                delay(45_000L)
                val cur = psk ?: continue
                if (!authenticated && !wfdActive) bleServer.updateBeaconTag(FuseCrypto.bleEpochTag(cur))
            }
        }
        FuseRuntime._state.update {
            it.copy(
                serviceRunning = true,
                linkMode = if (psk != null) "Beacon" else "Pair Ready",
                statusText = if (psk != null) "Invisible BLE beacon active for $pairedName" else "Waiting invisibly for Windows PC…"
            )
        }
    }

    private fun onWfdPathLive(addr: InetSocketAddress) {
        wfdActive = true
        // RTL8821CE coexistence: stop BLE advertising to avoid single-antenna 2.4/5 GHz contention!
        bleServer.pauseAdvertisingForPta()
        startFgNotification("5 GHz Wi-Fi Direct UDP+FEC live (${addr.address.hostAddress})")
        FuseRuntime._state.update {
            it.copy(
                wfdLive = true,
                linkMode = "5GHz WFD",
                statusText = "Concurrent WFD live (normal Wi-Fi untouched!)",
                telemetry = it.telemetry.copy(activePath = "WFD ${addr.address.hostAddress}", ptaBlePaused = true)
            )
        }
    }

    private fun handleBleMessage(kind: Byte, body: ByteArray) {
        if (kind == FuseProtocol.BLE_KIND_HANDSHAKE) {
            val obj = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return
            handleHandshake(obj)
        } else if (kind == FuseProtocol.BLE_KIND_FRAME) {
            val opened = bleCrypto?.open(body) ?: return
            handleLane(opened.lane, opened.payload)
        }
    }

    private fun handleHandshake(obj: JSONObject) {
        when (obj.optString("kind")) {
            "pair:init" -> {
                val remPub = obj.optString("pub")
                val remName = obj.optString("name", "Windows PC")
                val (kp, myPub) = FuseCrypto.genP256()
                val shared = runCatching { FuseCrypto.ecdhSharedX32(kp.private, remPub) }.getOrNull() ?: return
                pairKp = kp; pairPub = myPub; pairShared = shared; pairRemotePub = remPub; pairRemoteName = remName
                localUserApproved = false; remoteConfirmed = false
                val sas = FuseCrypto.computeSas6Digit(myPub, remPub)
                FuseRuntime._state.update { it.copy(pendingPairName = remName, pendingPairSas = sas, statusText = "Confirm 6-digit code matches PC") }
                scope.launch {
                    val ack = JSONObject().put("kind", "pair:ack").put("pub", myPub).put("name", deviceName)
                    bleServer.sendPayload(FuseProtocol.BLE_KIND_HANDSHAKE, ack.toString().toByteArray(Charsets.UTF_8))
                }
            }
            "pair:confirm" -> {
                remoteConfirmed = true
                pairRemoteName = obj.optString("name", pairRemoteName)
                maybeFinalizePair()
            }
            "auth:init" -> {
                val curPsk = psk ?: return
                val wPub = obj.optString("pub")
                val wNonceB64 = obj.optString("nonce")
                val cidHex = obj.optString("cid")
                val wTag = runCatching { FuseCrypto.b64uDec(obj.optString("tag")) }.getOrNull() ?: return
                val exp = FuseCrypto.hmacSha256(curPsk, "ai|$wPub|$wNonceB64|$cidHex".toByteArray(Charsets.UTF_8))
                if (!FuseCrypto.constantTimeEq(exp, wTag)) return

                val wNonce = FuseCrypto.b64uDec(wNonceB64)
                val cidBytes = FuseCrypto.hexToBytes(cidHex)
                val (aKp, aPub) = FuseCrypto.genP256()
                val aNonce = FuseCrypto.randBytes(16)
                val aNonceB64 = FuseCrypto.b64uEnc(aNonce)
                val sharedX = runCatching { FuseCrypto.ecdhSharedX32(aKp.private, wPub) }.getOrNull() ?: return
                val sk = FuseCrypto.deriveSessionKey(sharedX, curPsk, wNonce, aNonce, cidBytes)

                sesKey = sk; cid = cidBytes
                bleCrypto = TransportCryptoState(sk, cidBytes, FuseProtocol.TRANSPORT_BLE)
                udpCrypto = TransportCryptoState(sk, cidBytes, FuseProtocol.TRANSPORT_UDP_WFD)
                authenticated = true

                val aTag = FuseCrypto.hmacSha256(curPsk, "aa|$aPub|$aNonceB64|$wNonceB64|$cidHex".toByteArray(Charsets.UTF_8))
                FuseRuntime._state.update { it.copy(bleLive = true, linkMode = "BLE Whisper", statusText = "Auto-fused with $pairedName (v3 Forward Secret)") }
                scope.launch {
                    val ack = JSONObject()
                        .put("kind", "auth:ack")
                        .put("pub", aPub)
                        .put("nonce", aNonceB64)
                        .put("udpPort", udpTransport.boundPort)
                        .put("tag", FuseCrypto.b64uEnc(aTag))
                    bleServer.sendPayload(FuseProtocol.BLE_KIND_HANDSHAKE, ack.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    fun approvePair() {
        localUserApproved = true
        FuseRuntime._state.update { it.copy(statusText = "Approved! Type 'yes' on PC to finish.") }
        scope.launch {
            val msg = JSONObject().put("kind", "pair:approved").put("name", deviceName)
            bleServer.sendPayload(FuseProtocol.BLE_KIND_HANDSHAKE, msg.toString().toByteArray(Charsets.UTF_8))
        }
        maybeFinalizePair()
    }

    private fun maybeFinalizePair() {
        if (!localUserApproved || !remoteConfirmed) return
        val shared = pairShared ?: return
        val derived = FuseCrypto.derivePsk(shared, pairPub, pairRemotePub)
        psk = derived; pairedName = pairRemoteName
        prefs.edit().putString("psk", FuseCrypto.b64uEnc(derived)).putString("remote_name", pairRemoteName).apply()
        pairShared = null; localUserApproved = false; remoteConfirmed = false
        bleServer.updateBeaconTag(FuseCrypto.bleEpochTag(derived))
        FuseRuntime._state.update { it.copy(pendingPairName = "", pendingPairSas = "", pairedName = pairedName, statusText = "Mutually paired with $pairedName!") }
    }

    fun unpair() {
        prefs.edit().remove("psk").remove("remote_name").apply()
        psk = null; pairedName = ""; authenticated = false; bleCrypto = null
        closeWfd()
        bleServer.resumeAdvertising(FuseProtocol.UNPAIRED_TAG)
        FuseRuntime._state.update { it.copy(pairedName = "", pendingPairName = "", pendingPairSas = "", linkMode = "Pair Ready", statusText = "Unpaired.") }
    }

    private fun handleUdpFrame(frame: OpenedFrame, sender: InetSocketAddress) {
        val localRxMs = FuseCrypto.monotonicMs32()
        if (frame.lane == FuseProtocol.LANE_ACK && frame.payload.size == 12) {
            val bb = ByteBuffer.wrap(frame.payload).order(ByteOrder.BIG_ENDIAN)
            val echoTxMs = bb.int; val remoteRxMs = bb.int; val ackedBytes = bb.int
            ledbat.onAck(ackedBytes, remoteRxMs, echoTxMs)
            ledbat.onRttSample((localRxMs - echoTxMs).coerceAtLeast(1).toDouble())
            return
        }
        if (frame.lane == FuseProtocol.LANE_MEDIA || frame.lane == FuseProtocol.LANE_BULK) {
            udpTransport.sendTo(sender, FuseProtocol.LANE_ACK, FuseUdpTransport.buildAckPayload(frame.txMs, localRxMs, frame.payload.size))
            udpTransport.fecReceiver.feed(frame.payload)
            return
        }
        handleLane(frame.lane, frame.payload)
    }

    private fun handleLane(lane: Int, payload: ByteArray) {
        when (lane) {
            FuseProtocol.LANE_CTRL -> runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()?.let { handleCtrl(it) }
            FuseProtocol.LANE_MEDIA -> videoDecoder.feedLane2Packet(payload)
            FuseProtocol.LANE_BULK -> handleBulkChunk(payload)
        }
    }

    private fun handleCtrl(obj: JSONObject) {
        when (obj.optString("kind")) {
            "clip" -> {
                val text = obj.optString("text", "")
                if (text.isNotEmpty()) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("FuseOS", text))
                    FuseRuntime._state.update { it.copy(lastClip = text) }
                }
            }
            "wfd:req" -> {
                val freq = obj.optInt("freqMhz", 5180).takeIf { it in FuseProtocol.NON_DFS_5GHZ_FREQS } ?: 5180
                val cidHex = cid?.toHex().orEmpty()
                FuseRuntime._state.update { it.copy(statusText = "Raising concurrent non-DFS 5 GHz WFD ($freq MHz)…") }
                wfdEngine.startGroupOwner(
                    preferredFreqMhz = freq,
                    cidHex = cidHex,
                    onReady = { grp ->
                        enqueueCtrl(
                            JSONObject()
                                .put("kind", "wfd:ready")
                                .put("name", grp.ssid)
                                .put("mac", grp.ownerMac)
                                .put("ip", grp.ownerIp)
                                .put("pass", grp.passphrase)
                                .put("freqMhz", grp.freqMhz)
                                .put("udpPort", udpTransport.boundPort)
                        )
                    },
                    onError = { err -> FuseRuntime._state.update { it.copy(statusText = err) } }
                )
            }
            "wfd:connect_to_win" -> {
                val ssid = obj.optString("ssid")
                val pass = obj.optString("pass")
                val winUdp = obj.optInt("udpPort", FuseProtocol.UDP_DATA_PORT)
                FuseRuntime._state.update { it.copy(statusText = "Joining Windows WFD virtual adapter…") }
                wfdEngine.connectToWindowsGo(
                    ssid, pass,
                    onConnected = { goIp ->
                        udpTransport.sendPathChallenge(InetSocketAddress(goIp, winUdp))
                    },
                    onError = { err -> FuseRuntime._state.update { it.copy(statusText = err) } }
                )
            }
            "wfd:stop" -> closeWfd()
            "file:manifest" -> handleFileManifest(obj)
            "file:verified" -> {
                val ok = obj.optBoolean("verified")
                FuseRuntime._state.update { it.copy(lastTransfer = if (ok) "Merkle verified & delivered ✓" else "Leaf mismatch") }
            }
        }
    }

    private fun handleFileManifest(obj: JSONObject) {
        val id = obj.optString("id")
        val name = FuseProtocol.sanitizeName(obj.optString("name", "file.bin"))
        val rootHex = obj.optString("root")
        val root = FuseCrypto.hexToBytes(rootHex)
        val leavesArr = obj.getJSONArray("leaves")
        val offsetsArr = obj.getJSONArray("offsets")
        val lengthsArr = obj.getJSONArray("lengths")
        val n = leavesArr.length()
        val leaves = List(n) { FuseCrypto.hexToBytes(leavesArr.getString(it)) }
        val offsets = LongArray(n) { offsetsArr.getLong(it) }
        val lengths = IntArray(n) { lengthsArr.getInt(it) }

        val partFile = File(tmpDir, "${rootHex.take(24)}.part")
        val bitFile = File(tmpDir, "${rootHex.take(24)}.bits")
        val received = if (bitFile.exists()) BitSet.valueOf(bitFile.readBytes()) else BitSet(n)
        val missing = JSONArray()
        var savedBytes = 0L
        for (i in 0 until n) if (received.get(i)) savedBytes += lengths[i] else missing.put(i)
        incomingFiles[id] = IncomingDeltaFile(id, name, root, leaves, offsets, lengths, received, partFile)
        FuseRuntime._state.update {
            it.copy(
                lastTransfer = "FastCDC delta: ${missing.length()}/$n missing",
                telemetry = it.telemetry.copy(deltaSavedBytes = it.telemetry.deltaSavedBytes + savedBytes)
            )
        }
        enqueueCtrl(JSONObject().put("kind", "file:need").put("id", id).put("indices", missing))
    }

    private fun handleBulkChunk(p: ByteArray) {
        if (p.size < 6) return
        val idLen = p[0].toInt() and 0xFF
        if (p.size < 1 + idLen + 4) return
        val id = String(p, 1, idLen, Charsets.UTF_8)
        val idx = ByteBuffer.wrap(p, 1 + idLen, 4).order(ByteOrder.BIG_ENDIAN).int
        val data = p.copyOfRange(1 + idLen + 4, p.size)
        val rec = incomingFiles[id] ?: return
        if (idx !in rec.leaves.indices) return
        if (!FuseCrypto.constantTimeEq(FuseMerkle.hashLeaf(data), rec.leaves[idx])) {
            enqueueCtrl(JSONObject().put("kind", "file:nack").put("id", id).put("idx", idx))
            return
        }
        runCatching {
            RandomAccessFile(rec.file, "rw").use { it.seek(rec.offsets[idx]); it.write(data) }
            synchronized(rec.received) {
                rec.received.set(idx)
                val key = rec.root.toHex().take(24)
                File(tmpDir, "$key.bits").writeBytes(rec.received.toByteArray())
                if (rec.received.cardinality() >= rec.leaves.size) {
                    incomingFiles.remove(id)
                    scope.launch {
                        val exported = exportAtomically(rec)
                        File(tmpDir, "$key.bits").delete()
                        enqueueCtrl(JSONObject().put("kind", "file:verified").put("id", id).put("verified", exported))
                        FuseRuntime._state.update { it.copy(lastTransfer = if (exported) "Saved ${rec.name} (Merkle ✓)" else "Export failed") }
                    }
                }
            }
        }
    }

    private fun exportAtomically(rec: IncomingDeltaFile): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, rec.name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/FuseOS")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
            contentResolver.openOutputStream(uri)?.use { out -> FileInputStream(rec.file).use { it.copyTo(out) } }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "FuseOS").apply { mkdirs() }
            rec.file.copyTo(File(dir, rec.name), overwrite = true)
        }
        true
    } catch (_: Exception) { false } finally { rec.file.delete() }

    private fun closeWfd() {
        wfdActive = false
        udpTransport.resetPeer()
        wfdEngine.teardown()
        val tag = psk?.let { FuseCrypto.bleEpochTag(it) } ?: FuseProtocol.UNPAIRED_TAG
        if (!authenticated) bleServer.resumeAdvertising(tag)
        FuseRuntime._state.update {
            it.copy(
                wfdLive = false, streaming = false,
                linkMode = if (it.bleLive) "BLE Whisper" else "Beacon",
                telemetry = it.telemetry.copy(activePath = if (it.bleLive) "BLE" else "Off", ptaBlePaused = false)
            )
        }
    }

    private fun enqueue(lane: Int, bytes: ByteArray) {
        synchronized(qLock) {
            when (lane) {
                FuseProtocol.LANE_REFLEX -> qReflex.addLast(bytes)
                FuseProtocol.LANE_CTRL -> qCtrl.addLast(bytes)
                FuseProtocol.LANE_MEDIA -> qMedia.addLast(bytes)
                else -> qBulk.addLast(bytes)
            }
        }
        qSignal.trySend(Unit)
    }

    private fun enqueueCtrl(obj: JSONObject) = enqueue(FuseProtocol.LANE_CTRL, obj.toString().toByteArray(Charsets.UTF_8))

    private suspend fun runScheduler() {
        while (true) {
            val next: Pair<Int, ByteArray>? = synchronized(qLock) {
                when {
                    qReflex.isNotEmpty() -> FuseProtocol.LANE_REFLEX to qReflex.removeFirst()
                    qCtrl.isNotEmpty() -> FuseProtocol.LANE_CTRL to qCtrl.removeFirst()
                    qMedia.isNotEmpty() -> FuseProtocol.LANE_MEDIA to qMedia.removeFirst()
                    qBulk.isNotEmpty() -> FuseProtocol.LANE_BULK to qBulk.removeFirst()
                    else -> null
                }
            }
            if (next == null) { qSignal.receive(); continue }
            if (!authenticated && !wfdActive) continue
            val (lane, plain) = next
            if (wfdActive) {
                when (lane) {
                    FuseProtocol.LANE_REFLEX -> udpTransport.sendRaw(lane, plain, dupCount = 2)
                    FuseProtocol.LANE_BULK -> {
                        if (!ledbat.canSend(plain.size)) { delay(2); enqueue(lane, plain); continue }
                        val inner = byteArrayOf(lane.toByte()) + plain
                        val parts = inner.toList().chunked(FuseProtocol.UDP_MTU_PAYLOAD - 16).map { it.toByteArray() }
                        val sent = udpTransport.sendFecBlock(++fecBlockSeq, lane, parts, ledbat.recommendedParity(parts.size))
                        ledbat.onSend(sent)
                    }
                    else -> udpTransport.sendRaw(lane, plain)
                }
            } else {
                bleCrypto?.seal(lane, plain)?.let { bleServer.sendPayload(FuseProtocol.BLE_KIND_FRAME, it) }
            }
        }
    }

    private suspend fun runTelemetryLoop() {
        while (true) {
            delay(1000L)
            val now = videoDecoder.decodedFrames.get()
            val fps = now - lastFrameCount; lastFrameCount = now
            val w = videoDecoder.videoWidth; val h = videoDecoder.videoHeight
            FuseRuntime._state.update {
                it.copy(
                    videoAspect = if (h > 0) w.toFloat() / h.toFloat() else 16f / 9f,
                    telemetry = it.telemetry.copy(
                        fps = fps,
                        queuingDelayMs = ledbat.lastQueuingDelayMs,
                        cwndKb = ledbat.currentCwndBytes() / 1024,
                        lossPct = ledbat.lossEwma * 100.0,
                        fecParity = ledbat.recommendedParity(16),
                        fecRecovered = udpTransport.fecReceiver.totalShardsRecovered
                    )
                )
            }
        }
    }

    fun attachVideoSurface(surface: Surface) = videoDecoder.attachSurface(surface)
    fun detachVideoSurface() = videoDecoder.detachSurface()

    fun sendPointerMove(nx: Float, ny: Float, pressure: Float = 0f, tiltX: Float = 0f, tiltY: Float = 0f) {
        val x = nx.coerceIn(0f, 1f).also { lastNormX = it }
        val y = ny.coerceIn(0f, 1f).also { lastNormY = it }
        FuseRuntime._state.update { it.copy(localCursorX = x, localCursorY = y) }
        val pkt = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
            .put(0x01).putShort((x * 65535).toInt().toShort()).putShort((y * 65535).toInt().toShort())
            .putShort((pressure.coerceIn(0f, 1f) * 65535).toInt().toShort())
            .put(tiltX.toInt().coerceIn(-90, 90).toByte()).put(tiltY.toInt().coerceIn(-90, 90).toByte()).array()
        enqueue(FuseProtocol.LANE_REFLEX, pkt)
    }

    fun sendPointerBtn(btn: Int, down: Boolean, nx: Float = lastNormX, ny: Float = lastNormY) {
        val x = nx.coerceIn(0f, 1f).also { lastNormX = it }
        val y = ny.coerceIn(0f, 1f).also { lastNormY = it }
        val pkt = ByteBuffer.allocate(7).order(ByteOrder.BIG_ENDIAN)
            .put(0x02).put(btn.toByte()).put(if (down) 1.toByte() else 0.toByte())
            .putShort((x * 65535).toInt().toShort()).putShort((y * 65535).toInt().toShort()).array()
        enqueue(FuseProtocol.LANE_REFLEX, pkt)
    }

    fun sendClipboardText(text: String) {
        val clean = text.trim(); if (clean.isEmpty()) return
        enqueueCtrl(JSONObject().put("kind", "clip").put("text", clean))
        FuseRuntime._state.update { it.copy(lastClip = clean) }
    }

    fun toggleScreenStream() {
        val want = !FuseRuntime.state.value.streaming
        enqueueCtrl(JSONObject().put("kind", if (want) "screen:start" else "screen:stop"))
        FuseRuntime._state.update { it.copy(streaming = want) }
    }

    fun releaseWfd() {
        enqueueCtrl(JSONObject().put("kind", "wfd:stop"))
        closeWfd()
    }

    fun sendFileDelta(uri: Uri) {
        scope.launch {
            var name = "file.bin"
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) name = c.getString(ni) ?: name
                }
            }
            val clean = FuseProtocol.sanitizeName(name)
            val id = FuseCrypto.randBytes(6).toHex()
            val idBytes = id.toByteArray(Charsets.US_ASCII)
            val leaves = ArrayList<ByteArray>()
            val offsets = JSONArray()
            val lengths = JSONArray()
            val chunks = ArrayList<ByteArray>()
            val root = contentResolver.openInputStream(uri)?.use { ins ->
                FuseFastCdc.chunkStream(ins) { meta, bytes ->
                    leaves.add(meta.leafHash); offsets.put(meta.offset); lengths.put(meta.length); chunks.add(bytes)
                }
            } ?: return@launch
            enqueueCtrl(
                JSONObject().put("kind", "file:manifest").put("id", id).put("name", clean)
                    .put("root", root.toHex()).put("leaves", JSONArray(leaves.map { it.toHex() }))
                    .put("offsets", offsets).put("lengths", lengths)
            )
            FuseRuntime._state.update { it.copy(lastTransfer = "FastCDC beaming ${chunks.size} chunks…") }
            chunks.forEachIndexed { idx, bytes ->
                while (synchronized(qLock) { qBulk.size > 128 }) delay(4)
                val pkt = ByteBuffer.allocate(1 + idBytes.size + 4 + bytes.size).order(ByteOrder.BIG_ENDIAN)
                    .put(idBytes.size.toByte()).put(idBytes).putInt(idx).put(bytes).array()
                enqueue(FuseProtocol.LANE_BULK, pkt)
            }
        }
    }

    private fun shutdownRadios() {
        beaconJob?.cancel(); schedulerJob?.cancel(); telemetryJob?.cancel()
        closeWfd()
        videoDecoder.dispose()
        udpTransport.stop()
        bleServer.stop()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null; wifiLock = null
        FuseRuntime._state.update { it.copy(serviceRunning = false, bleLive = false, wfdLive = false, linkMode = "Off", statusText = "Stopped") }
    }

    override fun onDestroy() {
        shutdownRadios()
        scope.cancel()
        if (FuseRuntime.serviceRef === this) FuseRuntime.serviceRef = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
