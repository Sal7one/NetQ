package com.sal7one.netq.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkQualityObserverTest {
    private class Backend : QualityBackend {
        var count = 0
        var closed = false
        override fun accepts(bytes: Long, durationMillis: Long) = bytes >= 8000 && durationMillis > 0
        override fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean {
            if (bytes < 8000 || durationMillis <= 0) return false
            count++
            return true
        }
        override fun current() = BackendReport(if (count >= 3) NetworkQuality.GOOD else NetworkQuality.UNKNOWN,
            1000.0.takeIf { count > 0 }, count)
        override fun reset(atMillis: Long) { count = 0 }
        override fun close() { closed = true; count = 0 }
    }

    @Test fun acceptedEvidenceExpiresAndRetainsOnlyHistoricalBand() {
        var time = 1000L
        NetworkQualityObserver(Backend(), ObserverConfig(100, 0), { time }).use { observer ->
            repeat(3) { observer.recordTransfer(observer.beginTransfer(), 125_000, 1000) }
            assertEquals(NetworkQuality.GOOD, observer.currentQuality())
            time += 101
            observer.refresh()
            assertEquals(NetworkQuality.UNKNOWN, observer.currentQuality())
            assertEquals(NetworkQuality.GOOD, observer.current().lastKnownQuality)
            assertEquals(EvidenceFreshness.STALE, observer.current().freshness)
            assertNull(observer.current().estimatedKbps)
        }
    }

    @Test fun rejectedCachedFailedAndCancelledTransfersDoNotRefreshEvidence() {
        var time = 1000L
        NetworkQualityObserver(Backend(), ObserverConfig(100, 0), { time }).use { observer ->
            observer.recordTransfer(observer.beginTransfer(), 12_500, 1000)
            time += 101
            for (outcome in listOf(TransferOutcome.CACHED, TransferOutcome.CANCELLED, TransferOutcome.FAILED)) {
                observer.recordTransfer(observer.beginTransfer(), 12_500, 1000, outcome)
            }
            assertEquals(ObservationResult.REJECTED, observer.recordTransfer(observer.beginTransfer(), 1, 1000, TransferOutcome.PROGRESS))
            assertEquals(1, observer.current().sampleCount)
            assertEquals(1000L, observer.current().lastAcceptedAtMillis)
            assertEquals(EvidenceFreshness.STALE, observer.current().freshness)
            assertEquals(1, observer.current().consecutiveFailures)
        }
    }

    @Test fun initialValidationPreservesSamplesButChangingRouteRejectsOldTokens() {
        NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0), { 1000L }).use { observer ->
            observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "wifi")
            val old = observer.beginTransfer()
            observer.recordTransfer(old, 12_500, 1000)
            observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "wifi", InternetValidation.VALIDATED)
            assertEquals(1, observer.current().sampleCount)
            observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "cell")
            assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(old, 12_500, 1000))
            assertEquals(0, observer.current().sampleCount)
            observer.updateRoute(RouteAvailability.NO_DEFAULT_ROUTE)
            assertEquals(AssessmentReason.NO_ROUTE, observer.current().reason)
            assertEquals(ObservationResult.REJECTED, observer.recordTransfer(observer.beginTransfer(), 12_500, 1000))
        }
    }

    @Test fun restrictedWifiAndRecoveryRequireFreshEvidenceEvenWhenIdentityStaysTheSame() {
        val conditions = mapOf(
            InternetValidation.NOT_VALIDATED to NetworkConnectivity.UNVALIDATED,
            InternetValidation.CAPTIVE_PORTAL to NetworkConnectivity.CAPTIVE_PORTAL,
            InternetValidation.SUSPENDED to NetworkConnectivity.SUSPENDED,
        )
        NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            fun wifi(validation: InternetValidation) =
                observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "1", validation, NetworkTransport.WIFI)
            assertEquals(NetworkConnectivity.UNKNOWN, observer.currentConnectivity())
            wifi(InternetValidation.UNKNOWN)
            assertEquals(NetworkConnectivity.CONNECTED, observer.currentConnectivity())
            wifi(InternetValidation.VALIDATED)
            for ((validation, expected) in conditions) {
                repeat(3) { observer.recordTransfer(observer.beginTransfer(), 12_500, 100) }
                val inFlight = observer.beginTransfer()
                wifi(InternetValidation.VALIDATED)
                assertEquals(NetworkQuality.GOOD, observer.currentQuality())
                wifi(validation)
                assertEquals(expected, observer.currentConnectivity())
                assertEquals(NetworkTransport.WIFI, observer.current().transport)
                assertEquals(AssessmentReason.LIMITED_ROUTE, observer.current().reason)
                assertEquals(NetworkQuality.UNKNOWN, observer.currentQuality())
                assertNull(observer.current().estimatedKbps)
                assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(inFlight, 12_500, 100))
                val limited = observer.beginTransfer()
                assertEquals(ObservationResult.REJECTED, observer.recordTransfer(limited, 12_500, 100))
                wifi(InternetValidation.VALIDATED)
                assertEquals(NetworkConnectivity.VALIDATED, observer.currentConnectivity())
                assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(limited, 12_500, 100))
                assertEquals(0, observer.current().sampleCount)
            }
        }
    }

    @Test fun handoverAndOfflineDropStaleMetadataAndInvalidateRequests() {
        NetworkQualityObserver(Backend()).use { observer ->
            val route = RouteAvailability.HAS_DEFAULT_ROUTE
            observer.updateRoute(route, "x", InternetValidation.VALIDATED, NetworkTransport.WIFI)
            val token = observer.beginTransfer()
            observer.updateRoute(route, "x", InternetValidation.VALIDATED, NetworkTransport.CELLULAR)
            assertEquals(ObservationResult.OLD_SESSION, observer.recordTransfer(token, 10_000, 50))
            observer.updateRoute(RouteAvailability.NO_DEFAULT_ROUTE, "x", InternetValidation.VALIDATED, NetworkTransport.WIFI)
            assertEquals(NetworkConnectivity.OFFLINE, observer.currentConnectivity())
            assertEquals(NetworkTransport.UNKNOWN, observer.current().transport)
            assertEquals(InternetValidation.UNKNOWN, observer.current().internetValidation)
            observer.resetMeasurements()
            assertEquals(AssessmentReason.NO_ROUTE, observer.current().reason)
            assertEquals(NetworkQuality.UNKNOWN, observer.currentQuality())
        }
    }

    @Test fun serviceFailureAndThroughputExpiryCannotInventAnOutage() {
        var time = 0L
        NetworkQualityObserver(Backend(), ObserverConfig(50, 0)) { time }.use { observer ->
            observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "vpn", InternetValidation.VALIDATED, NetworkTransport.VPN)
            observer.recordTransfer(observer.beginTransfer(), 12_500, 100)
            observer.endTransfer(observer.beginTransfer(), 0, TransferOutcome.FAILED)
            time = 51
            observer.refresh()
            assertEquals(EvidenceFreshness.STALE, observer.current().freshness)
            assertEquals(1, observer.current().consecutiveFailures)
            assertEquals(NetworkConnectivity.VALIDATED, observer.currentConnectivity())
            assertEquals(NetworkTransport.VPN, observer.current().transport)
        }
    }

    @Test fun ownedRouteRegistrationClosesExactlyOnceEvenDuringStartup() {
        var closes = 0
        val observer = NetworkQualityObserver(Backend())
        observer.attachRoute { AutoCloseable { closes++ } }
        assertFailsWith<IllegalStateException> { observer.attachRoute { error("second registration") } }
        observer.close()
        observer.close()
        assertEquals(1, closes)
        val early = NetworkQualityObserver(Backend())
        early.attachRoute { early.close(); AutoCloseable { closes++ } }
        assertEquals(2, closes)
        val backend = Backend()
        val failed = NetworkQualityObserver(backend)
        assertFailsWith<IllegalArgumentException> { failed.attachRoute { throw IllegalArgumentException("failed") } }
        assertTrue(backend.closed)
        assertEquals(AssessmentReason.CLOSED, failed.current().reason)
    }

    @Test fun manualResetCannotBypassAnObservedRestrictedRoute() {
        NetworkQualityObserver(Backend()).use { observer ->
            observer.attachRoute {
                observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "wifi",
                    InternetValidation.CAPTIVE_PORTAL, NetworkTransport.WIFI)
                AutoCloseable {}
            }
            observer.routeChanged()
            assertEquals(NetworkConnectivity.CAPTIVE_PORTAL, observer.currentConnectivity())
            assertEquals(ObservationResult.REJECTED, observer.recordTransfer(observer.beginTransfer(), 12_500, 100))
        }
    }

    @Test fun synchronousCloseDuringClockResetIsTerminal() = runBlocking {
        var time = 1000L
        val observer = NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0)) { time }
        observer.recordTransfer(observer.beginTransfer(), 12_500, 100)
        val collector = launch(Dispatchers.Unconfined) {
            observer.assessments().first { it.reason == AssessmentReason.ROUTE_CHANGED }
            observer.close()
        }
        time = 500L
        observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "wifi")
        withTimeout(5000) { collector.join() }
        assertEquals(AssessmentReason.CLOSED, observer.current().reason)
        assertEquals(NetworkConnectivity.UNKNOWN, observer.currentConnectivity())
    }

    @Test fun clockRollbackAndForeignObserverTokensCannotRepopulateHistory() {
        var time = 1000L
        val a = NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0), { time })
        val b = NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0), { time })
        try {
            val token = a.beginTransfer()
            assertEquals(ObservationResult.OLD_SESSION, b.recordTransfer(token, 12_500, 1000))
            time = 500
            assertEquals(ObservationResult.OLD_SESSION, a.recordTransfer(token, 12_500, 1000))
            assertEquals(0, a.current().sampleCount)
        } finally { a.close(); b.close() }
    }

    @Test fun automaticExpiryPublishesWithoutAnotherRequest() = runBlocking<Unit> {
        NetworkQualityObserver(Backend(), ObserverConfig(10, 5)).use { observer ->
            observer.recordTransfer(observer.beginTransfer(), 12_500, 1000)
            withTimeout(5000) { observer.assessments().first { it.freshness == EvidenceFreshness.STALE } }
        }
    }

    @Test fun concurrentWritesAndCloseAreSerialized() = runBlocking {
        val backend = Backend()
        val observer = NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0), { 1000L })
        val token = observer.beginTransfer()
        val jobs = List(4) { launch(Dispatchers.Default) { repeat(1000) { observer.recordTransfer(token, 12_500, 1000) } } }
        jobs.forEach { it.join() }
        assertEquals(4000, observer.current().sampleCount)
        observer.close()
        observer.close()
        assertTrue(backend.closed)
        assertEquals(ObservationResult.CLOSED, observer.recordTransfer(token, 12_500, 1000))
        observer.routeChanged()
        observer.refresh()
        assertEquals(AssessmentReason.CLOSED, observer.current().reason)
    }

    @Test fun fullTransferUsesOnlyTheOwnedMonotonicClock() {
        var time = 1000L
        NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0), { time }).use { observer ->
            val token = observer.beginTransfer()
            time = 2000
            assertEquals(ObservationResult.ACCEPTED, observer.endTransfer(token, 12_500))
            assertEquals(2000L, observer.current().lastAcceptedAtMillis)
        }
    }

    @Test fun lateTransfersDoNotReadAReleasedClockAfterClose() {
        val backend = Backend()
        val observer = NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)) {
            check(!backend.closed) { "Clock owner released" }
            1000L
        }
        val inFlight = observer.beginTransfer()
        observer.close()
        val closed = observer.current()
        assertEquals(ObservationResult.CLOSED, observer.endTransfer(inFlight, 12_500))
        assertEquals(ObservationResult.CLOSED, observer.recordTransfer(observer.beginTransfer(), 12_500, 1000))
        assertEquals(closed, observer.current())
    }

    @Test fun staleHistoryNeedsFreshClassificationInsteadOfResurrectingItsOldBand() {
        var time = 1000L
        NetworkQualityObserver(Backend(), ObserverConfig(100, 0), { time }).use { observer ->
            repeat(3) { observer.recordTransfer(observer.beginTransfer(), 12_500, 1000) }
            time += 101
            observer.recordTransfer(observer.beginTransfer(), 12_500, 1000)
            assertEquals(1, observer.current().sampleCount)
            assertEquals(NetworkQuality.UNKNOWN, observer.currentQuality())
            assertEquals(NetworkQuality.GOOD, observer.current().lastKnownQuality)
            assertEquals(AssessmentReason.INSUFFICIENT_SAMPLES, observer.current().reason)
        }
    }

    @Test fun emptyCompletionClearsFailuresWithoutDoubleCountingProgressOrRefreshingIt() {
        var time = 1000L
        NetworkQualityObserver(Backend(), ObserverConfig(100, 0), { time }).use { observer ->
            val token = observer.beginTransfer()
            observer.recordTransfer(token, 0, 0, TransferOutcome.FAILED)
            observer.recordTransfer(token, 12_500, 1000, TransferOutcome.PROGRESS)
            time += 10
            assertEquals(ObservationResult.COMPLETED, observer.recordTransfer(token, 0, 0))
            assertEquals(1, observer.current().sampleCount)
            assertEquals(1000L, observer.current().lastAcceptedAtMillis)
            assertEquals(0, observer.current().consecutiveFailures)
        }
    }
}
