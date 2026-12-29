package com.sal7one.netq.observer

import android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_BLUETOOTH
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AndroidNetworkRouteTest {
    private fun validation(sdk: Int, vararg capabilities: Int) =
        androidValidation(sdk) { it in capabilities }

    @Test fun validationRequiresBothInternetAndValidation() {
        assertEquals(InternetValidation.NOT_VALIDATED, validation(23))
        assertEquals(InternetValidation.NOT_VALIDATED, validation(23, NET_CAPABILITY_VALIDATED))
        assertEquals(InternetValidation.NOT_VALIDATED,
            validation(36, NET_CAPABILITY_NOT_SUSPENDED, NET_CAPABILITY_INTERNET))
        assertEquals(InternetValidation.VALIDATED,
            validation(36, NET_CAPABILITY_NOT_SUSPENDED, NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED))
    }

    @Test fun portalTakesPrecedenceOverSuspensionAndSuspensionOverValidationOnlySincePie() {
        val validated = intArrayOf(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED)
        assertEquals(InternetValidation.VALIDATED, validation(27, *validated))
        assertEquals(InternetValidation.SUSPENDED, validation(28, *validated))
        assertEquals(InternetValidation.CAPTIVE_PORTAL,
            validation(28, NET_CAPABILITY_CAPTIVE_PORTAL, *validated))
        assertEquals(InternetValidation.CAPTIVE_PORTAL, validation(23, NET_CAPABILITY_CAPTIVE_PORTAL))
    }

    @Test fun vpnWinsOverItsUnderlyingTransport() {
        assertEquals(NetworkTransport.VPN, androidTransport { it == TRANSPORT_VPN || it == TRANSPORT_WIFI })
        assertEquals(NetworkTransport.VPN, androidTransport { it == TRANSPORT_VPN || it == TRANSPORT_CELLULAR })
        assertEquals(NetworkTransport.WIFI, androidTransport { it == TRANSPORT_WIFI })
        assertEquals(NetworkTransport.CELLULAR, androidTransport { it == TRANSPORT_CELLULAR })
        assertEquals(NetworkTransport.ETHERNET, androidTransport { it == TRANSPORT_ETHERNET })
        assertEquals(NetworkTransport.OTHER, androidTransport { it == TRANSPORT_BLUETOOTH })
    }

    @Test fun oneShotSnapshotDistinguishesOfflineFromPendingCapabilities() {
        assertEquals(NetworkAssessment(routeAvailability = RouteAvailability.NO_DEFAULT_ROUTE,
            reason = AssessmentReason.NO_ROUTE), AndroidRoute().assessment())
        assertEquals(NetworkAssessment(routeAvailability = RouteAvailability.HAS_DEFAULT_ROUTE),
            AndroidRoute(1).assessment())
    }

    @Test fun oneShotSnapshotHasRouteEvidenceButNeverThroughput() {
        for (validation in listOf(InternetValidation.NOT_VALIDATED, InternetValidation.SUSPENDED,
            InternetValidation.CAPTIVE_PORTAL, InternetValidation.VALIDATED)) {
            val result = AndroidRoute(1, validation, NetworkTransport.WIFI).assessment()
            val reason = if (validation == InternetValidation.VALIDATED) AssessmentReason.NO_MEASUREMENTS
                else AssessmentReason.LIMITED_ROUTE
            assertEquals(reason, result.reason)
            assertEquals(RouteAvailability.HAS_DEFAULT_ROUTE, result.routeAvailability)
            assertEquals(validation, result.internetValidation)
            assertEquals(NetworkTransport.WIFI, result.transport)
            assertEquals(NetworkQuality.UNKNOWN, result.quality)
            assertEquals(EvidenceFreshness.UNKNOWN, result.freshness)
            assertEquals(0, result.sampleCount)
            assertNull(result.estimatedKbps)
        }
    }
}
