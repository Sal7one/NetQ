package com.yourorg.netq

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JniReportTest {
    @Test fun reportFactoryPreservesWideValuesNullAndRejectedSamples() {
        val at = 1_750_000_000_000L
        NativeNetworkQualityMonitor().use { monitor ->
            assertNull(monitor.current().estimatedKbps)
            val bytes = 5_000_000_000L
            assertTrue(monitor.record(ThroughputSample(bytes, 1_000, at)))
            val first = monitor.current()
            assertEquals(ConnectionQuality.UNKNOWN, first.quality)
            assertEquals(bytes * 8.0 / 1_000, first.estimatedKbps)
            assertEquals(at, first.lastUpdatedAtMillis)
            assertFalse(monitor.record(ThroughputSample(1, 1_000, at + 1)))
            assertSame(first, monitor.current())
            monitor.hint(NetworkHint.LinkDownstreamKbps(10_000, at + 2))
            assertTrue(monitor.current().confidence > first.confidence)
            monitor.hint(NetworkHint.DefaultRouteChanged(at + 3))
            assertEquals(QualityReport(ConnectionQuality.UNKNOWN, null, 0.0, 0.0, 0, at + 3), monitor.current())
        }
    }

    @Test fun concurrentReceiversShareOnlyMethodMetadata() {
        val bands = mapOf(100 to ConnectionQuality.POOR, 150 to ConnectionQuality.MODERATE,
            550 to ConnectionQuality.GOOD, 2_000 to ConnectionQuality.EXCELLENT)
        val pool = Executors.newFixedThreadPool(bands.size)
        val start = CountDownLatch(1)
        try {
            val results = bands.map { (rate, band) ->
                pool.submit {
                    start.await()
                    repeat(20) {
                        NativeNetworkQualityMonitor().use { monitor ->
                            repeat(4) { index ->
                                assertTrue(monitor.record(ThroughputSample(rate * 125L, 1_000, 1_000L * (index + 1))))
                            }
                            val report = monitor.current()
                            assertEquals(band, report.quality)
                            assertEquals(rate.toDouble(), report.estimatedKbps)
                            assertEquals(4, report.sampleCount)
                            assertEquals(1.0, report.stability)
                        }
                    }
                }
            }
            start.countDown()
            results.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
