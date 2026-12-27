package com.fuseos.app

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object FuseProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("f05e0001-0000-1000-8000-00805f9b34fb")
    val CHAR_RX_UUID: UUID = UUID.fromString("f05e0002-0000-1000-8000-00805f9b34fb")
    val CHAR_TX_UUID: UUID = UUID.fromString("f05e0003-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val MANUF_ID = 0xFFFF
    val UNPAIRED_TAG = "FUSE0003".toByteArray(Charsets.US_ASCII)

    const val LANE_REFLEX = 0
    const val LANE_CTRL = 1
    const val LANE_MEDIA = 2
    const val LANE_BULK = 3
    const val LANE_PATH = 4
    const val LANE_ACK = 5

    const val TRANSPORT_BLE = 0
    const val TRANSPORT_UDP_WFD = 2

    const val BLE_KIND_HANDSHAKE: Byte = 0x01
    const val BLE_KIND_FRAME: Byte = 0x02

    const val HEADER_LEN = 22
    const val DIR_WIN_TO_AND = 0L
    const val DIR_AND_TO_WIN = Long.MIN_VALUE
    const val SEQ_MASK = Long.MAX_VALUE

    const val UDP_DATA_PORT = 45557
    const val UDP_MTU_PAYLOAD = 1140

    val NON_DFS_5GHZ_FREQS = listOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805)

    fun sanitizeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().take(160).ifEmpty { "file.bin" }
}

data class OpenedFrame(val lane: Int, val transportId: Int, val txMs: Long, val payload: ByteArray)

object FuseCrypto {
    private val rng = SecureRandom()
    private val b64Enc = Base64.getUrlEncoder().withoutPadding()
    private val gcm = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    private val p256Params: ECParameterSpec by lazy {
        val p = AlgorithmParameters.getInstance("EC")
        p.init(ECGenParameterSpec("secp256r1"))
        p.getParameterSpec(ECParameterSpec::class.java)
    }

    fun randBytes(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }
    fun b64uEnc(b: ByteArray): String = b64Enc.encodeToString(b)

    fun b64uDec(s: String): ByteArray {
        val norm = s.trim().replace('-', '+').replace('_', '/')
        val pad = when (norm.length % 4) {
            2 -> "$norm=="
            3 -> "$norm="
            else -> norm
        }
        return Base64.getDecoder().decode(pad)
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) {
        hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(msg)
    }

    fun hkdfSha256_32(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray {
        val s = if (salt.isEmpty()) ByteArray(32) else salt
        return hmacSha256(hmacSha256(s, ikm), info + byteArrayOf(0x01))
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { System.arraycopy(raw, 0, it, 32 - raw.size, raw.size) }
        }
    }

    fun genP256(): Pair<KeyPair, String> {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = kpg.generateKeyPair()
        val ecPub = kp.public as ECPublicKey
        val raw = ByteArray(65).also {
            it[0] = 0x04
            System.arraycopy(fixed32(ecPub.w.affineX), 0, it, 1, 32)
            System.arraycopy(fixed32(ecPub.w.affineY), 0, it, 33, 32)
        }
        return kp to b64uEnc(raw)
    }

    fun ecdhSharedX32(priv: PrivateKey, peerPubB64u: String): ByteArray {
        val raw = b64uDec(peerPubB64u)
        require(raw.size == 65 && raw[0] == 0x04.toByte()) { "Invalid P-256 point" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    fun derivePsk(sharedX: ByteArray, pubA: String, pubB: String): ByteArray {
        val (first, second) = listOf(pubA, pubB).sorted()
        return hkdfSha256_32(ByteArray(0), sharedX, "fuse-psk-v3|$first|$second".toByteArray(Charsets.UTF_8))
    }

    fun computeSas6Digit(pubA: String, pubB: String): String {
        val (first, second) = listOf(pubA, pubB).sorted()
        val d = MessageDigest.getInstance("SHA-256").digest("fuse-sas-v3|$first|$second".toByteArray(Charsets.UTF_8))
        val v = ByteBuffer.wrap(d, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        return ((v % 900_000L) + 100_000L).toString()
    }

    fun deriveSessionKey(sharedX: ByteArray, psk: ByteArray, nonceW: ByteArray, nonceA: ByteArray, cid: ByteArray): ByteArray =
        hkdfSha256_32(nonceW + nonceA, sharedX + psk, "fuse-ses-v3|".toByteArray(Charsets.UTF_8) + cid)

    fun bleEpochTag(psk: ByteArray, epochOffset: Long = 0L): ByteArray {
        val epoch = (System.currentTimeMillis() / 60_000L) + epochOffset
        return hmacSha256(psk, "fuse-ble-v3|$epoch".toByteArray(Charsets.UTF_8)).copyOf(8)
    }

    fun constantTimeEq(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun makeNonce(transportId: Int, dirCounter: Long): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .put(0).put(0).put(0).put(transportId.toByte()).putLong(dirCounter).array()

    fun gcmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray): ByteArray {
        val c = gcm.get()!!
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(plain)
    }

    fun gcmDecrypt(key: ByteArray, nonce: ByteArray, ct: ByteArray, aad: ByteArray): ByteArray {
        val c = gcm.get()!!
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(ct)
    }

    fun monotonicMs32(): Int = (System.nanoTime() / 1_000_000L).toInt()
}

class ReplayWindow256 {
    private var highest = 0L
    private val words = LongArray(4)

    fun check(seq: Long): Boolean {
        if (seq <= 0L) return false
        val diff = seq - highest
        if (diff > 0L) return true
        val off = (-diff).toInt()
        if (off >= 256) return false
        return ((words[off / 64] ushr (off % 64)) and 1L) == 0L
    }

    fun mark(seq: Long) {
        val diff = seq - highest
        if (diff > 0L) {
            if (diff >= 256L) {
                words.fill(0L)
            } else {
                val shift = diff.toInt()
                val whole = shift / 64
                val rem = shift % 64
                for (i in 3 downTo 0) {
                    val src = i - whole
                    var v = if (src >= 0) words[src] shl rem else 0L
                    if (rem > 0 && src - 1 >= 0) v = v or (words[src - 1] ushr (64 - rem))
                    words[i] = v
                }
            }
            words[0] = words[0] or 1L
            highest = seq
        } else {
            val off = (-diff).toInt()
            if (off in 0 until 256) words[off / 64] = words[off / 64] or (1L shl (off % 64))
        }
    }
}

class TransportCryptoState(
    private val key: ByteArray,
    private val cid: ByteArray,
    private val transportId: Int,
    private val txDirBit: Long = FuseProtocol.DIR_AND_TO_WIN,
    private val expectedRxDirBit: Long = FuseProtocol.DIR_WIN_TO_AND
) {
    private var txSeq = 0L
    private val rxWindow = ReplayWindow256()

    @Synchronized
    fun seal(lane: Int, plain: ByteArray, txMs: Int = FuseCrypto.monotonicMs32()): ByteArray {
        txSeq += 1L
        val dirCounter = txDirBit or (txSeq and FuseProtocol.SEQ_MASK)
        val header = ByteBuffer.allocate(FuseProtocol.HEADER_LEN).order(ByteOrder.BIG_ENDIAN)
            .put(lane.toByte())
            .put(transportId.toByte())
            .put(cid)
            .putLong(dirCounter)
            .putInt(txMs)
            .array()
        val ct = FuseCrypto.gcmEncrypt(key, FuseCrypto.makeNonce(transportId, dirCounter), plain, header)
        return header + ct
    }

    @Synchronized
    fun open(frame: ByteArray): OpenedFrame? {
        if (frame.size < FuseProtocol.HEADER_LEN + 16) return null
        val header = frame.copyOfRange(0, FuseProtocol.HEADER_LEN)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val lane = bb.get().toInt() and 0xFF
        val tid = bb.get().toInt() and 0xFF
        val fCid = ByteArray(8).also { bb.get(it) }
        val dirCounter = bb.long
        val txMs = bb.int.toLong() and 0xFFFFFFFFL
        if (tid != transportId || !fCid.contentEquals(cid)) return null
        if ((dirCounter and Long.MIN_VALUE) != expectedRxDirBit) return null
        val seq = dirCounter and FuseProtocol.SEQ_MASK
        if (!rxWindow.check(seq)) return null
        val plain = runCatching {
            FuseCrypto.gcmDecrypt(
                key,
                FuseCrypto.makeNonce(tid, dirCounter),
                frame.copyOfRange(FuseProtocol.HEADER_LEN, frame.size),
                header
            )
        }.getOrNull() ?: return null
        rxWindow.mark(seq)
        return OpenedFrame(lane, tid, txMs, plain)
    }
}

object BleChunker {
    fun split(payload: ByteArray, maxData: Int): List<ByteArray> {
        val step = maxData.coerceIn(18, 240)
        if (payload.isEmpty()) return listOf(byteArrayOf(0x03, 0x00))
        val total = (payload.size + step - 1) / step
        return List(total) { i ->
            var flags = 0
            if (i == 0) flags = flags or 0x01
            if (i == total - 1) flags = flags or 0x02
            val part = payload.copyOfRange(i * step, minOf(payload.size, (i + 1) * step))
            byteArrayOf(flags.toByte(), (i and 0xFF).toByte()) + part
        }
    }
}

class BleReassembler {
    private var buf = ByteArrayOutputStream()
    private var active = false
    private var expectedSeq = 0

    @Synchronized
    fun feed(pkt: ByteArray): ByteArray? {
        if (pkt.size < 2) return null
        val flags = pkt[0].toInt() and 0xFF
        val seq = pkt[1].toInt() and 0xFF
        if ((flags and 0x01) != 0) {
            buf = ByteArrayOutputStream()
            buf.write(pkt, 2, pkt.size - 2)
            active = true
            expectedSeq = (seq + 1) and 0xFF
        } else if (active && seq == expectedSeq) {
            buf.write(pkt, 2, pkt.size - 2)
            expectedSeq = (seq + 1) and 0xFF
        } else {
            buf.reset()
            active = false
            return null
        }
        if ((flags and 0x02) != 0) {
            val out = buf.toByteArray()
            buf.reset()
            active = false
            return out
        }
        return null
    }
}
