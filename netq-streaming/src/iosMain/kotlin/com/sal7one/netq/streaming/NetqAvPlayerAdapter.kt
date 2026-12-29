@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.sal7one.netq.streaming

import platform.AVFoundation.*

/** HLS advisory adapter. AVPlayer retains rendition choice, decoding, cache management, and recovery. */
class NetqAvPlayerAdapter(
    private val player: AVPlayer,
    val controller: StreamingController = StreamingController(),
    private val onTransfer: (MediaTransfer) -> Unit = {},
) {
    private val deltas = AccessLogDeltas()
    private var previousErrors = 0
    private val cap = AvPlayerCap(controller)

    /** Call on the main thread. Apple access logs are aggregate telemetry, not per-segment TTFB. */
    fun tick(state: PlaybackState, enabled: Boolean) {
        val item = player.currentItem ?: return
        readLog(item, state.nowMs)?.let { transfer ->
            controller.record(transfer)
            runCatching { onTransfer(transfer) }
        }
        val errors = item.errorLog()?.events?.size ?: previousErrors
        if (errors > previousErrors) controller.onFailure(state.nowMs)
        previousErrors = errors
        item.preferredPeakBitRate = cap.peakBitRate(state, enabled)
    }

    private fun readLog(item: AVPlayerItem?, atMs: Long?): MediaTransfer? {
        val events = item?.accessLog()?.events?.filterIsInstance<AVPlayerItemAccessLogEvent>().orEmpty()
        if (events.isEmpty() && atMs != null) return null
        val bytes = events.sumOf { it.numberOfBytesTransferred.coerceAtLeast(0) }
        val seconds = events.sumOf { it.transferDuration.takeIf { value -> value.isFinite() && value > 0 } ?: 0.0 }
        return deltas.update(bytes, (seconds * 1_000).toLong(), atMs)
    }

    fun reset() {
        controller.reset()
        readLog(player.currentItem, atMs = null)
        previousErrors = player.currentItem?.errorLog()?.events?.size ?: 0
        cap.reset()
    }
}
