package com.sal7one.netq.streaming

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StreamingAssessmentTest {
    @Test fun selectionPublishesTheSameDecisionAndResetClearsIt() {
        val controller = StreamingController()
        assertNull(controller.currentAssessment())
        controller.record(MediaTransfer(250_000, 1000, 1000))
        val decision = controller.select(listOf(VideoVariant("low", 250.0), VideoVariant("high", 1500.0)),
            PlaybackState(1000, 12_000, currentVariantId = "low"))
        val status = controller.currentAssessment()!!
        assertEquals(decision.variant, status.requestedVariant)
        assertEquals(decision.reason, status.reason)
        assertEquals(decision.estimate, status.estimate)
        assertEquals(decision.safeVideoKbps, status.safeVideoKbps)
        controller.reset()
        assertNull(controller.assessments().value)
    }

    @Test fun advisoryBudgetNeverInventsAnExactRendition() {
        val controller = StreamingController()
        controller.record(MediaTransfer(250_000, 1000, 1000))
        controller.videoBudget(PlaybackState(1000, 0, isRebuffering = true))
        assertEquals(DecisionReason.LOW_BUFFER, controller.currentAssessment()!!.reason)
        assertNull(controller.currentAssessment()!!.requestedVariant)
        controller.videoBudget(PlaybackState(20_000, 12_000))
        assertEquals(DecisionReason.STALE, controller.currentAssessment()!!.reason)
        assertNull(controller.currentAssessment()!!.estimate.estimatedKbps)
    }
}
