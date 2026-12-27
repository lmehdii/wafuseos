package com.fuseos.app

class FuseLedbat(
    private val mss: Int = FuseProtocol.UDP_MTU_PAYLOAD,
    private val targetDelayMs: Double = 5.0,
    private val gain: Double = 1.0,
    private val minCwnd: Double = (4 * FuseProtocol.UDP_MTU_PAYLOAD).toDouble(),
    private val maxCwnd: Double = (8 * 1024 * 1024).toDouble()
) {
    private val baseBuckets = DoubleArray(12) { Double.POSITIVE_INFINITY }
    private var bucketIdx = 0
    private var lastRollMs = System.currentTimeMillis()
    private var cwnd: Double = (32 * mss).toDouble()
    private var bytesInFlight: Long = 0L

    @Volatile var lossEwma: Double = 0.0
        private set
    @Volatile var lastQueuingDelayMs: Double = 0.0
        private set
    @Volatile var lastRttMs: Double = 0.0
        private set

    @Synchronized fun currentCwndBytes(): Int = cwnd.toInt().coerceIn(minCwnd.toInt(), maxCwnd.toInt())
    @Synchronized fun canSend(bytes: Int): Boolean = (bytesInFlight + bytes) <= currentCwndBytes()
    @Synchronized fun onSend(bytes: Int) { bytesInFlight += bytes }

    @Synchronized
    fun onAck(bytesAcked: Int, remoteRxMs: Int, echoTxMs: Int, nowMs: Long = System.currentTimeMillis()) {
        bytesInFlight = (bytesInFlight - bytesAcked).coerceAtLeast(0L)
        val owdMs = (remoteRxMs - echoTxMs).toDouble()
        if (nowMs - lastRollMs >= 10_000L) {
            bucketIdx = (bucketIdx + 1) % baseBuckets.size
            baseBuckets[bucketIdx] = Double.POSITIVE_INFINITY
            lastRollMs = nowMs
        }
        if (owdMs < baseBuckets[bucketIdx]) baseBuckets[bucketIdx] = owdMs
        val base = baseBuckets.minOrNull() ?: owdMs
        val queuing = (owdMs - base).coerceAtLeast(0.0)
        lastQueuingDelayMs = queuing
        val offTarget = ((targetDelayMs - queuing) / targetDelayMs).coerceIn(-1.0, 1.0)
        cwnd = (cwnd + gain * offTarget * bytesAcked.toDouble() * (mss.toDouble() / cwnd)).coerceIn(minCwnd, maxCwnd)
        lossEwma *= 0.985
    }

    @Synchronized
    fun onRttSample(rttMs: Double) {
        lastRttMs = if (lastRttMs == 0.0) rttMs else (lastRttMs * 0.8 + rttMs * 0.2)
    }

    @Synchronized
    fun onLoss(bytesLost: Int) {
        bytesInFlight = (bytesInFlight - bytesLost).coerceAtLeast(0L)
        cwnd = (cwnd * 0.5).coerceAtLeast(minCwnd)
        lossEwma = (lossEwma * 0.85) + 0.15
    }

    fun recommendedParity(k: Int): Int = when {
        lossEwma < 0.002 -> 1
        lossEwma < 0.02 -> minOf(k, 2)
        lossEwma < 0.06 -> minOf(k, 4)
        lossEwma < 0.12 -> minOf(k, 6)
        else -> minOf(k, 8)
    }
}
