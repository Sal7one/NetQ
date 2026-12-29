package com.sal7one.netq.observer

enum class NetworkQuality { UNKNOWN, POOR, MODERATE, GOOD, EXCELLENT }
enum class EvidenceFreshness { UNKNOWN, FRESH, STALE }
enum class RouteAvailability { UNKNOWN, NO_DEFAULT_ROUTE, HAS_DEFAULT_ROUTE }
enum class InternetValidation { UNKNOWN, NOT_VALIDATED, VALIDATED, CAPTIVE_PORTAL, SUSPENDED }
enum class NetworkTransport { UNKNOWN, WIFI, CELLULAR, ETHERNET, VPN, OTHER }

/** OS evidence about the default route, independent of measured throughput and service health. */
enum class NetworkConnectivity {
    /** No path information yet, no route monitor attached, or the observer has closed. */
    UNKNOWN,
    /** The OS reports no usable default route. */
    OFFLINE,
    /** A route exists. Internet validation is unavailable or still pending. */
    CONNECTED,
    /** The OS has not validated internet access. This alone does not prove an outage. */
    UNVALIDATED,
    CAPTIVE_PORTAL,
    /** The OS reports that this route temporarily cannot transfer data. */
    SUSPENDED,
    /** The OS validated internet access, not necessarily the app's server. */
    VALIDATED,
}

internal val InternetValidation.limited: Boolean
    get() = this == InternetValidation.NOT_VALIDATED || this == InternetValidation.CAPTIVE_PORTAL ||
        this == InternetValidation.SUSPENDED

enum class AssessmentReason { NO_MEASUREMENTS, INSUFFICIENT_SAMPLES, RECENT_MEASUREMENT, STALE_MEASUREMENTS, NO_ROUTE, ROUTE_CHANGED, CLOSED, LIMITED_ROUTE }
enum class TransferOutcome { SUCCESS, PROGRESS, FAILED, CANCELLED, CACHED }
enum class ObservationResult { ACCEPTED, COMPLETED, REJECTED, FAILED, CANCELLED, CACHED, OLD_SESSION, CLOSED }

data class BackendReport(val quality: NetworkQuality, val estimatedKbps: Double?, val sampleCount: Int)

/** Bind one owned legacy monitor. All timestamps passed to this boundary use the observer's clock. */
interface QualityBackend : AutoCloseable {
    fun accepts(bytes: Long, durationMillis: Long): Boolean
    fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean
    fun current(): BackendReport
    fun reset(atMillis: Long)
    override fun close()
}

data class ObserverConfig(
    val staleAfterMillis: Long = 15_000,
    val refreshIntervalMillis: Long = 1_000,
    val resetHistoryAfterStale: Boolean = true,
) {
    init {
        require(staleAfterMillis > 0)
        require(refreshIntervalMillis >= 0) { "Zero disables automatic refresh; call refresh() explicitly" }
    }
}

/** A recent transfer is evidence of observed throughput, not maximum link capacity. */
data class NetworkAssessment(
    val quality: NetworkQuality = NetworkQuality.UNKNOWN,
    val lastKnownQuality: NetworkQuality = NetworkQuality.UNKNOWN,
    val freshness: EvidenceFreshness = EvidenceFreshness.UNKNOWN,
    val routeAvailability: RouteAvailability = RouteAvailability.UNKNOWN,
    val internetValidation: InternetValidation = InternetValidation.UNKNOWN,
    val reason: AssessmentReason = AssessmentReason.NO_MEASUREMENTS,
    val estimatedKbps: Double? = null,
    val sampleCount: Int = 0,
    val lastAcceptedAtMillis: Long? = null,
    val lastTransferResult: ObservationResult? = null,
    val consecutiveFailures: Int = 0,
    val transport: NetworkTransport = NetworkTransport.UNKNOWN,
) {
    val connectivity: NetworkConnectivity
        get() = when (routeAvailability) {
            RouteAvailability.UNKNOWN -> NetworkConnectivity.UNKNOWN
            RouteAvailability.NO_DEFAULT_ROUTE -> NetworkConnectivity.OFFLINE
            RouteAvailability.HAS_DEFAULT_ROUTE -> when (internetValidation) {
                InternetValidation.UNKNOWN -> NetworkConnectivity.CONNECTED
                InternetValidation.NOT_VALIDATED -> NetworkConnectivity.UNVALIDATED
                InternetValidation.CAPTIVE_PORTAL -> NetworkConnectivity.CAPTIVE_PORTAL
                InternetValidation.SUSPENDED -> NetworkConnectivity.SUSPENDED
                InternetValidation.VALIDATED -> NetworkConnectivity.VALIDATED
            }
        }
}

/** Opaque request/session token. Capture before I/O to reject completions from an old route or observer. */
class TransferToken internal constructor(
    internal val owner: Any,
    internal val generation: Long,
    internal val startedAtMillis: Long,
) {
    internal var acceptedWindow = false
}
