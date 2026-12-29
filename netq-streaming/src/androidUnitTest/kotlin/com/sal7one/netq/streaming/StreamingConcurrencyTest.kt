package com.sal7one.netq.streaming

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamingConcurrencyTest {
    @Test fun concurrentRecordsDecisionsAndRouteResetsAreSafe() {
        val controller = StreamingController()
        val time = AtomicLong()
        val failures = ConcurrentLinkedQueue<Throwable>()
        val workers = Executors.newFixedThreadPool(4)
        val variants = listOf(VideoVariant("low", 250.0), VideoVariant("high", 4_000.0))
        repeat(4) {
            workers.submit {
                try {
                    repeat(2_000) { i ->
                        val generation = controller.generation()
                        val at = time.incrementAndGet()
                        controller.record(MediaTransfer(125_000, 1_000, at), generation)
                        controller.select(variants, PlaybackState(time.get(), 12_000, currentVariantId = "low"))
                        if (i % 50 == 0) controller.reset()
                    }
                } catch (failure: Throwable) { failures.add(failure) }
            }
        }
        workers.shutdown()
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
        assertTrue(failures.isEmpty(), failures.joinToString())
        controller.reset()
        val at = time.incrementAndGet()
        assertTrue(controller.record(MediaTransfer(125_000, 1_000, at)))
        assertEquals(1, controller.estimate(at).sampleCount)
        assertEquals(1_000.0, controller.estimate(at).estimatedKbps!!, 1e-8)
    }
}
