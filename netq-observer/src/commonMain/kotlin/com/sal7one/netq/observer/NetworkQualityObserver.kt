package com.sal7one.netq.observer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/** Owns its backend and expiry worker. No requests or device-wide polling are started. */
class NetworkQualityObserver(
    private val backend: QualityBackend,
    val config: ObserverConfig = ObserverConfig(),
    private val clockMillis: () -> Long = monotonicClock(),
) : AutoCloseable {
    private val lock = ObserverLock()
    private val owner = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var generation = 0L
    private var lastAcceptedAt: Long? = null
    private var lastClock = now()
    private var closed = false
    private var routeObservation: AutoCloseable? = null
    private var attachingRoute = false
    private var route = RouteAvailability.UNKNOWN
    private var validation = InternetValidation.UNKNOWN
    private var transport = NetworkTransport.UNKNOWN
    private var routeId: String? = null
    private var lastResult: ObservationResult? = null
    private var failures = 0
    private var resetReason = AssessmentReason.NO_MEASUREMENTS
    private var historicalQuality = NetworkQuality.UNKNOWN
    private val state = MutableStateFlow(NetworkAssessment())

    private val snapshots = state.asStateFlow()

    init {
        backend.reset(lastClock)
        if (config.refreshIntervalMillis > 0) scope.launch {
            while (isActive) {
                // Park indefinitely when idle, offline, learning a new route, or already stale.
                if (state.value.freshness != EvidenceFreshness.FRESH) {
                    state.first { it.freshness == EvidenceFreshness.FRESH }
                }
                delay(config.refreshIntervalMillis)
                refresh()
            }
        }
    }

    fun current(): NetworkAssessment = state.value
    fun assessments(): StateFlow<NetworkAssessment> = snapshots
    fun currentQuality(): NetworkQuality = state.value.quality
    fun currentConnectivity(): NetworkConnectivity = state.value.connectivity
    fun connectivityChanges(): Flow<NetworkConnectivity> = state.map { it.connectivity }.distinctUntilChanged()
    fun qualityChanges(): Flow<NetworkQuality> = state.map { it.quality }.distinctUntilChanged()

    fun beginTransfer(): TransferToken = lock.withLock {
        val at = checkedNow()
        TransferToken(owner, generation, at)
    }

    /** Full request timing includes header/server wait. Never also record the same request's progress. */
    fun endTransfer(token: TransferToken, bytes: Long, outcome: TransferOutcome = TransferOutcome.SUCCESS): ObservationResult =
        lock.withLock {
            val at = checkedNow()
            recordLocked(token, bytes, (at - token.startedAtMillis).coerceAtLeast(0), outcome, at)
        }

    /** Custom instrumentation must provide disjoint, monotonically timed body windows. */
    fun recordTransfer(token: TransferToken, bytes: Long, durationMillis: Long,
        outcome: TransferOutcome = TransferOutcome.SUCCESS): ObservationResult = lock.withLock {
        recordLocked(token, bytes, durationMillis, outcome, checkedNow())
    }

    fun refresh() = lock.withLock {
        if (!closed) {
            val at = checkedNow()
            val last = lastAcceptedAt
            if (last != null && state.value.freshness == EvidenceFreshness.FRESH &&
                at - last > config.staleAfterMillis) publish(at)
        }
    }

    /** Manual route switch. With managed callbacks, clear measurements but keep the OS route. */
    fun routeChanged(availability: RouteAvailability? = null) = lock.withLock {
        if (!closed) {
            if (routeObservation == null && !attachingRoute) {
                route = availability ?: route
                validation = InternetValidation.UNKNOWN
                transport = NetworkTransport.UNKNOWN
                routeId = null
            }
            resetLocked(checkedNow(), AssessmentReason.ROUTE_CHANGED)
        }
    }

    fun resetMeasurements() = lock.withLock {
        if (!closed) resetLocked(checkedNow(), AssessmentReason.NO_MEASUREMENTS)
    }

    /** Platform route evidence is independent of throughput and is not a service reachability test. */
    fun updateRoute(availability: RouteAvailability, identity: String? = null,
        internetValidation: InternetValidation = InternetValidation.UNKNOWN,
        transport: NetworkTransport = NetworkTransport.UNKNOWN) = lock.withLock {
        if (!closed) {
            val at = checkedNow()
            if (closed) return@withLock
            val connected = availability == RouteAvailability.HAS_DEFAULT_ROUTE
            val nextId = if (connected) identity else null
            val nextValidation = if (connected) internetValidation else InternetValidation.UNKNOWN
            val nextTransport = if (connected) transport else NetworkTransport.UNKNOWN
            // The first positive capability callback may just complete an earlier onAvailable.
            // Loss, restricted access and recovery must not reuse pre-transition samples.
            val changed = availability != route || nextId != routeId ||
                (this.transport != NetworkTransport.UNKNOWN && this.transport != nextTransport) ||
                (nextValidation != validation && (validation != InternetValidation.UNKNOWN || nextValidation.limited))
            route = availability
            routeId = nextId
            validation = nextValidation
            this.transport = nextTransport
            if (changed) resetLocked(at, AssessmentReason.ROUTE_CHANGED)
            else if (state.value.internetValidation != validation || state.value.transport != nextTransport) publish(at)
        }
    }

    // A platform callback can synchronously publish, then cause a collector to close the owner.
    internal fun attachRoute(start: () -> AutoCloseable): NetworkQualityObserver {
        lock.withLock {
            check(!closed) { "Observer is closed" }
            check(!attachingRoute && routeObservation == null) { "Route observation is already attached" }
            attachingRoute = true
        }
        val subscription = try {
            start()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        val dispose = lock.withLock {
            attachingRoute = false
            if (!closed) routeObservation = subscription
            closed
        }
        if (dispose) subscription.close()
        return this
    }

    override fun close() {
        val subscription = lock.withLock {
            if (closed) return@withLock null
            closed = true
            scope.cancel()
            generation++
            backend.close()
            state.value = NetworkAssessment(reason = AssessmentReason.CLOSED, lastTransferResult = ObservationResult.CLOSED)
            routeObservation.also { routeObservation = null }
        }
        subscription?.close()
    }

    private fun recordLocked(token: TransferToken, bytes: Long, duration: Long, outcome: TransferOutcome, at: Long): ObservationResult {
        if (closed) return ObservationResult.CLOSED
        if (token.owner !== owner || token.generation != generation) return ObservationResult.OLD_SESSION
        if (bytes >= 0 && duration >= 0 && outcome == TransferOutcome.SUCCESS) failures = 0
        if (config.resetHistoryAfterStale && lastAcceptedAt?.let { at - it > config.staleAfterMillis } == true &&
            (outcome == TransferOutcome.SUCCESS || outcome == TransferOutcome.PROGRESS) &&
            bytes > 0 && duration > 0 && backend.accepts(bytes, duration)) {
            // A single new window must not resurrect an old, optimistic classifier history.
            backend.reset(at)
        }
        val result = when {
            bytes < 0 || duration < 0 -> ObservationResult.REJECTED
            outcome == TransferOutcome.CACHED -> ObservationResult.CACHED
            outcome == TransferOutcome.CANCELLED -> ObservationResult.CANCELLED
            outcome == TransferOutcome.FAILED -> {
                failures = (failures + 1).coerceAtMost(Int.MAX_VALUE - 1)
                ObservationResult.FAILED
            }
            route == RouteAvailability.NO_DEFAULT_ROUTE || validation.limited -> ObservationResult.REJECTED
            backend.record(bytes, duration, at) -> {
                lastAcceptedAt = at
                token.acceptedWindow = true
                ObservationResult.ACCEPTED
            }
            outcome == TransferOutcome.SUCCESS && token.acceptedWindow -> ObservationResult.COMPLETED
            else -> ObservationResult.REJECTED
        }
        lastResult = result
        publish(at)
        return result
    }

    private fun publish(at: Long) {
        val report = backend.current()
        if (report.quality != NetworkQuality.UNKNOWN) historicalQuality = report.quality
        val last = lastAcceptedAt
        val freshness = when {
            last == null -> EvidenceFreshness.UNKNOWN
            at - last > config.staleAfterMillis -> EvidenceFreshness.STALE
            else -> EvidenceFreshness.FRESH
        }
        val usable = freshness == EvidenceFreshness.FRESH && route != RouteAvailability.NO_DEFAULT_ROUTE && !validation.limited
        state.value = NetworkAssessment(
            quality = if (usable) report.quality else NetworkQuality.UNKNOWN,
            lastKnownQuality = historicalQuality,
            freshness = freshness,
            routeAvailability = route,
            internetValidation = validation,
            transport = transport,
            reason = when {
                route == RouteAvailability.NO_DEFAULT_ROUTE -> AssessmentReason.NO_ROUTE
                validation.limited -> AssessmentReason.LIMITED_ROUTE
                last == null -> resetReason
                freshness == EvidenceFreshness.STALE -> AssessmentReason.STALE_MEASUREMENTS
                report.quality == NetworkQuality.UNKNOWN -> AssessmentReason.INSUFFICIENT_SAMPLES
                else -> AssessmentReason.RECENT_MEASUREMENT
            },
            estimatedKbps = report.estimatedKbps.takeIf { usable },
            sampleCount = report.sampleCount,
            lastAcceptedAtMillis = last,
            lastTransferResult = lastResult,
            consecutiveFailures = failures,
        )
    }

    private fun resetLocked(at: Long, reason: AssessmentReason) {
        // A synchronous collector can close the owner during a clock-rollback publication.
        if (closed) return
        generation++
        lastAcceptedAt = null
        lastResult = null
        failures = 0
        historicalQuality = NetworkQuality.UNKNOWN
        resetReason = reason
        backend.reset(at)
        publish(at)
    }

    private fun checkedNow(): Long {
        if (closed) return lastClock
        val at = now()
        val rollback = at < lastClock
        lastClock = at
        if (rollback) resetLocked(at, AssessmentReason.ROUTE_CHANGED)
        return at
    }

    private fun now(): Long = clockMillis().also { require(it >= 0) { "Observer clock must be non-negative" } }
}

private fun monotonicClock(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
