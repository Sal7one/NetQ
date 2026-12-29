package com.sal7one.netq.streaming

enum class PlaybackPhase { IDLE, BUFFERING, PLAYING, PAUSED, ENDED, ERROR }

data class PlaybackMetrics(
    val startupMs: Long? = null,
    val rebufferMs: Long = 0,
    val rebufferCount: Int = 0,
    val playedMs: Long = 0,
    val qualitySwitches: Int = 0,
    val averageVideoKbps: Double = 0.0,
    val downloadedBytes: Long = 0,
) {
    val rebufferRatio: Double get() = if (playedMs + rebufferMs == 0L) 0.0 else rebufferMs.toDouble() / (playedMs + rebufferMs)
}

/** Wall-time QoE metrics. Pauses, seeking, and background suspension are not rebuffering. */
class PlaybackMetricsTracker(private val startedAtMs: Long) {
    private val lock = StreamingLock()
    private var lastAt = startedAtMs
    private var lastPhase = PlaybackPhase.IDLE
    private var startup: Long? = null
    private var rebuffer = 0L
    private var rebufferCount = 0
    private var played = 0L
    private var switches = 0
    private var lastVariant: String? = null
    private var bitrate = 0.0
    private var bitrateMs = 0.0
    private var bytes = 0L

    init { require(startedAtMs >= 0) }

    fun update(atMs: Long, phase: PlaybackPhase, variantId: String? = null, videoKbps: Double = 0.0,
               userInitiatedBuffering: Boolean = false): PlaybackMetrics = lock.withLock {
        require(atMs >= lastAt && videoKbps.isFinite() && videoKbps >= 0)
        val duration = atMs - lastAt
        if (lastPhase == PlaybackPhase.PLAYING) { played += duration; bitrateMs += duration * bitrate }
        if (lastPhase == PlaybackPhase.BUFFERING && startup != null) rebuffer += duration
        if (phase == PlaybackPhase.PLAYING && startup == null) startup = atMs - startedAtMs
        val effectivePhase = if (phase == PlaybackPhase.BUFFERING && userInitiatedBuffering) PlaybackPhase.PAUSED else phase
        if (effectivePhase == PlaybackPhase.BUFFERING && lastPhase != PlaybackPhase.BUFFERING && startup != null) rebufferCount++
        if (variantId != null && lastVariant != null && variantId != lastVariant) switches++
        if (variantId != null) lastVariant = variantId
        bitrate = videoKbps
        lastAt = atMs
        lastPhase = effectivePhase
        snapshot()
    }

    fun addNetworkBytes(value: Long) = lock.withLock {
        require(value >= 0)
        bytes = if (Long.MAX_VALUE - bytes < value) Long.MAX_VALUE else bytes + value
    }

    fun current(): PlaybackMetrics = lock.withLock { snapshot() }

    private fun snapshot() = PlaybackMetrics(startup, rebuffer, rebufferCount, played, switches,
        if (played == 0L) 0.0 else bitrateMs / played, bytes)
}
