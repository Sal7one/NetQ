package com.yourorg.netq.nonnative

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeNetworkQualityMonitorTest {
  @Test
  fun classifiesFromSamplesAndSupportsReset() {
    val monitor = NativeNetworkQualityMonitor(
      config = NetqConfig.defaults().copy(
        sampling = NetqSamplingConfig(
          minBytesPerSample = 1,
          minDurationMs = 1,
          maxDurationMs = 60_000,
          minKbps = 1.0,
        ),
        estimator = NetqEstimatorConfig(decayConstant = 0.9),
        hysteresis = NetqHysteresisConfig(hysteresisPercent = 0.0),
        classifier = NetqClassifierConfig(samplesToConfirmChange = 1),
      )
    )

    repeat(3) { i ->
      assertTrue(monitor.record(sampleAt(kbps = 100, atMillis = 1_000L + i)))
    }
    assertEquals(ConnectionQuality.POOR, monitor.current().quality)

    assertTrue(monitor.record(sampleAt(kbps = 5_000, atMillis = 2_000L)))
    assertTrue(monitor.record(sampleAt(kbps = 5_000, atMillis = 2_001L)))
    assertEquals(ConnectionQuality.EXCELLENT, monitor.current().quality)
    assertNotNull(monitor.current().estimatedKbps)

    monitor.hint(NetworkHint.DefaultRouteChanged(atMillis = 2_100L))
    val afterReset = monitor.current()
    assertEquals(ConnectionQuality.UNKNOWN, afterReset.quality)
    assertEquals(0, afterReset.sampleCount)
    assertEquals(null, afterReset.estimatedKbps)
  }

  private fun sampleAt(kbps: Int, atMillis: Long): ThroughputSample {
    val durationMs = 1_000L
    val bytes = ((kbps.toLong() * durationMs) / 8L).coerceAtLeast(1L)
    return ThroughputSample(
      bytes = bytes,
      durationMillis = durationMs,
      atMillis = atMillis,
    )
  }
}
