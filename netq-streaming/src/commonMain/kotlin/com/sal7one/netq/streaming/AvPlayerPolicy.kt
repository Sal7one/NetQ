package com.sal7one.netq.streaming

/** AVPlayer may publish cumulative bytes and transfer time on different ticks. */
internal class AccessLogDeltas {
    private var bytes = 0L
    private var durationMs = 0L

    fun update(totalBytes: Long, totalMs: Long, atMs: Long?): MediaTransfer? {
        val deltaBytes = totalBytes - bytes
        val deltaMs = totalMs - durationMs
        // Rebase on reset or counter rollback, but retain one-sided progress.
        if (atMs != null && deltaBytes >= 0 && deltaMs >= 0 && (deltaBytes == 0L || deltaMs == 0L)) return null
        bytes = totalBytes
        durationMs = totalMs
        return if (atMs != null && deltaBytes > 0 && deltaMs > 0) MediaTransfer(deltaBytes, deltaMs, atMs) else null
    }
}

internal class AvPlayerCap(private val controller: StreamingController) {
    private val config = controller.config
    private var capKbps = config.startupVideoKbps
    private var pendingSince: Long? = null
    private var lastEvidenceAt: Long? = null

    fun reset() {
        capKbps = config.startupVideoKbps
        pendingSince = null
        lastEvidenceAt = null
    }

    fun peakBitRate(state: PlaybackState, enabled: Boolean): Double {
        if (!enabled) {
            reset()
            return 0.0
        }
        val budget = controller.videoBudget(state)
        val estimate = controller.estimate(state.nowMs)
        // Polling can be suspended in the background until the next fresh log delta.
        val previous = lastEvidenceAt
        val latest = estimate.lastMediaTransferAtMs
        if (previous != null && latest != null && latest - previous > config.staleAfterMs) pendingSince = null
        lastEvidenceAt = latest
        val healthy = !state.isRebuffering && state.bufferedMs >= config.upgradeBufferMs &&
            estimate.consecutiveFailures == 0
        val candidate = budget / config.upgradeHeadroom
        when {
            healthy && estimate.freshness == EstimateFreshness.STALE -> pendingSince = null
            budget <= capKbps -> {
                capKbps = budget
                pendingSince = null
            }
            healthy && estimate.freshness == EstimateFreshness.FRESH && candidate > capKbps -> {
                val since = pendingSince ?: state.nowMs.also { pendingSince = it }
                if (state.nowMs - since >= config.upgradeHoldMs) {
                    capKbps = candidate
                    pendingSince = null
                }
            }
            else -> pendingSince = null
        }
        // Zero means unrestricted on AVPlayer, even when the available video budget is zero.
        return ((capKbps + state.audioKbps) * 1_000).coerceAtLeast(1.0)
    }
}
