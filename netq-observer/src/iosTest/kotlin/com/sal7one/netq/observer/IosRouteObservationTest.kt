@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.sal7one.netq.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_loopback
import platform.Network.nw_interface_type_other
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_status_invalid
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_status_unsatisfied
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IosRouteObservationTest {
    private class Backend : QualityBackend {
        private var samples = 0
        override fun accepts(bytes: Long, durationMillis: Long) = bytes > 0 && durationMillis > 0
        override fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean {
            samples++
            return true
        }
        override fun current() = BackendReport(NetworkQuality.UNKNOWN, null, samples)
        override fun reset(atMillis: Long) { samples = 0 }
        override fun close() = Unit
    }

    private fun observer() = NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0))

    @Test fun onlyUnsatisfiedIsOfflineAndOnDemandAllowsTheFirstTransfer() {
        observer().use { observer ->
            val updates = IosRouteUpdates(observer)
            updates.update(nw_path_status_unsatisfied, false, NetworkTransport.UNKNOWN)
            assertEquals(RouteAvailability.NO_DEFAULT_ROUTE, observer.current().routeAvailability)
            assertEquals(ObservationResult.REJECTED, observer.recordTransfer(observer.beginTransfer(), 12_500, 100))

            updates.update(nw_path_status_satisfiable, false, NetworkTransport.UNKNOWN)
            assertEquals(RouteAvailability.UNKNOWN, observer.current().routeAvailability)
            assertEquals(ObservationResult.ACCEPTED, observer.recordTransfer(observer.beginTransfer(), 12_500, 100))
            updates.update(nw_path_status_satisfied, false, NetworkTransport.WIFI)
            assertEquals(RouteAvailability.HAS_DEFAULT_ROUTE, observer.current().routeAvailability)
            assertEquals(InternetValidation.UNKNOWN, observer.current().internetValidation)
            val inFlight = observer.beginTransfer()
            updates.update(nw_path_status_unsatisfied, false, NetworkTransport.UNKNOWN)
            assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(inFlight, 12_500, 100))
            assertEquals(NetworkTransport.UNKNOWN, observer.current().transport)
            updates.update(nw_path_status_invalid, false, NetworkTransport.UNKNOWN)
            assertEquals(RouteAvailability.UNKNOWN, observer.current().routeAvailability)
        }
    }

    @Test fun repeatedSnapshotKeepsEvidenceButNewWifiPathAndTransportChangeRevokeTokens() {
        observer().use { observer ->
            val updates = IosRouteUpdates(observer)
            updates.update(nw_path_status_satisfied, false, NetworkTransport.WIFI)
            val wifi = observer.beginTransfer()
            observer.recordTransfer(wifi, 12_500, 100, TransferOutcome.PROGRESS)
            updates.update(nw_path_status_satisfied, true, NetworkTransport.WIFI)
            assertEquals(1, observer.current().sampleCount)
            assertEquals(ObservationResult.ACCEPTED, observer.recordTransfer(wifi, 12_500, 100))

            val beforeSwitch = observer.beginTransfer()
            updates.update(nw_path_status_satisfied, false, NetworkTransport.WIFI)
            assertEquals(0, observer.current().sampleCount)
            assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(beforeSwitch, 12_500, 100))
            val secondWifi = observer.beginTransfer()
            updates.update(nw_path_status_satisfied, true, NetworkTransport.CELLULAR)
            assertEquals(NetworkTransport.CELLULAR, observer.current().transport)
            assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(secondWifi, 12_500, 100))
        }
    }

    @Test fun mapsReportedInterfaceTypesWithoutInferringVpn() {
        assertEquals(NetworkTransport.WIFI, iosPathTransport { it == nw_interface_type_wifi })
        assertEquals(NetworkTransport.CELLULAR, iosPathTransport { it == nw_interface_type_cellular })
        assertEquals(NetworkTransport.ETHERNET, iosPathTransport { it == nw_interface_type_wired })
        assertEquals(NetworkTransport.OTHER, iosPathTransport { it == nw_interface_type_other })
        assertEquals(NetworkTransport.OTHER, iosPathTransport { it == nw_interface_type_loopback })
        assertEquals(NetworkTransport.UNKNOWN, iosPathTransport { false })
    }

    @Test fun stopFromCollectorDetachesQueuedCallbacksAndKeepsObserverOpen() = runBlocking<Unit> {
        observer().use { observer ->
            val updates = IosRouteUpdates(observer)
            val collector = launch(Dispatchers.Unconfined) {
                observer.assessments().first { it.routeAvailability == RouteAvailability.HAS_DEFAULT_ROUTE }
                assertTrue(updates.stop())
            }
            updates.update(nw_path_status_satisfied, false, NetworkTransport.WIFI)
            withTimeout(5_000) { collector.join() }
            assertFalse(updates.stop())
            val token = observer.beginTransfer()
            updates.update(nw_path_status_unsatisfied, false, NetworkTransport.UNKNOWN)
            assertEquals(ObservationResult.ACCEPTED, observer.recordTransfer(token, 12_500, 100))
            IosRouteUpdates(observer).update(nw_path_status_satisfied, false, NetworkTransport.WIFI)
            assertEquals(0, observer.current().sampleCount)
        }
    }

    // Any initial path status, including UNKNOWN, must replace this previous session.
    private fun observerWithEvidence() = observer().apply {
        updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "previous")
        recordTransfer(beginTransfer(), 12_500, 100)
        assertEquals(1, current().sampleCount)
    }

    @Test fun nativeMonitorDeliversInitialSnapshotAndSupportsConcurrentClose() = runBlocking<Unit> {
        observerWithEvidence().use { observer ->
            IosRouteObservation(observer).use { routes ->
                val snapshot = withTimeout(10_000) { observer.assessments().first { it.sampleCount == 0 } }
                assertEquals(InternetValidation.UNKNOWN, snapshot.internetValidation)
                List(4) { launch(Dispatchers.Default) { routes.close() } }.joinAll()
            }
            assertNotEquals(AssessmentReason.CLOSED, observer.current().reason)
        }
    }

    @Test fun collectorCanCloseOwnerDuringNativeDelivery() = runBlocking<Unit> {
        observerWithEvidence().use { observer ->
            val collector = launch(Dispatchers.Unconfined) {
                observer.assessments().first { it.sampleCount == 0 }
                observer.close()
            }
            observer.observeRoutes()
            withTimeout(10_000) { collector.join() }
            assertEquals(AssessmentReason.CLOSED, observer.current().reason)
        }
    }
}
