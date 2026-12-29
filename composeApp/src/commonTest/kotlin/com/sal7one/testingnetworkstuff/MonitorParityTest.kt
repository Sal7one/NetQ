package com.sal7one.testingnetworkstuff

import com.yourorg.netq.NativeNetworkQualityMonitor
import com.yourorg.netq.NativeMonitorConfig
import com.yourorg.netq.nativeQualityObserver
import com.yourorg.netq.nonnative.kotlinQualityObserver
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.ObservationResult
import com.yourorg.netq.asQualityBackend
import com.yourorg.netq.NetworkHint
import com.yourorg.netq.ThroughputSample
import com.yourorg.netq.nonnative.PureKotlinNetworkQualityMonitor
import com.yourorg.netq.nonnative.asQualityBackend as asKotlinBackend
import com.yourorg.netq.nonnative.NetqConfig
import com.yourorg.netq.nonnative.NetqSamplingConfig
import com.yourorg.netq.nonnative.NetqThresholds
import com.yourorg.netq.nonnative.NetqEstimatorConfig
import com.yourorg.netq.nonnative.NetqHysteresisConfig
import com.yourorg.netq.nonnative.NetqClassifierConfig
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.ObserverConfig
import com.sal7one.netq.observer.TransferOutcome
import com.yourorg.netq.nonnative.NetworkHint as KotlinHint
import com.yourorg.netq.nonnative.ThroughputSample as KotlinSample
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect

class MonitorParityTest {
    @Test fun observerFactoriesOwnIndependentMonitors() {
        val config = ObserverConfig(refreshIntervalMillis = 0)
        val kotlin = kotlinQualityObserver(config)
        val native = nativeQualityObserver(config)
        try {
            repeat(3) {
                for (observer in listOf(kotlin, native)) {
                    assertEquals(ObservationResult.ACCEPTED, observer.recordTransfer(observer.beginTransfer(), 18_750, 1000))
                }
            }
            assertEquals(NetworkQuality.MODERATE, kotlin.currentQuality())
            assertEquals(kotlin.currentQuality(), native.currentQuality())
            native.close()
            assertEquals(NetworkQuality.UNKNOWN, native.currentQuality())
            assertEquals(NetworkQuality.MODERATE, kotlin.currentQuality())
        } finally {
            kotlin.close()
            native.close()
        }
    }

    @Test fun nativeConfigurationAcceptsExplicitSlowTransferPolicy() {
        NativeNetworkQualityMonitor(NativeMonitorConfig(minBytesPerSample = 1, minDurationMillis = 1,
            maxDurationMillis = 60_000, minKbps = 0.0)).use { monitor ->
            repeat(3) { assertTrue(monitor.record(ThroughputSample(625, 1000, 1000L + it))) }
            assertEquals("POOR", monitor.current().quality.name)
            assertEquals(5.0, monitor.current().estimatedKbps!!, 1e-10)
        }
    }

    @Test fun configurableNativeAndKotlinPoliciesRemainEquivalent() {
        val config = NativeMonitorConfig(poorMaxKbps = 300, moderateMaxKbps = 1200, goodMaxKbps = 4000,
            minBytesPerSample = 1, minDurationMillis = 1, maxDurationMillis = 60_000, minKbps = 0.0,
            decayConstant = 0.2, hysteresisPercent = 10.0, samplesToConfirmChange = 3)
        val kotlinConfig = NetqConfig(NetqThresholds(300, 1200, 4000), NetqSamplingConfig(1, 1, 60_000, 0.0),
            NetqEstimatorConfig(0.2), NetqHysteresisConfig(10.0), NetqClassifierConfig(3))
        NativeNetworkQualityMonitor(config).use { native ->
            PureKotlinNetworkQualityMonitor(kotlinConfig).use { kotlin ->
                native.hint(NetworkHint.DefaultRouteChanged(1000))
                kotlin.hint(KotlinHint.DefaultRouteChanged(1000))
                val random = Random(53)
                repeat(5000) { index ->
                    val bytes = random.nextLong(0, 10_000_000)
                    val duration = random.nextLong(0, 60_001)
                    val at = 1000L + index
                    assertEquals(native.record(ThroughputSample(bytes, duration, at)),
                        kotlin.record(KotlinSample(bytes, duration, at)))
                    val a = native.current()
                    val b = kotlin.current()
                    assertEquals(a.quality.name, b.quality.name)
                    assertEquals(a.sampleCount, b.sampleCount)
                    if (a.estimatedKbps == null) assertEquals(null, b.estimatedKbps)
                    else assertEquals(a.estimatedKbps!!, b.estimatedKbps!!, a.estimatedKbps!! * 1e-10)
                }
            }
        }
    }

    @Test fun observerBackendBindingsHaveEquivalentFreshnessAndRouteBehavior() {
        var time = 1000L
        val config = ObserverConfig(staleAfterMillis = 500, refreshIntervalMillis = 0)
        NetworkQualityObserver(NativeNetworkQualityMonitor().asQualityBackend(), config, { time }).use { a ->
            NetworkQualityObserver(PureKotlinNetworkQualityMonitor().asKotlinBackend(), config, { time }).use { b ->
                val random = Random(17)
                repeat(2000) { index ->
                    val ta = a.beginTransfer()
                    val tb = b.beginTransfer()
                    time += random.nextLong(1, 700)
                    if (index % 37 == 0) { a.routeChanged(); b.routeChanged() }
                    val bytes = random.nextLong(1, 100_000)
                    val outcome = if (index % 19 == 0) TransferOutcome.FAILED else TransferOutcome.SUCCESS
                    assertEquals(a.recordTransfer(ta, bytes, 1000, outcome), b.recordTransfer(tb, bytes, 1000, outcome))
                    assertEquals(a.currentQuality(), b.currentQuality())
                    assertEquals(a.current().freshness, b.current().freshness)
                    assertEquals(a.current().sampleCount, b.current().sampleCount)
                    assertEquals(a.current().lastAcceptedAtMillis, b.current().lastAcceptedAtMillis)
                }
            }
        }
    }

    @Test fun nativeCloseIsIdempotentAndIgnoresLaterWrites() {
        val monitor = NativeNetworkQualityMonitor()
        assertTrue(monitor.record(ThroughputSample(12_500, 1000, 1000)))
        monitor.close()
        monitor.close()
        monitor.reset()
        monitor.hint(NetworkHint.DefaultRouteChanged(2000))
        assertFalse(monitor.record(ThroughputSample(12_500, 1000, 2000)))
        assertEquals(0, monitor.current().sampleCount)
        assertEquals(null, monitor.current().estimatedKbps)
    }

    @Test fun nativeCollectorCanReenterWithoutDeadlocking() = runBlocking<Unit> {
        NativeNetworkQualityMonitor().use { monitor ->
            val collector = launch(Dispatchers.Unconfined) {
                monitor.updates().collect { report ->
                    if (report.sampleCount == 1) monitor.hint(NetworkHint.DefaultRouteChanged(2000))
                }
            }
            assertTrue(monitor.record(ThroughputSample(12_500, 1000, 1000)))
            assertEquals(0, monitor.current().sampleCount)
            collector.cancelAndJoin()
        }
    }

    @Test fun identicalEventsProduceEquivalentReports() {
        NativeNetworkQualityMonitor().use { native ->
            PureKotlinNetworkQualityMonitor().use { kotlin ->
                val random = Random(42)
                var at = 100_000L
                repeat(10_000) { index ->
                    at += random.nextLong(1, 500)
                    when {
                        index % 137 == 0 -> {
                            native.hint(NetworkHint.DefaultRouteChanged(at))
                            kotlin.hint(KotlinHint.DefaultRouteChanged(at))
                        }
                        index % 11 == 0 -> {
                            val kbps = random.nextInt(0, 100_000)
                            native.hint(NetworkHint.LinkDownstreamKbps(kbps, at))
                            kotlin.hint(KotlinHint.LinkDownstreamKbps(kbps, at))
                        }
                        else -> {
                            val bytes = random.nextLong(0, 50_000_000)
                            val duration = random.nextLong(0, 35_000)
                            val time = when {
                                index % 97 == 0 -> -1L
                                index % 89 == 0 -> at - 31_000
                                else -> at
                            }
                            assertEquals(
                                native.record(ThroughputSample(bytes, duration, time)),
                                kotlin.record(KotlinSample(bytes, duration, time)),
                                "Acceptance at event $index",
                            )
                        }
                    }
                    val a = native.current()
                    val b = kotlin.current()
                    assertEquals(a.quality.name, b.quality.name, "Quality at event $index")
                    assertEquals(a.sampleCount, b.sampleCount)
                    assertEquals(a.lastUpdatedAtMillis, b.lastUpdatedAtMillis)
                    assertEquals(a.confidence, b.confidence, 1e-10)
                    assertEquals(a.stability, b.stability, 1e-10)
                    val estimate = a.estimatedKbps
                    if (estimate == null) assertEquals(null, b.estimatedKbps)
                    else assertTrue(abs(estimate - b.estimatedKbps!!) <= abs(estimate) * 1e-10)
                }
            }
        }
    }
}
