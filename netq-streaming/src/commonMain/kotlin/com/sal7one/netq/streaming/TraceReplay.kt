package com.sal7one.netq.streaming

import kotlin.math.ceil
import kotlin.math.min

data class NetworkPeriod(val durationMs: Long, val kbps: Double, val latencyMs: Long = 80) {
    init { require(durationMs > 0 && kbps.isFinite() && kbps >= 0 && latencyMs >= 0) }
}

enum class ReplayPolicy { NETQ, LAST_TRANSFER }
data class ReplayResult(val metrics: PlaybackMetrics, val completedSegments: Int, val exhaustedTrace: Boolean)

/** Deterministic illustration, not a Media3/AVPlayer benchmark or a transport/decoder simulator. */
object TraceReplay {
    fun run(periods: List<NetworkPeriod>, variants: List<VideoVariant>, policy: ReplayPolicy,
            segmentDurationMs: Long = 4_000, segments: Int = 40): ReplayResult {
        require(periods.isNotEmpty() && variants.isNotEmpty() && segmentDurationMs > 0 && segments > 0)
        val controller = StreamingController()
        val tracker = PlaybackMetricsTracker(0)
        val ladder = variants.sortedBy { it.bitrateKbps }
        var now = 0L
        var periodIndex = 0
        var periodEnd = periods.first().durationMs
        var buffer = 0L
        var current: VideoVariant? = null
        val queued = ArrayDeque<VideoVariant>()
        val traceEnd = periods.sumOf { it.durationMs }
        var lastKbps = 600.0
        var completed = 0
        tracker.update(0, PlaybackPhase.BUFFERING)

        fun advance(ms: Long) {
            val end = now + ms
            // Only completed segments are playable. The next request may be a different rung.
            while (now < end && queued.isNotEmpty()) {
                val playing = queued.first()
                val headMs = buffer - (queued.size - 1) * segmentDurationMs
                val consumed = min(headMs, end - now)
                tracker.update(now, PlaybackPhase.PLAYING, playing.id, playing.bitrateKbps)
                now += consumed
                buffer -= consumed
                if (consumed == headMs) queued.removeFirst()
            }
            if (now < end) {
                tracker.update(now, PlaybackPhase.BUFFERING)
                now = end
            }
            while (now >= periodEnd && periodIndex < periods.lastIndex) {
                periodIndex++
                periodEnd += periods[periodIndex].durationMs
            }
        }

        repeat(segments) {
            current = if (policy == ReplayPolicy.NETQ) controller.select(ladder,
                PlaybackState(now, buffer, segmentDurationMs, current?.id)).variant else
                ladder.lastOrNull { it.bitrateKbps <= (lastKbps * 0.75 - 128).coerceAtLeast(0.0) } ?: ladder.first()
            val bytes = ceil((current.bitrateKbps + 128) * segmentDurationMs / 8).toLong()
            val startedAt = now
            val latency = periods[periodIndex].latencyMs
            advance(min(latency, traceEnd - now))
            var remainingBits = bytes * 8.0
            while (remainingBits > 0.01) {
                if (now == traceEnd) {
                    tracker.addNetworkBytes(((bytes * 8.0 - remainingBits) / 8).toLong())
                    return ReplayResult(tracker.update(now, PlaybackPhase.ENDED), completed, true)
                }
                val period = periods[periodIndex]
                val availableMs = periodEnd - now
                val capacityBits = period.kbps * availableMs
                val step = if (period.kbps > 0 && capacityBits >= remainingBits)
                    ceil(remainingBits / period.kbps).toLong().coerceAtLeast(1) else availableMs
                remainingBits -= period.kbps * step
                advance(step)
            }
            val duration = now - startedAt
            controller.record(MediaTransfer(bytes, duration, now, latency))
            lastKbps = bytes * 8.0 / (duration - latency).coerceAtLeast(1)
            tracker.addNetworkBytes(bytes)
            buffer += segmentDurationMs
            completed++
            queued.addLast(current)
            // A finite playback buffer makes idle periods explicit rather than sampling them as bandwidth.
            if (buffer > 20_000) advance(min(buffer - 20_000, traceEnd - now))
        }
        advance(buffer)
        tracker.update(now, PlaybackPhase.ENDED)
        return ReplayResult(tracker.current(), completed, false)
    }
}
