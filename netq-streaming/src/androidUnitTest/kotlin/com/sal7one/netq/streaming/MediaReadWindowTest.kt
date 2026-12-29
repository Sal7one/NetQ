package com.sal7one.netq.streaming

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaReadWindowTest {
    @Test fun tinyHlsResponsesDoNotSeedOrCollapseTheVideoEstimate() {
        val controller = StreamingController()
        val epoch = controller.generation()
        assertFalse(controller.recordMediaWindow(MediaTransfer(822, 39, 39, 19), epoch, 822))
        assertTrue(controller.recordMediaWindow(MediaTransfer(52_941, 51, 90, 30), epoch, 52_941))
        val before = controller.estimate(90)
        assertFalse(controller.recordMediaWindow(MediaTransfer(72, 29, 119), epoch, -1))
        assertEquals(before, controller.estimate(119))
        val slow = MediaTransfer(2_000, 1_000, 1_119, outcome = TransferOutcome.PROGRESS)
        assertFalse(controller.recordMediaWindow(slow, epoch, 2_000))
        assertFalse(controller.recordMediaWindow(slow, epoch, -1))
        assertTrue(controller.recordMediaWindow(slow, epoch, 50_000))
        assertEquals(16.0, controller.estimate(1_119).estimatedKbps!!, 1e-6)
    }

    @Test fun tinyFailuresAndProgressStillReachTheController() {
        val controller = StreamingController()
        val epoch = controller.generation()
        controller.recordMediaWindow(MediaTransfer(25, 100, 100, outcome = TransferOutcome.FAILED), epoch, 300)
        assertEquals(1, controller.estimate(100).consecutiveFailures)
        assertTrue(controller.recordMediaWindow(MediaTransfer(250, 1_200, 1_300, outcome = TransferOutcome.PROGRESS), epoch, 80_000))
        controller.recordMediaWindow(MediaTransfer(0, 0, 1_300), epoch, 80_000)
        assertEquals(0, controller.estimate(1_300).consecutiveFailures)
        controller.reset()
        assertFalse(controller.recordMediaWindow(MediaTransfer(10_000, 100, 1_400), epoch, 10_000))
    }

    @Test fun delayedFirstReadDoesNotFabricateOneMillisecondOfBodyTime() {
        val window = MediaReadWindow(100)
        val first = window.read(12_500, 1_100)!!
        assertEquals(MediaTransfer(12_500, 1_000, 1_100, outcome = TransferOutcome.PROGRESS), first)
        val controller = StreamingController()
        assertTrue(controller.record(first))
        assertEquals(100.0, controller.estimate(1_100).estimatedKbps!!, 1e-6)
        assertFalse(controller.record(window.finish(1_100, 12_500, ended = true, failed = false)))
        assertEquals(1, controller.estimate(1_100).sampleCount)
    }

    @Test fun onlyFirstWindowIncludesLatencyAndCompletionOnlyReportsRemainingBytes() {
        val window = MediaReadWindow(0)
        assertNull(window.read(100, 100))
        assertEquals(MediaTransfer(1_000, 1_000, 1_000, 100, outcome = TransferOutcome.PROGRESS),
            window.read(900, 1_000))
        assertNull(window.read(300, 1_250))
        assertEquals(MediaTransfer(300, 250, 1_250), window.finish(1_250, 1_300, ended = false, failed = false))
    }

    @Test fun truncatedEofFailsButClosingEarlyIsCancellation() {
        fun outcome(ended: Boolean, expected: Long) = MediaReadWindow(10).apply { read(50, 20) }
            .finish(30, expected, ended, failed = false).outcome
        assertEquals(TransferOutcome.FAILED, outcome(ended = true, expected = 100))
        assertEquals(TransferOutcome.CANCELLED, outcome(ended = false, expected = 100))
        assertEquals(TransferOutcome.SUCCESS, outcome(ended = true, expected = -1))
    }

    @Test fun zeroElapsedTimeIsNotCapacityEvidence() {
        val window = MediaReadWindow(10)
        window.read(2_000, 10)
        val transfer = window.finish(10, 2_000, ended = true, failed = false)
        assertEquals(2_000, transfer.bytes)
        assertFalse(StreamingController().record(transfer))
    }
}
