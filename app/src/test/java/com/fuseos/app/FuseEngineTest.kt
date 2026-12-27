package com.fuseos.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class FuseEngineTest {

    @Test
    fun cauchyMdsRecoversArbitraryBurstAndScatteredErasures() {
        val k = 16; val r = 4
        val rng = Random(42L)
        val data = List(k) { ByteArray(1024).also { rng.nextBytes(it) } }
        val encoded = FuseFec.encodeBlock(data, r)

        val rxBurst = arrayOfNulls<ByteArray>(k + r)
        encoded.forEachIndexed { i, b -> if (i !in 3..6) rxBurst[i] = b }
        val recBurst = FuseFec.decodeBlock(rxBurst, k, r)!!
        for (i in 0 until k) assertArrayEquals(data[i], recBurst[i])

        val rxScat = arrayOfNulls<ByteArray>(k + r)
        encoded.forEachIndexed { i, b -> if (i !in setOf(0, 7, 15, 17)) rxScat[i] = b }
        val recScat = FuseFec.decodeBlock(rxScat, k, r)!!
        for (i in 0 until k) assertArrayEquals(data[i], recScat[i])

        val rxTooMany = arrayOfNulls<ByteArray>(k + r)
        encoded.forEachIndexed { i, b -> if (i >= 5) rxTooMany[i] = b }
        assertNull(FuseFec.decodeBlock(rxTooMany, k, r))
    }

    @Test
    fun fastCdcResyncsAfterInsertion() {
        val rng = Random(99L)
        val a = ByteArray(1024 * 1024).also { rng.nextBytes(it) }
        val ins = ByteArray(13).also { rng.nextBytes(it) }
        val b = ByteArray(a.size + ins.size)
        System.arraycopy(a, 0, b, 0, 100)
        System.arraycopy(ins, 0, b, 100, ins.size)
        System.arraycopy(a, 100, b, 100 + ins.size, a.size - 100)

        val ca = FuseFastCdc.chunkBytes(a)
        val cb = FuseFastCdc.chunkBytes(b)
        val hashesA = ca.map { it.leafHash.joinToString("") { x -> "%02x".format(x) } }.toSet()
        val match = cb.count { it.leafHash.joinToString("") { x -> "%02x".format(x) } in hashesA }
        assertTrue(match.toDouble() / ca.size.toDouble() > 0.80)
    }

    @Test
    fun merkleTreeVerifiesAndRejectsTamper() {
        val chunks = List(7) { "chunk-$it-data".toByteArray() }
        val leaves = chunks.map { FuseMerkle.hashLeaf(it) }
        val root = FuseMerkle.computeRoot(leaves)
        for (i in chunks.indices) {
            val proof = FuseMerkle.buildProof(leaves, i)
            assertTrue(FuseMerkle.verifyLeaf(root, chunks[i], proof))
            val bad = chunks[i].copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            assertFalse(FuseMerkle.verifyLeaf(root, bad, proof))
        }
    }

    @Test
    fun ledbatCancelsClockOffsetAndYields() {
        val ctrl = FuseLedbat()
        val start = ctrl.currentCwndBytes()
        repeat(30) { ctrl.onAck(1140, 500_001, 0, nowMs = 1_000L + it) }
        assertTrue(ctrl.currentCwndBytes() > start)
        val peak = ctrl.currentCwndBytes()
        repeat(20) { ctrl.onAck(1140, 500_026, 0, nowMs = 2_000L + it) }
        assertTrue(ctrl.currentCwndBytes() < peak)
        repeat(5) { ctrl.onLoss(1140) }
        assertTrue(ctrl.recommendedParity(16) >= 4)
    }

    @Test
    fun timestampedCryptoAndReplayWindowWork() {
        val key = FuseCrypto.randBytes(32)
        val cid = FuseCrypto.randBytes(8)
        val tx = TransportCryptoState(key, cid, FuseProtocol.TRANSPORT_UDP_WFD, FuseProtocol.DIR_WIN_TO_AND, FuseProtocol.DIR_AND_TO_WIN)
        val rx = TransportCryptoState(key, cid, FuseProtocol.TRANSPORT_UDP_WFD, FuseProtocol.DIR_AND_TO_WIN, FuseProtocol.DIR_WIN_TO_AND)
        val f1 = tx.seal(FuseProtocol.LANE_REFLEX, byteArrayOf(1, 2), txMs = 1000)
        val f2 = tx.seal(FuseProtocol.LANE_REFLEX, byteArrayOf(3, 4), txMs = 1004)
        assertNotNull(rx.open(f2)); assertNotNull(rx.open(f1)); assertNull(rx.open(f1))
        val f3 = tx.seal(FuseProtocol.LANE_CTRL, byteArrayOf(9), txMs = 1010)
        f3[FuseProtocol.HEADER_LEN - 1] = (f3[FuseProtocol.HEADER_LEN - 1].toInt() xor 1).toByte()
        assertNull(rx.open(f3))
        assertNull(tx.open(f3))
    }

    @Test
    fun bleChunkerReassemblesTinyMtu() {
        val data = ByteArray(500) { (it and 0xFF).toByte() }
        val r = BleReassembler()
        var out: ByteArray? = null
        for (p in BleChunker.split(data, 18)) out = r.feed(p)
        assertNotNull(out)
        assertArrayEquals(data, out)
    }
}
