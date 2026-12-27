package com.fuseos.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

object FuseFec {
    private const val POLY = 0x11D
    private val EXP = IntArray(512)
    private val LOG = IntArray(256)
    private val MUL_TABLES = Array(256) { ByteArray(256) }
    const val SHARD_HEADER_LEN = 10

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x
            LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor POLY
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
        for (a in 1 until 256) {
            val row = MUL_TABLES[a]
            val logA = LOG[a]
            for (b in 1 until 256) row[b] = EXP[logA + LOG[b]].toByte()
        }
    }

    fun mul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
    fun inv(a: Int): Int {
        require(a != 0) { "GF(2^8) inverse of 0" }
        return EXP[255 - LOG[a]]
    }

    private fun cauchy(row: Int, col: Int, parityCount: Int): Int = inv(row xor (parityCount + col))

    private fun mulAddRow(dst: ByteArray, src: ByteArray, coeff: Int) {
        if (coeff == 0) return
        if (coeff == 1) {
            for (i in dst.indices) dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
            return
        }
        val tbl = MUL_TABLES[coeff]
        for (i in dst.indices) dst[i] = (dst[i].toInt() xor tbl[src[i].toInt() and 0xFF].toInt()).toByte()
    }

    private fun mulRow(dst: ByteArray, src: ByteArray, coeff: Int) {
        if (coeff == 0) { dst.fill(0); return }
        val tbl = MUL_TABLES[coeff]
        for (i in dst.indices) dst[i] = tbl[src[i].toInt() and 0xFF]
    }

    fun encodeBlock(dataShards: List<ByteArray>, parityCount: Int): List<ByteArray> {
        val k = dataShards.size
        require(k in 1..254 && parityCount in 0..254 && k + parityCount <= 255)
        if (parityCount == 0) return dataShards
        val shardLen = dataShards[0].size
        val out = ArrayList<ByteArray>(k + parityCount)
        out.addAll(dataShards)
        for (r in 0 until parityCount) {
            val parity = ByteArray(shardLen)
            for (c in 0 until k) mulAddRow(parity, dataShards[c], cauchy(r, c, parityCount))
            out.add(parity)
        }
        return out
    }

    fun decodeBlock(shards: Array<ByteArray?>, dataCount: Int, parityCount: Int): List<ByteArray>? {
        val missing = ArrayList<Int>()
        var shardLen = -1
        for (i in 0 until dataCount) {
            val s = shards[i]
            if (s == null) missing.add(i) else if (shardLen < 0) shardLen = s.size
        }
        if (missing.isEmpty()) return List(dataCount) { shards[it]!! }

        val usedParity = ArrayList<Int>(missing.size)
        for (r in 0 until parityCount) {
            val s = shards[dataCount + r]
            if (s != null) {
                if (shardLen < 0) shardLen = s.size
                usedParity.add(r)
                if (usedParity.size == missing.size) break
            }
        }
        if (usedParity.size < missing.size || shardLen < 0) return null

        val m = missing.size
        val rhs = Array(m) { i ->
            val pIdx = usedParity[i]
            val work = shards[dataCount + pIdx]!!.copyOf()
            for (c in 0 until dataCount) {
                val known = shards[c] ?: continue
                mulAddRow(work, known, cauchy(pIdx, c, parityCount))
            }
            work
        }
        val mat = Array(m) { i -> IntArray(m) { j -> cauchy(usedParity[i], missing[j], parityCount) } }
        val invMat = invertMatrix(mat) ?: return null
        val recovered = Array<ByteArray>(dataCount) { i -> shards[i] ?: ByteArray(shardLen) }
        for (i in 0 until m) {
            val target = ByteArray(shardLen)
            for (j in 0 until m) {
                val coeff = invMat[i][j]
                if (j == 0) mulRow(target, rhs[j], coeff) else mulAddRow(target, rhs[j], coeff)
            }
            recovered[missing[i]] = target
        }
        return recovered.toList()
    }

    private fun invertMatrix(a: Array<IntArray>): Array<IntArray>? {
        val n = a.size
        val aug = Array(n) { r ->
            IntArray(2 * n) { c -> when { c < n -> a[r][c]; c - n == r -> 1; else -> 0 } }
        }
        for (col in 0 until n) {
            var pivot = -1
            for (r in col until n) if (aug[r][col] != 0) { pivot = r; break }
            if (pivot < 0) return null
            if (pivot != col) { val t = aug[col]; aug[col] = aug[pivot]; aug[pivot] = t }
            val invP = inv(aug[col][col])
            for (c in col until 2 * n) aug[col][c] = mul(aug[col][c], invP)
            for (r in 0 until n) {
                if (r == col || aug[r][col] == 0) continue
                val f = aug[r][col]
                for (c in col until 2 * n) aug[r][c] = aug[r][c] xor mul(f, aug[col][c])
            }
        }
        return Array(n) { r -> IntArray(n) { c -> aug[r][n + c] } }
    }

    fun packShard(blockId: Long, k: Int, r: Int, shardIdx: Int, origLen: Int, data: ByteArray): ByteArray =
        ByteBuffer.allocate(SHARD_HEADER_LEN + data.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(blockId.toInt()).put(k.toByte()).put(r.toByte()).put(shardIdx.toByte()).put(0)
            .putShort(origLen.toShort()).put(data).array()

    data class FecShardPacket(val blockId: Long, val k: Int, val r: Int, val shardIdx: Int, val origLen: Int, val data: ByteArray)

    fun unpackShard(pkt: ByteArray): FecShardPacket? {
        if (pkt.size < SHARD_HEADER_LEN) return null
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN)
        val bid = bb.int.toLong() and 0xFFFFFFFFL
        val k = bb.get().toInt() and 0xFF
        val r = bb.get().toInt() and 0xFF
        val idx = bb.get().toInt() and 0xFF
        bb.get()
        val origLen = bb.short.toInt() and 0xFFFF
        if (k == 0 || k + r > 255 || idx >= k + r) return null
        return FecShardPacket(bid, k, r, idx, origLen, pkt.copyOfRange(SHARD_HEADER_LEN, pkt.size))
    }
}

class FecBlockReceiver(
    private val maxPendingBlocks: Int = 24,
    private val onRecoveredPayload: (ByteArray) -> Unit
) {
    private class BlockState(val k: Int, val r: Int, val shardLen: Int) {
        val shards = arrayOfNulls<ByteArray>(k + r)
        var gotCount = 0
        var emitted = false
    }

    private val blocks = LinkedHashMap<Long, BlockState>()
    @Volatile var totalShardsRecovered: Long = 0L
        private set

    fun feed(pkt: ByteArray) {
        val s = FuseFec.unpackShard(pkt) ?: return
        val state = blocks.getOrPut(s.blockId) {
            if (blocks.size >= maxPendingBlocks) blocks.keys.firstOrNull()?.let { blocks.remove(it) }
            BlockState(s.k, s.r, s.data.size)
        }
        if (state.emitted || s.data.size != state.shardLen || state.shards[s.shardIdx] != null) return
        state.shards[s.shardIdx] = s.data
        state.gotCount++
        if (state.gotCount < state.k) return
        val missingData = (0 until state.k).count { state.shards[it] == null }
        val decoded = FuseFec.decodeBlock(state.shards, state.k, state.r) ?: return
        state.emitted = true
        if (missingData > 0) totalShardsRecovered += missingData
        for (raw in decoded) {
            if (raw.size >= 2) {
                val innerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                if (innerLen in 1..(raw.size - 2)) onRecoveredPayload(raw.copyOfRange(2, 2 + innerLen))
            }
        }
        blocks.remove(s.blockId)
    }

    fun clear() = blocks.clear()
}
