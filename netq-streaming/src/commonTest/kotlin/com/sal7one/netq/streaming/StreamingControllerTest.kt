package com.sal7one.netq.streaming

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamingControllerTest {
    private val ladder = listOf(VideoVariant("low", 250.0, 320, 180), VideoVariant("mid", 1_000.0, 640, 360),
        VideoVariant("high", 4_000.0, 1920, 1080))
    private fun sample(kbps: Double, at: Long, duration: Long = 1_000) = MediaTransfer((kbps * duration / 8).toLong(), duration, at)

    @Test fun suddenCollapseImmediatelyLowersBudget() {
        val c = StreamingController()
        repeat(30) { c.record(sample(8_000.0, it * 1000L)) }
        c.record(sample(500.0, 30_000))
        val result = c.select(ladder, PlaybackState(30_000, 12_000, currentVariantId = "high"))
        assertEquals("low", result.variant.id)
        assertEquals(DecisionReason.BANDWIDTH_DROP, result.reason)
        assertTrue(result.estimate.estimatedKbps!! <= 500.01)
    }

    @Test fun zeroByteFailuresPenalizeAndNeverCountAsSamples() {
        val c = StreamingController()
        c.record(sample(8_000.0, 1_000))
        c.onFailure(2_000)
        c.onFailure(3_000)
        val result = c.select(ladder, PlaybackState(3_000, 20_000, currentVariantId = "high"))
        assertEquals("mid", result.variant.id)
        assertEquals(DecisionReason.FAILURE, result.reason)
        assertEquals(1, result.estimate.sampleCount)
    }

    @Test fun cachedCancelledGarbageAndReorderedSamplesDoNotChangeEstimate() {
        val c = StreamingController()
        c.record(sample(1_000.0, 10_000))
        val before = c.estimate(10_000)
        assertFalse(c.record(sample(99_000.0, 11_000).copy(fromCache = true)))
        assertFalse(c.record(sample(99_000.0, 11_000).copy(outcome = TransferOutcome.CANCELLED)))
        assertFalse(c.record(MediaTransfer(-1, 100, 11_000)))
        assertFalse(c.record(sample(99_000.0, 9_000)))
        assertEquals(before, c.estimate(10_000))
    }

    @Test fun verySlowAndLongTransfersAreEvidenceNotRejected() {
        val c = StreamingController()
        assertTrue(c.record(sample(1.0, 120_000, 120_000)))
        assertEquals(1.0, c.estimate(120_000).estimatedKbps!!, 1e-9)
    }

    @Test fun progressDoesNotInventNewLatencyAndEmptyCompletionClearsFailureWithoutAddingSample() {
        val c = StreamingController()
        c.record(sample(1_000.0, 1_000).copy(timeToFirstByteMs = 100))
        c.onFailure(2_000)
        c.record(sample(1_000.0, 3_000).copy(outcome = TransferOutcome.PROGRESS))
        assertEquals(100.0, c.estimate(3_000).timeToFirstByteMs)
        assertEquals(1, c.estimate(3_000).consecutiveFailures)
        assertFalse(c.record(MediaTransfer(0, 0, 3_001)))
        assertEquals(0, c.estimate(3_001).consecutiveFailures)
        assertEquals(2, c.estimate(3_001).sampleCount)
    }

    @Test fun staleEstimateExpiresWithoutAnyNewEvent() {
        val c = StreamingController()
        c.record(sample(8_000.0, 1_000))
        val result = c.select(ladder, PlaybackState(16_001, 5_000, currentVariantId = "high"))
        assertEquals(EstimateFreshness.STALE, result.estimate.freshness)
        assertEquals(null, result.estimate.estimatedKbps)
        assertEquals("low", result.variant.id)
    }

    @Test fun staleEvidenceForbidsUpgradesButDoesNotPenalizeHealthyPrefetchedBuffer() {
        val c = StreamingController()
        c.record(sample(8_000.0, 1_000))
        val result = c.select(ladder, PlaybackState(16_001, 20_000, currentVariantId = "mid"))
        assertEquals(EstimateFreshness.STALE, result.estimate.freshness)
        assertEquals("mid", result.variant.id)
        assertEquals(DecisionReason.STALE, result.reason)
    }

    @Test fun upgradesNeedBufferFreshDataAndElapsedHoldTime() {
        val c = StreamingController()
        c.record(sample(10_000.0, 1_000))
        assertEquals("low", c.select(ladder, PlaybackState(1_000, 5_000, currentVariantId = "low")).variant.id)
        assertEquals("low", c.select(ladder, PlaybackState(2_000, 15_000, currentVariantId = "low")).variant.id)
        assertEquals("low", c.select(ladder, PlaybackState(6_999, 15_000, currentVariantId = "low")).variant.id)
        assertEquals(DecisionReason.UPGRADE, c.select(ladder, PlaybackState(7_000, 15_000, currentVariantId = "low")).reason)
    }

    @Test fun aFreshSampleAfterIdleCannotCompleteAnExpiredUpgradeHold() {
        val c = StreamingController()
        fun select(at: Long) = c.select(ladder, PlaybackState(at, 15_000, currentVariantId = "low"))
        c.record(sample(10_000.0, 1_000))
        assertEquals("low", select(1_000).variant.id)
        c.record(sample(10_000.0, 20_000))
        assertEquals("low", select(20_000).variant.id)
        assertEquals(DecisionReason.UPGRADE, select(25_000).reason)
    }

    @Test fun freshEvidenceAfterExpiryDoesNotInheritOldRateOrFirstByteLatency() {
        val c = StreamingController()
        c.record(MediaTransfer(125, 1_500, 1_500, timeToFirstByteMs = 500))
        c.record(sample(4_000.0, 20_000))
        val estimate = c.estimate(20_000)
        assertEquals(4_000.0, estimate.estimatedKbps!!, 1e-6)
        assertEquals(null, estimate.timeToFirstByteMs)
    }

    @Test fun lowBufferAndRebufferingBypassUpgradeHold() {
        val c = StreamingController()
        c.record(sample(10_000.0, 1_000))
        val result = c.select(ladder, PlaybackState(1_000, 1_000, currentVariantId = "high"))
        assertEquals("mid", result.variant.id)
        assertEquals(DecisionReason.LOW_BUFFER, result.reason)
    }

    @Test fun upgradeHeadroomDoesNotDowngradeAnAffordableCurrentRung() {
        val c = StreamingController(StreamingConfig(bandwidthFraction = 0.8))
        c.record(sample(2_000.0, 1_000))
        val variants = listOf(VideoVariant("low", 250.0), VideoVariant("current", 1_400.0), VideoVariant("top", 1_450.0))
        val decision = c.select(variants, PlaybackState(1_000, 15_000, currentVariantId = "current", audioKbps = 0.0))
        assertEquals("current", decision.variant.id)
        assertEquals(DecisionReason.HOLD, decision.reason)
    }

    @Test fun latencyAudioPlaybackSpeedAndViewportReduceAvailableVideoBudget() {
        val c = StreamingController()
        c.record(MediaTransfer(1_000_000, 2_000, 2_000, timeToFirstByteMs = 1_000))
        val result = c.select(ladder, PlaybackState(2_000, 15_000, playbackSpeed = 2.0,
            maxHeight = 360, audioKbps = 256.0))
        assertEquals("mid", result.variant.id)
        assertEquals(1_244.0, result.safeVideoKbps, 1e-6)
    }

    @Test fun routeResetRemovesAllHistoricalState() {
        val c = StreamingController()
        c.record(sample(8_000.0, 1_000)); c.onFailure(2_000); c.reset()
        assertEquals(EstimateFreshness.UNKNOWN, c.estimate(2_000).freshness)
        assertEquals(0, c.estimate(2_000).consecutiveFailures)
        assertEquals(0, c.estimate(2_000).sampleCount)
    }

    @Test fun routeGenerationRejectsCompletionFromOldConnection() {
        val c = StreamingController()
        val epoch = c.generation()
        c.reset()
        assertFalse(c.record(sample(99_000.0, 1_000), epoch))
        assertEquals(0, c.estimate(1_000).sampleCount)
        assertTrue(c.record(sample(500.0, 2_000), c.generation()))
    }

    @Test fun invalidConfigurationsAndLaddersFailExplicitly() {
        assertFailsWith<IllegalArgumentException> { StreamingConfig(bandwidthFraction = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { StreamingConfig(fastHalfLifeMs = 0) }
        assertFailsWith<IllegalArgumentException> { VideoVariant("x", 0.0) }
        assertFailsWith<IllegalArgumentException> { StreamingController().select(listOf(ladder[0], ladder[0]), PlaybackState(0, 0)) }
    }

    @Test fun metricsExcludePausesAndSeekBuffering() {
        val m = PlaybackMetricsTracker(0)
        m.update(0, PlaybackPhase.BUFFERING)
        m.update(1_000, PlaybackPhase.PLAYING, "low", 250.0)
        m.update(2_000, PlaybackPhase.PAUSED)
        m.update(5_000, PlaybackPhase.BUFFERING, userInitiatedBuffering = true)
        m.update(6_000, PlaybackPhase.PLAYING, "mid", 1_000.0)
        m.update(7_000, PlaybackPhase.BUFFERING)
        val result = m.update(8_000, PlaybackPhase.PLAYING, "mid", 1_000.0)
        assertEquals(1_000, result.startupMs)
        assertEquals(1_000, result.rebufferMs)
        assertEquals(1, result.rebufferCount)
        assertEquals(2_000, result.playedMs)
        assertEquals(1, result.qualitySwitches)
        assertEquals(625.0, result.averageVideoKbps)
    }

    @Test fun traceReplayIsDeterministicWithOutagesAndBandwidthDrops() {
        val trace = listOf(NetworkPeriod(20_000, 8_000.0), NetworkPeriod(10_000, 500.0),
            NetworkPeriod(3_000, 0.0), NetworkPeriod(180_000, 4_000.0, 250))
        val first = TraceReplay.run(trace, ladder, ReplayPolicy.NETQ, segments = 20)
        assertEquals(first, TraceReplay.run(trace, ladder, ReplayPolicy.NETQ, segments = 20))
        assertEquals(20, first.completedSegments)
        assertTrue(first.metrics.playedMs > 0)
        assertTrue(first.metrics.downloadedBytes > 0)
        assertTrue(first.metrics.rebufferRatio in 0.0..1.0)
        assertTrue(TraceReplay.run(trace, ladder, ReplayPolicy.LAST_TRANSFER, segments = 20).completedSegments > 0)
    }

    @Test fun replayWeightsPlayedSegmentsAndDoesNotCountEndOfStreamAsAStall() {
        val replay = TraceReplay.run(listOf(NetworkPeriod(10_000, 8_000.0, 0)), ladder,
            ReplayPolicy.LAST_TRANSFER, segmentDurationMs = 1_000, segments = 2)
        assertEquals(2_000, replay.metrics.playedMs)
        assertEquals((250.0 + 4_000.0) / 2, replay.metrics.averageVideoKbps)
        assertEquals(1, replay.metrics.qualitySwitches)
        assertEquals(0, replay.metrics.rebufferCount)
    }

    @Test fun replayCountsSegmentCompletedAtExactTraceEnd() {
        val replay = TraceReplay.run(listOf(NetworkPeriod(1_000, 378.0, 0)), ladder,
            ReplayPolicy.NETQ, segmentDurationMs = 1_000, segments = 1)
        assertFalse(replay.exhaustedTrace)
        assertEquals(1, replay.completedSegments)
        assertEquals(1_000, replay.metrics.playedMs)
        assertEquals(0, replay.metrics.rebufferCount)
    }
}
