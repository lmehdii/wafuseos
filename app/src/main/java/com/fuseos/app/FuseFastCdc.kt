package com.fuseos.app

import com.fuseos.app.FuseCrypto.toHex
import java.io.InputStream
import java.security.MessageDigest

object FuseFastCdc {
    const val MIN_SIZE = 16 * 1024
    const val AVG_SIZE = 64 * 1024
    const val MAX_SIZE = 256 * 1024
    private const val MASK_S = 0xFFFF_8000_0000_0000uL
    private const val MASK_L = 0xFFFE_0000_0000_0000uL

    private val GEAR: ULongArray = ULongArray(256).also { table ->
        var state = 0xF05E_FCDC_2026_0001uL
        for (i in 0 until 256) {
            state += 0x9E37_79B9_7F4A_7C15uL
            var z = state
            z = (z xor (z shr 30)) * 0xBF58_476D_1CE4_E5B9uL
            z = (z xor (z shr 27)) * 0x94D0_49BB_1331_11EBuL
            table[i] = z xor (z shr 31)
        }
    }

    data class ChunkMeta(val index: Int, val offset: Long, val length: Int, val leafHash: ByteArray)

    fun findCut(buf: ByteArray, offset: Int, available: Int, minSize: Int = MIN_SIZE, avgSize: Int = AVG_SIZE, maxSize: Int = MAX_SIZE): Int {
        if (available <= minSize) return available
        val limit = minOf(available, maxSize)
        val normPoint = minOf(limit, avgSize)
        var fp = 0uL
        var i = minSize
        while (i < normPoint) {
            fp = (fp shl 1) + GEAR[buf[offset + i].toInt() and 0xFF]
            if ((fp and MASK_S) == 0uL) return i + 1
            i++
        }
        while (i < limit) {
            fp = (fp shl 1) + GEAR[buf[offset + i].toInt() and 0xFF]
            if ((fp and MASK_L) == 0uL) return i + 1
            i++
        }
        return limit
    }

    fun chunkBytes(data: ByteArray): List<ChunkMeta> {
        val out = ArrayList<ChunkMeta>()
        var off = 0
        var idx = 0
        while (off < data.size) {
            val cut = findCut(data, off, data.size - off)
            out.add(ChunkMeta(idx++, off.toLong(), cut, FuseMerkle.hashLeaf(data, off, cut)))
            off += cut
        }
        return out
    }

    fun chunkStream(input: InputStream, onChunk: (ChunkMeta, ByteArray) -> Unit): ByteArray {
        val buf = ByteArray(MAX_SIZE * 2)
        var filled = 0
        var fileOffset = 0L
        var idx = 0
        val leaves = ArrayList<ByteArray>()
        var eof = false
        while (true) {
            while (!eof && filled < MAX_SIZE) {
                val n = input.read(buf, filled, buf.size - filled)
                if (n <= 0) { eof = true; break }
                filled += n
            }
            if (filled == 0) break
            val cut = findCut(buf, 0, filled)
            val slice = buf.copyOfRange(0, cut)
            val leaf = FuseMerkle.hashLeaf(slice, 0, cut)
            leaves.add(leaf)
            onChunk(ChunkMeta(idx++, fileOffset, cut, leaf), slice)
            fileOffset += cut
            filled -= cut
            if (filled > 0) System.arraycopy(buf, cut, buf, 0, filled)
        }
        return FuseMerkle.computeRoot(leaves)
    }
}

object FuseMerkle {
    data class ProofStep(val sibling: ByteArray, val isLeft: Boolean)

    fun hashLeaf(data: ByteArray, offset: Int = 0, len: Int = data.size): ByteArray =
        MessageDigest.getInstance("SHA-256").run { update(0x00); update(data, offset, len); digest() }

    fun hashNode(left: ByteArray, right: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { update(0x01); update(left); update(right); digest() }

    fun computeRoot(leaves: List<ByteArray>): ByteArray {
        if (leaves.isEmpty()) return MessageDigest.getInstance("SHA-256").digest(ByteArray(0))
        var level = leaves
        while (level.size > 1) {
            val next = ArrayList<ByteArray>((level.size + 1) / 2)
            var i = 0
            while (i < level.size) {
                if (i + 1 < level.size) next.add(hashNode(level[i], level[i + 1])) else next.add(level[i])
                i += 2
            }
            level = next
        }
        return level[0]
    }

    fun buildProof(leaves: List<ByteArray>, leafIndex: Int): List<ProofStep> {
        require(leafIndex in leaves.indices)
        val proof = ArrayList<ProofStep>()
        var level = leaves
        var idx = leafIndex
        while (level.size > 1) {
            if (idx % 2 == 0) {
                if (idx + 1 < level.size) proof.add(ProofStep(level[idx + 1], isLeft = false))
            } else proof.add(ProofStep(level[idx - 1], isLeft = true))
            val next = ArrayList<ByteArray>((level.size + 1) / 2)
            var i = 0
            while (i < level.size) {
                if (i + 1 < level.size) next.add(hashNode(level[i], level[i + 1])) else next.add(level[i])
                i += 2
            }
            level = next
            idx /= 2
        }
        return proof
    }

    fun verifyLeaf(root: ByteArray, leafBytes: ByteArray, proof: List<ProofStep>): Boolean {
        var cur = hashLeaf(leafBytes)
        for (step in proof) cur = if (step.isLeft) hashNode(step.sibling, cur) else hashNode(cur, step.sibling)
        return FuseCrypto.constantTimeEq(cur, root)
    }

    fun rootHex(leaves: List<ByteArray>): String = computeRoot(leaves).toHex()
}
