package com.fuseos.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

class FuseUdpTransport(
    private val scope: CoroutineScope,
    private val getCrypto: () -> TransportCryptoState?,
    private val onOpenedFrame: (OpenedFrame, InetSocketAddress) -> Unit,
    private val onPathValidated: (InetSocketAddress) -> Unit
) {
    private var socket: DatagramSocket? = null
    private var rxJob: Job? = null
    @Volatile var boundPort: Int = 0
        private set
    @Volatile var activePeer: InetSocketAddress? = null
        private set

    private val pendingChallenges = ConcurrentHashMap<String, InetSocketAddress>()
    val fecReceiver = FecBlockReceiver { recoveredInner -> onRecoveredPayload?.invoke(recoveredInner) }
    var onRecoveredPayload: ((ByteArray) -> Unit)? = null

    fun start(preferredPort: Int = FuseProtocol.UDP_DATA_PORT) {
        stop()
        val sock = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort))
                sendBufferSize = 1024 * 1024
                receiveBufferSize = 1024 * 1024
            }
        }.getOrElse {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
                sendBufferSize = 1024 * 1024
                receiveBufferSize = 1024 * 1024
            }
        }
        socket = sock
        boundPort = sock.localPort

        rxJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            while (isActive && !sock.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                val ok = runCatching { sock.receive(pkt); true }.getOrDefault(false)
                if (!ok) continue
                val crypto = getCrypto() ?: continue
                val raw = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                val opened = crypto.open(raw) ?: continue
                val sender = InetSocketAddress(pkt.address, pkt.port)
                if (opened.lane == FuseProtocol.LANE_PATH) {
                    handlePathFrame(opened.payload, sender)
                } else {
                    if (activePeer == null) activePeer = sender
                    else if (sender != activePeer) sendPathChallenge(sender)
                    onOpenedFrame(opened, sender)
                }
            }
        }
    }

    private fun handlePathFrame(payload: ByteArray, sender: InetSocketAddress) {
        if (payload.size != 9) return
        val type = payload[0]
        val token = payload.copyOfRange(1, 9)
        if (type == 0x10.toByte()) {
            sendTo(sender, FuseProtocol.LANE_PATH, byteArrayOf(0x11) + token)
            if (activePeer == null) {
                activePeer = sender
                onPathValidated(sender)
            }
        } else if (type == 0x11.toByte()) {
            val key = token.joinToString("") { "%02x".format(it) }
            val candidate = pendingChallenges.remove(key) ?: return
            if (candidate == sender) {
                activePeer = sender
                onPathValidated(sender)
            }
        }
    }

    fun sendPathChallenge(candidate: InetSocketAddress) {
        val token = FuseCrypto.randBytes(8)
        pendingChallenges[token.joinToString("") { "%02x".format(it) }] = candidate
        sendTo(candidate, FuseProtocol.LANE_PATH, byteArrayOf(0x10) + token)
    }

    fun sendRaw(lane: Int, payload: ByteArray, dupCount: Int = 1): Boolean {
        val target = activePeer ?: return false
        var ok = false
        repeat(dupCount.coerceIn(1, 2)) { if (sendTo(target, lane, payload)) ok = true }
        return ok
    }

    fun sendTo(target: InetSocketAddress, lane: Int, payload: ByteArray): Boolean {
        val sock = socket ?: return false
        val crypto = getCrypto() ?: return false
        val sealed = crypto.seal(lane, payload)
        return runCatching {
            sock.send(DatagramPacket(sealed, sealed.size, target.address, target.port))
            true
        }.getOrDefault(false)
    }

    fun sendFecBlock(blockId: Long, lane: Int, items: List<ByteArray>, parityCount: Int): Int {
        if (items.isEmpty()) return 0
        val maxLen = items.maxOf { it.size + 2 }
        val padded = items.map { item ->
            ByteArray(maxLen).also { out ->
                out[0] = ((item.size ushr 8) and 0xFF).toByte()
                out[1] = (item.size and 0xFF).toByte()
                System.arraycopy(item, 0, out, 2, item.size)
            }
        }
        val encoded = FuseFec.encodeBlock(padded, parityCount)
        var sentBytes = 0
        encoded.forEachIndexed { idx, shard ->
            val origLen = if (idx < items.size) items[idx].size + 2 else 0
            val wire = FuseFec.packShard(blockId, items.size, parityCount, idx, origLen, shard)
            if (sendRaw(lane, wire)) sentBytes += wire.size
        }
        return sentBytes
    }

    fun resetPeer() {
        activePeer = null
        pendingChallenges.clear()
        fecReceiver.clear()
    }

    fun stop() {
        rxJob?.cancel(); rxJob = null
        runCatching { socket?.close() }; socket = null
        boundPort = 0
        resetPeer()
    }

    companion object {
        fun buildAckPayload(echoTxMs: Long, localRxMs: Int, bytesAcked: Int): ByteArray =
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putInt(echoTxMs.toInt()).putInt(localRxMs).putInt(bytesAcked).array()
    }
}
