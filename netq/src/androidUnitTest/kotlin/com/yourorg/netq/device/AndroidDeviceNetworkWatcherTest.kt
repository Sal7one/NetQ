package com.yourorg.netq.device

import com.sal7one.netq.observer.AssessmentReason
import com.sal7one.netq.observer.BackendReport
import com.sal7one.netq.observer.EvidenceFreshness
import com.sal7one.netq.observer.InternetValidation
import com.sal7one.netq.observer.NetworkConnectivity
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkTransport
import com.sal7one.netq.observer.ObservationResult
import com.sal7one.netq.observer.QualityBackend
import com.sal7one.netq.observer.RouteAvailability
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidDeviceNetworkWatcherTest {
    private class Fixture(pollingDispatcher: CoroutineDispatcher? = null) {
        var now = 1000L
        var reads = 0
        var resets = 0
        var nativeCloses = 0
        var unregisters = 0
        var samples = 0
        var snapshots = 0
        var received = 0L
        var throwRead = false
        var throwRegister = false
        var initialRoute: DeviceRoute? = null
        var next = CounterWindow(DeviceTrafficStatus.BASELINE, now)
        lateinit var route: (DeviceRoute) -> Unit
        val backend = object : QualityBackend {
            override fun accepts(bytes: Long, durationMillis: Long) = bytes >= 8000 && durationMillis in 50..30000
            override fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean {
                if (!accepts(bytes, durationMillis)) return false
                samples++
                received += bytes
                return true
            }
            override fun current(): BackendReport {
                snapshots++
                return BackendReport(if (samples >= 3) NetworkQuality.GOOD else NetworkQuality.UNKNOWN,
                    if (samples > 0) 1000.0 else null, samples)
            }
            override fun reset(atMillis: Long) { samples = 0; received = 0 }
            override fun close() { samples = 0 }
        }
        val counters = object : TrafficCounters {
            override fun read(): CounterWindow {
                check(nativeCloses == 0)
                reads++
                if (throwRead) error("Test failure")
                return next
            }
            override fun reset() { resets++ }
            override fun close() { nativeCloses++ }
        }
        val watcher = AndroidDeviceNetworkWatcher(DeviceWatcherConfig(), DeviceWatcherResources(
            backend, counters, { now }, { listener ->
                if (throwRegister) error("Registration failure")
                route = listener
                initialRoute?.let(listener)
                AutoCloseable { unregisters++ }
            },
            automaticPolling = pollingDispatcher != null,
            pollingDispatcher = pollingDispatcher ?: Dispatchers.Default,
        ))
        fun read(status: DeviceTrafficStatus = DeviceTrafficStatus.ACTIVE, rx: Long = 125_000, tx: Long = 6250, duration: Long = 1000) {
            now += duration
            next = CounterWindow(status, now, duration, rx, tx)
            watcher.poll()
        }
    }

    @Test fun collectorCanCloseBeforeRegistration() = runBlocking {
        val f = Fixture()
        launch(Dispatchers.Unconfined) {
            f.watcher.reports().first { it.status == DeviceTrafficStatus.STARTING }
            f.watcher.close()
        }
        f.throwRegister = true
        assertFalse(f.watcher.start())
        assertEquals(DeviceTrafficStatus.CLOSED, f.watcher.current().status)
    }

    @Test fun stopDuringInitialRouteNotificationReleasesPendingRegistration() = runBlocking {
        val f = Fixture()
        f.initialRoute = DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE)
        launch(Dispatchers.Unconfined) {
            f.watcher.reports().first { it.status == DeviceTrafficStatus.BASELINE }
            f.watcher.stop()
        }
        assertFalse(f.watcher.start())
        assertEquals(1, f.unregisters)
        assertEquals(DeviceTrafficStatus.STOPPED, f.watcher.current().status)
        assertTrue(f.watcher.start())
        f.watcher.close()
        assertEquals(2, f.unregisters)
    }

    @Test fun noPollingUntilStartedAndStartStopAreIdempotent() {
        val f = Fixture()
        f.watcher.poll()
        assertEquals(0, f.reads)
        assertTrue(f.watcher.start())
        assertTrue(f.watcher.start())
        f.read()
        assertEquals(1, f.samples)
        f.watcher.stop()
        f.watcher.stop()
        f.watcher.poll()
        assertEquals(1, f.reads)
        assertEquals(1, f.unregisters)
        assertEquals(NetworkQuality.UNKNOWN, f.watcher.currentQuality())
        assertTrue(f.watcher.start())
        assertEquals(0, f.samples)
        f.watcher.close()
        assertEquals(2, f.unregisters)
    }

    @Test fun receiveAndSendAreSeparateAndNoDoubleCounting() {
        val f = Fixture()
        f.watcher.start()
        val before = f.snapshots
        repeat(3) { f.read() }
        assertEquals(before + 3, f.snapshots)
        assertEquals(375_000L, f.received)
        assertEquals(1000.0, f.watcher.current().observedDownloadKbps)
        assertEquals(50.0, f.watcher.current().observedUploadKbps)
        assertEquals(NetworkQuality.GOOD, f.watcher.currentQuality())
        f.watcher.close()
    }

    @Test fun idleAndUploadOnlyNeverClaimPoorDownloadsAndEvidenceExpires() {
        val f = Fixture()
        f.watcher.start()
        repeat(3) { f.read() }
        f.read(DeviceTrafficStatus.IDLE, 0, 0)
        assertEquals(0.0, f.watcher.current().observedDownloadKbps)
        assertEquals(NetworkQuality.GOOD, f.watcher.currentQuality())
        f.now += 16_000
        f.read(rx = 0, tx = 125_000)
        assertEquals(3, f.samples)
        assertEquals(NetworkQuality.UNKNOWN, f.watcher.currentQuality())
        assertEquals(EvidenceFreshness.STALE, f.watcher.current().assessment.freshness)
        f.watcher.close()
    }

    @Test fun unsupportedResetAndGapsClearEvidenceNotProduceHugeRates() {
        val f = Fixture()
        f.watcher.start()
        listOf(DeviceTrafficStatus.UNSUPPORTED, DeviceTrafficStatus.COUNTER_RESET,
            DeviceTrafficStatus.CLOCK_RESET, DeviceTrafficStatus.SAMPLING_GAP).forEach { status ->
            repeat(3) { f.read() }
            f.read(status)
            assertEquals(0, f.samples)
            assertEquals(NetworkQuality.UNKNOWN, f.watcher.currentQuality())
            assertEquals(null, f.watcher.current().observedDownloadKbps)
        }
        f.watcher.close()
    }

    @Test fun initialPositiveCapabilitiesAndLinkHintsPreserveSameRouteWindows() {
        val f = Fixture()
        f.watcher.start()
        val available = DeviceRoute("wifi", RouteAvailability.HAS_DEFAULT_ROUTE)
        f.route(available)
        repeat(3) { f.read() }
        assertEquals(NetworkConnectivity.CONNECTED, f.watcher.currentConnectivity())
        val resets = f.resets
        val wifi = available.copy(validation = InternetValidation.VALIDATED, transport = NetworkTransport.WIFI,
            downstreamKbps = 100_000, upstreamKbps = 50_000, metered = false, vpn = false)
        f.route(wifi)
        f.route(wifi.copy(downstreamKbps = 10_000, metered = true))
        assertEquals(resets, f.resets)
        assertEquals(3, f.samples)
        assertEquals(NetworkConnectivity.VALIDATED, f.watcher.currentConnectivity())
        assertEquals(NetworkTransport.WIFI, f.watcher.current().assessment.transport)
        assertEquals(true, f.watcher.current().isMetered)
        assertEquals(10_000, f.watcher.current().linkDownstreamHintKbps)
        assertEquals(1000.0, f.watcher.current().assessment.estimatedKbps)
        assertEquals(DeviceTrafficStatus.ACTIVE, f.watcher.current().status)
        f.watcher.close()
    }

    @Test fun limitedValidationKeepsRawTrafficButClearsWindowsAndHistoryThroughRecovery() {
        val f = Fixture()
        val wifi = DeviceRoute("wifi", RouteAvailability.HAS_DEFAULT_ROUTE, InternetValidation.VALIDATED,
            transport = NetworkTransport.WIFI)
        f.initialRoute = wifi
        f.watcher.start()
        repeat(3) { f.read() }
        assertEquals(NetworkQuality.GOOD, f.watcher.currentQuality())
        val limited = listOf(
            InternetValidation.NOT_VALIDATED to NetworkConnectivity.UNVALIDATED,
            InternetValidation.CAPTIVE_PORTAL to NetworkConnectivity.CAPTIVE_PORTAL,
            InternetValidation.SUSPENDED to NetworkConnectivity.SUSPENDED,
        )
        for ((validation, connectivity) in limited) {
            val resets = f.resets
            f.route(wifi.copy(validation = validation))
            assertEquals(resets + 1, f.resets)
            assertEquals(connectivity, f.watcher.currentConnectivity())
            assertEquals(DeviceTrafficStatus.BASELINE, f.watcher.current().status)
            assertEquals(null, f.watcher.current().receivedBytes)
            assertEquals(null, f.watcher.current().assessment.lastAcceptedAtMillis)
            f.read()
            val report = f.watcher.current()
            assertEquals(1000.0, report.observedDownloadKbps)
            assertEquals(50.0, report.observedUploadKbps)
            assertEquals(AssessmentReason.LIMITED_ROUTE, report.assessment.reason)
            assertEquals(ObservationResult.REJECTED, report.assessment.lastTransferResult)
            assertEquals(NetworkQuality.UNKNOWN, report.assessment.quality)
            assertEquals(null, report.assessment.estimatedKbps)
            assertEquals(0, f.samples)
        }
        val resets = f.resets
        f.route(wifi)
        assertEquals(resets + 1, f.resets)
        assertEquals(null, f.watcher.current().observedDownloadKbps)
        f.read()
        assertEquals(1, f.samples)
        assertEquals(NetworkQuality.UNKNOWN, f.watcher.currentQuality())
        f.watcher.close()
    }

    @Test fun firstLimitedCapabilitiesDiscardAnUnmeasuredCounterBaseline() {
        val f = Fixture()
        val pending = DeviceRoute("wifi", RouteAvailability.HAS_DEFAULT_ROUTE)
        f.initialRoute = pending
        f.watcher.start()
        f.watcher.poll()
        assertEquals(f.now, f.watcher.current().sampledAtElapsedRealtimeMillis)
        val resets = f.resets
        f.route(pending.copy(validation = InternetValidation.CAPTIVE_PORTAL, transport = NetworkTransport.WIFI))
        assertEquals(resets + 1, f.resets)
        assertEquals(null, f.watcher.current().sampledAtElapsedRealtimeMillis)
        assertEquals(NetworkConnectivity.CAPTIVE_PORTAL, f.watcher.currentConnectivity())
        f.watcher.close()
    }

    @Test fun lossOfValidationTransportChangesAndHandoversInvalidateTheWindow() {
        val f = Fixture()
        val wifi = DeviceRoute("a", RouteAvailability.HAS_DEFAULT_ROUTE, InternetValidation.VALIDATED,
            transport = NetworkTransport.WIFI)
        f.initialRoute = wifi
        f.watcher.start()
        for (next in listOf(
            wifi.copy(validation = InternetValidation.UNKNOWN),
            wifi.copy(transport = NetworkTransport.CELLULAR),
            wifi.copy(transport = NetworkTransport.UNKNOWN),
            wifi.copy(identity = "b"),
        )) {
            f.read()
            val resets = f.resets
            f.route(next)
            assertEquals(resets + 1, f.resets)
            assertEquals(0, f.samples)
            assertEquals(next.transport, f.watcher.current().assessment.transport)
            assertEquals(DeviceTrafficStatus.BASELINE, f.watcher.current().status)
            assertEquals(null, f.watcher.current().observedDownloadKbps)
        }
        f.watcher.close()
    }

    @Test fun noDefaultRouteSkipsManualReadsAndReportsConnectivityBeforeTraffic() = runBlocking {
        val f = Fixture()
        val offline = DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE)
        val online = DeviceRoute("wifi", RouteAvailability.HAS_DEFAULT_ROUTE, InternetValidation.VALIDATED,
            transport = NetworkTransport.WIFI)
        f.initialRoute = offline
        val changes = mutableListOf<NetworkConnectivity>()
        val collector = launch(Dispatchers.Unconfined) { f.watcher.connectivityChanges().toList(changes) }
        assertTrue(f.watcher.start())
        f.read()
        assertEquals(0, f.reads)
        f.route(online)
        assertEquals(0, f.reads)
        repeat(3) { f.read() }
        assertEquals(NetworkQuality.GOOD, f.watcher.currentQuality())
        f.route(offline)
        f.read()
        assertEquals(3, f.reads)
        assertEquals(0, f.samples)
        val report = f.watcher.current()
        assertEquals(AssessmentReason.NO_ROUTE, report.assessment.reason)
        assertEquals(NetworkTransport.UNKNOWN, report.assessment.transport)
        assertEquals(null, report.sampledAtElapsedRealtimeMillis)
        assertEquals(null, report.observedDownloadKbps)
        f.route(online)
        f.read()
        assertEquals(1, f.samples)
        f.watcher.close()
        collector.cancel()
        assertEquals(listOf(NetworkConnectivity.UNKNOWN, NetworkConnectivity.OFFLINE,
            NetworkConnectivity.VALIDATED, NetworkConnectivity.OFFLINE, NetworkConnectivity.VALIDATED,
            NetworkConnectivity.UNKNOWN), changes)
    }

    @Test fun automaticPollingSleepsOfflineAndCancelsPendingReadsOnLossOrClose() {
        val queue = ConcurrentLinkedQueue<Runnable>()
        val f = Fixture(Executor { queue.add(it) }.asCoroutineDispatcher())
        val offline = DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE)
        val online = DeviceRoute("wifi", RouteAvailability.HAS_DEFAULT_ROUTE)
        f.initialRoute = offline
        try {
            assertTrue(f.watcher.start())
            assertTrue(queue.isEmpty())
            f.route(online)
            f.route(online.copy(validation = InternetValidation.VALIDATED))
            assertEquals(1, queue.size)
            f.route(offline)
            queue.remove().run()
            assertEquals(0, f.reads)
            assertTrue(queue.isEmpty())
            f.route(online)
            queue.remove().run()
            assertEquals(1, f.reads)
            assertEquals(f.now, f.watcher.current().sampledAtElapsedRealtimeMillis)
            f.route(offline)
            f.route(online)
            f.watcher.close()
            while (queue.isNotEmpty()) queue.remove().run()
            assertEquals(1, f.reads)
            assertEquals(1, f.unregisters)
        } finally { f.watcher.close() }
    }

    @Test fun initialSnapshotSurvivesAvailabilityAndBlockedRouteRecoversWithLatestCapabilities() {
        val reports = mutableListOf<DeviceRoute>()
        val events = DeviceRouteEvents { reports.add(it) }
        val wifi = DeviceRoute("a", RouteAvailability.HAS_DEFAULT_ROUTE, InternetValidation.VALIDATED,
            transport = NetworkTransport.WIFI)
        val offline = DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE)
        val changed = wifi.copy(validation = InternetValidation.CAPTIVE_PORTAL)
        events.available(wifi)
        events.available(DeviceRoute("a", RouteAvailability.HAS_DEFAULT_ROUTE))
        events.blocked("a", true)
        events.capabilities(changed)
        events.blocked("a", false)
        assertEquals(listOf(wifi, offline, changed), reports)

        val cellular = wifi.copy(identity = "b", transport = NetworkTransport.CELLULAR)
        events.available(cellular)
        events.lost("a")
        events.blocked("a", true)
        events.capabilities(wifi)
        events.lost("b")
        events.capabilities(cellular)
        assertEquals(listOf(wifi, offline, changed, cellular, offline), reports)
    }

    @Test fun lateRouteCallbacksFromStoppedSessionAreIgnored() {
        val f = Fixture()
        f.watcher.start()
        val old = f.route
        f.watcher.stop()
        f.watcher.start()
        repeat(3) { f.read() }
        old(DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE))
        assertEquals(3, f.samples)
        f.watcher.close()
        f.route(DeviceRoute("late", RouteAvailability.HAS_DEFAULT_ROUTE))
        assertEquals(DeviceTrafficStatus.CLOSED, f.watcher.current().status)
    }

    @Test fun errorsAreVisibleAndRetryDoesNotReuseHistory() {
        val f = Fixture()
        f.throwRegister = true
        assertFalse(f.watcher.start())
        assertEquals(DeviceTrafficStatus.ERROR, f.watcher.current().status)
        f.throwRegister = false
        assertTrue(f.watcher.start())
        repeat(3) { f.read() }
        f.throwRead = true
        f.read()
        assertEquals(DeviceTrafficStatus.ERROR, f.watcher.current().status)
        assertEquals(0, f.samples)
        f.throwRead = false
        f.read()
        assertEquals(1, f.samples)
        f.watcher.close()
    }

    @Test fun closeCanRaceWithReadersWithoutReusingNativeHandles() {
        val f = Fixture()
        f.watcher.start()
        f.next = CounterWindow(DeviceTrafficStatus.ACTIVE, 2000, 1000, 125_000)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val futures = (0..3).map { worker -> executor.submit {
                repeat(100) { when (worker) {
                    0 -> f.watcher.poll()
                    1 -> f.watcher.current()
                    2 -> f.watcher.close()
                    3 -> f.watcher.stop()
                } }
            } }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, f.nativeCloses)
            assertEquals(DeviceTrafficStatus.CLOSED, f.watcher.current().status)
            assertFalse(f.watcher.start())
        } finally { executor.shutdownNow(); f.watcher.close() }
    }

    @Test fun invalidConfigurationIsRejected() {
        assertFailsWith<IllegalArgumentException> { DeviceWatcherConfig(pollIntervalMillis = 0) }
        assertFailsWith<IllegalArgumentException> { DeviceWatcherConfig(staleAfterMillis = 999) }
    }
}
