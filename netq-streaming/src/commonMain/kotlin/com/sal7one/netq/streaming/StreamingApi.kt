package com.sal7one.netq.streaming

enum class TransferOutcome { SUCCESS, PROGRESS, FAILED, CANCELLED }
enum class EstimateFreshness { UNKNOWN, FRESH, STALE }
enum class DecisionReason { STARTUP, STALE, FAILURE, LOW_BUFFER, BANDWIDTH_DROP, HOLD, UPGRADE }

/** Times must use a single monotonic millisecond clock. Cached bytes are never capacity evidence. */
data class MediaTransfer(
    val bytes: Long,
    val durationMs: Long,
    val atMs: Long,
    val timeToFirstByteMs: Long? = null,
    val fromCache: Boolean = false,
    val outcome: TransferOutcome = TransferOutcome.SUCCESS,
)

data class StreamingConfig(
    val fastHalfLifeMs: Long = 2_000,
    val slowHalfLifeMs: Long = 8_000,
    val staleAfterMs: Long = 15_000,
    val bandwidthFraction: Double = 0.75,
    val emergencyBufferMs: Long = 2_000,
    val upgradeBufferMs: Long = 10_000,
    val upgradeHoldMs: Long = 5_000,
    val upgradeHeadroom: Double = 1.15,
    val startupVideoKbps: Double = 500.0,
) {
    init {
        require(fastHalfLifeMs > 0 && slowHalfLifeMs >= fastHalfLifeMs)
        require(staleAfterMs > 0 && emergencyBufferMs >= 0)
        require(upgradeBufferMs > emergencyBufferMs && upgradeHoldMs >= 0)
        require(bandwidthFraction.isFinite() && bandwidthFraction > 0 && bandwidthFraction < 1)
        require(upgradeHeadroom.isFinite() && upgradeHeadroom >= 1)
        require(startupVideoKbps.isFinite() && startupVideoKbps > 0)
    }
}

/** Supply only formats the player can decode. bitrateKbps is video-only, not a resolution guess. */
data class VideoVariant(val id: String, val bitrateKbps: Double, val width: Int = 0, val height: Int = 0) {
    init { require(id.isNotBlank() && bitrateKbps.isFinite() && bitrateKbps > 0 && width >= 0 && height >= 0) }
}

data class PlaybackState(
    val nowMs: Long,
    val bufferedMs: Long,
    val segmentDurationMs: Long = 4_000,
    val currentVariantId: String? = null,
    val playbackSpeed: Double = 1.0,
    val audioKbps: Double = 128.0,
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val isRebuffering: Boolean = false,
    val liveAvailableMs: Long? = null,
) {
    init {
        require(nowMs >= 0 && bufferedMs >= 0 && segmentDurationMs > 0)
        require(playbackSpeed.isFinite() && playbackSpeed > 0)
        require(audioKbps.isFinite() && audioKbps >= 0)
        require(maxWidth == null || maxWidth > 0)
        require(maxHeight == null || maxHeight > 0)
        require(liveAvailableMs == null || liveAvailableMs >= 0)
    }
}

data class BandwidthEstimate(
    val estimatedKbps: Double?,
    val freshness: EstimateFreshness,
    val lastMediaTransferAtMs: Long?,
    val sampleCount: Int,
    val consecutiveFailures: Int,
    val timeToFirstByteMs: Double?,
)

data class StreamingDecision(
    val variant: VideoVariant,
    val reason: DecisionReason,
    val safeVideoKbps: Double,
    val estimate: BandwidthEstimate,
)

/** Policy advice, not proof of the player's actual rendition or applied cap. */
data class StreamingAssessment(
    val atMs: Long,
    val bufferedMs: Long,
    val safeVideoKbps: Double,
    val reason: DecisionReason,
    val estimate: BandwidthEstimate,
    val requestedVariant: VideoVariant? = null,
)
