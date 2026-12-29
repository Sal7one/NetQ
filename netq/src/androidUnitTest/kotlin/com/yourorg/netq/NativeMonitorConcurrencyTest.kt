package com.yourorg.netq

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NativeMonitorConcurrencyTest {
  @Test fun closeCanRaceWithWritersWithoutUsingFreedHandle() {
    val executor = Executors.newFixedThreadPool(4)
    try {
      repeat(25) {
        val monitor = NativeNetworkQualityMonitor()
        val futures = (0..3).map { worker ->
          executor.submit {
            repeat(100) { index ->
              when (worker) {
                0 -> monitor.record(ThroughputSample(12_500, 1000, 1000L + index))
                1 -> monitor.hint(NetworkHint.DefaultRouteChanged(1000L + index))
                2 -> monitor.close()
                3 -> monitor.current()
              }
            }
          }
        }
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        monitor.close()
        assertFalse(monitor.record(ThroughputSample(12_500, 1000, 2000)))
        assertEquals(0, monitor.current().sampleCount)
      }
    } finally {
      executor.shutdownNow()
    }
  }
}
