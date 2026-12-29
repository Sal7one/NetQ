package com.sal7one.netq.streaming

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AvPlayerPolicyTest {
    @Test fun accessLogPairsDelayedCountersWithoutReplayingPreResetData() {
        val log = AccessLogDeltas()
        assertNull(log.update(100, 0, 1))
        assertEquals(MediaTransfer(100, 10, 2), log.update(100, 10, 2))
        assertNull(log.update(100, 20, 3))
        assertEquals(MediaTransfer(50, 10, 4), log.update(150, 20, 4))
        assertNull(log.update(250, 30, atMs = null))
        assertNull(log.update(250, 30, 5))
        assertEquals(MediaTransfer(50, 5, 6), log.update(300, 35, 6))
        assertNull(log.update(40, 2, 7))
        assertEquals(MediaTransfer(20, 2, 8), log.update(60, 4, 8))
    }

    @Test fun capCannotRiseDuringFailureOrDropJustForMissingUpgradeHeadroom() {
        val controller = StreamingController(StreamingConfig(upgradeHoldMs = 0))
        val cap = AvPlayerCap(controller)
        val state = PlaybackState(1_000, 15_000, audioKbps = 0.0)
        controller.record(MediaTransfer(1_000_000, 1_000, 1_000))
        controller.onFailure(1_000)
        assertEquals(500_000.0, cap.peakBitRate(state, enabled = true))
        controller.record(MediaTransfer(87_500, 1_000, 2_000)) // 525 kbps safe, not enough to upgrade
        assertEquals(500_000.0, cap.peakBitRate(state.copy(nowMs = 2_000), enabled = true))
    }

    @Test fun capHonorsHoldDropsImmediatelyAndLeavesStockUnrestricted() {
        val controller = StreamingController()
        val cap = AvPlayerCap(controller)
        fun peak(at: Long, enabled: Boolean = true) = cap.peakBitRate(PlaybackState(at, 15_000), enabled)
        controller.record(MediaTransfer(1_000_000, 1_000, 1_000))
        assertEquals(0.0, peak(1_000, enabled = false))
        assertNull(controller.currentAssessment())
        assertEquals(628_000.0, peak(1_000))
        assertTrue(peak(6_000) > 628_000)
        controller.record(MediaTransfer(1_000, 1_000, 7_000))
        assertEquals(128_000.0, peak(7_000))
    }

    @Test fun resumingTicksAfterExpiryRequiresANewHold() {
        val controller = StreamingController()
        val cap = AvPlayerCap(controller)
        fun peak(at: Long) = cap.peakBitRate(PlaybackState(at, 15_000), enabled = true)
        controller.record(MediaTransfer(1_000_000, 1_000, 1_000))
        assertEquals(628_000.0, peak(1_000))
        controller.record(MediaTransfer(1_000_000, 1_000, 20_000))
        assertEquals(628_000.0, peak(20_000))
        assertTrue(peak(25_000) > 628_000)
    }
}
