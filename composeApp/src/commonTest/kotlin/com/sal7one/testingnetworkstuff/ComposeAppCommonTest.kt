package com.sal7one.testingnetworkstuff

import com.sal7one.netq.observer.AssessmentReason
import com.sal7one.netq.observer.NetworkAssessment
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkTransport
import com.sal7one.netq.observer.RouteAvailability
import com.sal7one.netq.observer.InternetValidation
import kotlin.test.*

class ComposeAppCommonTest {
    @Test fun routeLossAndRecoverySeparateWifiFromInternetAndClearTheLiveChart() {
        for (engine in Engine.entries) {
            val live = LiveMonitor(DashboardMonitor.create(engine))
            live.observer.use { observer ->
                fun wifi(validation: InternetValidation) {
                    observer.updateRoute(RouteAvailability.HAS_DEFAULT_ROUTE, "wifi", validation, NetworkTransport.WIFI)
                    live.update(observer.current())
                }
                wifi(InternetValidation.VALIDATED)
                repeat(3) {
                    observer.recordTransfer(observer.beginTransfer(), 100_000, 100)
                    live.update(observer.current())
                }
                assertEquals(3, live.history.size)
                wifi(InternetValidation.NOT_VALIDATED)
                assertEquals("Wi-Fi unverified", live.report.routeLabel())
                assertNotNull(live.report.routeWarning)
                assertTrue(live.history.isEmpty())
                assertNull(live.report.estimatedKbps)
                wifi(InternetValidation.CAPTIVE_PORTAL)
                assertEquals("Sign in", live.report.label())
                observer.updateRoute(RouteAvailability.NO_DEFAULT_ROUTE)
                live.update(observer.current())
                assertEquals("Offline", live.report.routeLabel())
                wifi(InternetValidation.VALIDATED)
                assertNull(live.report.routeWarning)
                assertEquals("Waiting", live.report.label())
                assertEquals(0, live.report.sampleCount)
            }
        }
    }

    @Test fun replayExercisesBothBackendsWithoutAffectingLiveEvidence() {
        val live = LiveMonitor(DashboardMonitor.create(Engine.KOTLIN))
        live.observer.use { observer ->
            val native = replayFrames(Engine.NATIVE)
            val kotlin = replayFrames(Engine.KOTLIN)
            assertEquals(native.size, kotlin.size)
            assertEquals(NetworkQuality.UNKNOWN, kotlin.first().assessment.quality)
            assertEquals(NetworkQuality.EXCELLENT, kotlin[5].assessment.quality)
            assertTrue(kotlin.any { it.assessment.quality == NetworkQuality.MODERATE })
            assertEquals(NetworkQuality.EXCELLENT, kotlin.last().assessment.quality)
            native.zip(kotlin).forEachIndexed { index, (a, b) ->
                assertEquals(index + 1, a.assessment.sampleCount)
                assertEquals(a.assessment.quality, b.assessment.quality)
                assertEquals(a.assessment.estimatedKbps!!, b.assessment.estimatedKbps!!, 1e-6)
                assertEquals(a.scores.confidence, b.scores.confidence, 1e-6)
                assertEquals(a.scores.stability, b.scores.stability, 1e-6)
            }
            assertEquals(0, observer.current().sampleCount)
        }
    }

    @Test fun historyResetsWhenEvidenceExpiresOrTheRouteChanges() {
        val live = LiveMonitor(DashboardMonitor.create(Engine.KOTLIN))
        live.observer.use {
            val first = NetworkAssessment(estimatedKbps = 888.0, lastAcceptedAtMillis = 1L, sampleCount = 4)
            live.update(first)
            live.update(first.copy(consecutiveFailures = 1))
            assertEquals(listOf(888.0), live.history)
            live.update(first.copy(estimatedKbps = null, reason = AssessmentReason.STALE_MEASUREMENTS))
            assertEquals("Stale", live.report.label())
            live.update(first.copy(estimatedKbps = 250.0, lastAcceptedAtMillis = 95_000L, sampleCount = 1))
            assertEquals(listOf(250.0), live.history)
            live.update(NetworkAssessment(reason = AssessmentReason.ROUTE_CHANGED))
            assertTrue(live.history.isEmpty())
        }
    }

    @Test fun dialReflectsDefaultBoundariesAndScalesUnits() {
        listOf(0.0, 150.0, 550.0, 2000.0).forEachIndexed { i, kbps ->
            assertEquals(i / 4f, dialPosition(kbps))
        }
        assertTrue(dialPosition(500_000.0) in 0.75f..1f)
        assertEquals("900 kbps", rate(900.0))
        assertEquals("1.5 Mbps", rate(1500.0))
        assertEquals("Pending", rate(null))
    }

    @Test fun streamSourcesRequireHttpsAndNoEmbeddedCredentials() {
        assertTrue(validStreamUrl("https://example.org/live.m3u8?quality=auto"))
        listOf("http://example.org", "file:///tmp/clip", "https:///path", "https://user:p@example.com",
            "https://bad host/path", "https://example.org\n").forEach { assertFalse(validStreamUrl(it), it) }
    }
}
