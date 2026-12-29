package com.yourorg.netq.nonnative

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect

class MonitorRegressionTest {
  private fun monitor(confirm: Int = 1) = PureKotlinNetworkQualityMonitor(
    NetqConfig.defaults().copy(
      estimator = NetqEstimatorConfig(0.9),
      hysteresis = NetqHysteresisConfig(0.0),
      classifier = NetqClassifierConfig(confirm),
    ),
    nowMillisProvider = { 100_000L },
  )

  private fun sample(kbps: Int, at: Long) = ThroughputSample(kbps * 125L, 1000, at)

  @Test fun constantRatesAtBandBoundariesEnterTheHigherBand() {
    for ((rate, expected) in listOf(150 to ConnectionQuality.MODERATE,
      550 to ConnectionQuality.GOOD, 2000 to ConnectionQuality.EXCELLENT)) {
      PureKotlinNetworkQualityMonitor().use { m ->
        repeat(3) { assertTrue(m.record(sample(rate, 1000L + it))) }
        assertEquals(expected, m.current().quality, "rate=$rate")
      }
    }
  }

  @Test fun oneConfirmationMeansOneSample() {
    monitor().use { m ->
      repeat(3) { assertTrue(m.record(sample(100, 1000L + it))) }
      assertEquals(ConnectionQuality.POOR, m.current().quality)
      assertTrue(m.record(sample(10_000, 2000)))
      assertEquals(ConnectionQuality.EXCELLENT, m.current().quality)
    }
  }

  @Test fun hintsDoNotConfirmTransitions() {
    monitor(confirm = 3).use { m ->
      repeat(3) { m.record(sample(100, 1000L + it)) }
      m.record(sample(10_000, 2000))
      repeat(50) { m.hint(NetworkHint.LinkDownstreamKbps(10_000, 2000L + it)) }
      assertEquals(ConnectionQuality.POOR, m.current().quality)
      assertEquals(4, m.current().sampleCount)
      m.record(sample(10_000, 2100))
      assertEquals(ConnectionQuality.POOR, m.current().quality)
      m.record(sample(10_000, 2200))
      assertEquals(ConnectionQuality.EXCELLENT, m.current().quality)
    }
  }

  @Test fun multiBandChangesCrossTheTargetEntryBoundary() {
    PureKotlinNetworkQualityMonitor(NetqConfig.defaults().copy(
      estimator = NetqEstimatorConfig(0.9999),
      classifier = NetqClassifierConfig(1),
    )).use { m ->
      repeat(3) { m.record(sample(5000, 1000L + it)) }
      assertEquals(ConnectionQuality.EXCELLENT, m.current().quality)
      m.record(sample(149, 2000))
      assertEquals(ConnectionQuality.EXCELLENT, m.current().quality)
      m.record(sample(110, 2100))
      assertEquals(ConnectionQuality.POOR, m.current().quality)
      m.record(sample(2499, 2200))
      assertEquals(ConnectionQuality.POOR, m.current().quality)
      m.record(sample(2501, 2300))
      assertEquals(ConnectionQuality.EXCELLENT, m.current().quality)
    }
  }

  @Test fun invalidOldSamplesDoNotResetAndLargeRollbackDoes() {
    monitor().use { m ->
      repeat(5) { m.record(sample(100, 100_000L + it)) }
      assertFalse(m.record(ThroughputSample(0, 1000, 1)))
      assertFalse(m.record(sample(100, -1)))
      assertFalse(m.record(ThroughputSample(12_500, 0, 1)))
      assertEquals(5, m.current().sampleCount)
      m.record(sample(100, 99_000))
      assertEquals(100_004L, m.current().lastUpdatedAtMillis)
      m.record(sample(100, 1))
      assertEquals(1, m.current().sampleCount)
      assertEquals(1L, m.current().lastUpdatedAtMillis)
      assertEquals(ConnectionQuality.UNKNOWN, m.current().quality)
    }
  }

  @Test fun ringWrapRetainsStableValues() {
    monitor().use { m ->
      repeat(100) { m.record(sample(100, 1000L + it)) }
      assertEquals(1.0, m.current().stability, 1e-12)
      assertEquals(1.0, m.current().confidence, 1e-12)
    }
  }

  @Test fun resetAndCloseArePredictable() {
    val m = monitor()
    assertEquals(100_000L, m.current().lastUpdatedAtMillis)
    m.record(sample(100, 1000))
    m.hint(NetworkHint.DefaultRouteChanged(3000))
    assertEquals(3000L, m.current().lastUpdatedAtMillis)
    assertEquals(0, m.current().sampleCount)
    m.reset()
    assertEquals(100_000L, m.current().lastUpdatedAtMillis)
    m.close()
    m.close()
    assertFalse(m.record(sample(100, 1001)))
    m.hint(NetworkHint.LinkDownstreamKbps(10_000, 2000))
    assertEquals(0, m.current().sampleCount)
    assertEquals(null, m.current().estimatedKbps)
  }

  @Test fun configRejectsNonFiniteAndInvalidValues() {
    for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0)) {
      assertFailsWith<IllegalArgumentException> {
        PureKotlinNetworkQualityMonitor(NetqConfig.defaults().copy(
          sampling = NetqSamplingConfig(minKbps = value),
        ))
      }
    }
    assertFailsWith<IllegalArgumentException> {
      PureKotlinNetworkQualityMonitor(NetqConfig.defaults().copy(
        classifier = NetqClassifierConfig(0),
      ))
    }
  }

  @Test fun updateCollectorMayResetMonitorSynchronously() = runBlocking<Unit> {
    monitor().use { m ->
      val collector = launch(Dispatchers.Unconfined) {
        m.updates().collect { report ->
          if (report.sampleCount == 1) m.hint(NetworkHint.DefaultRouteChanged(2000))
        }
      }
      assertTrue(m.record(sample(100, 1000)))
      assertEquals(0, m.current().sampleCount)
      collector.cancelAndJoin()
    }
  }

  @Test fun rollbackCannotPublishASampleAfterCollectorClosesMonitor() = runBlocking<Unit> {
    monitor().use { m ->
      m.record(sample(100, 100_000))
      val collector = launch(Dispatchers.Unconfined) {
        m.updates().collect { if (it.lastUpdatedAtMillis == 1L) m.close() }
      }
      assertTrue(m.record(sample(100, 1)))
      assertFalse(m.record(sample(100, 2)))
      assertEquals(0, m.current().sampleCount)
      collector.cancelAndJoin()
    }
  }
}
