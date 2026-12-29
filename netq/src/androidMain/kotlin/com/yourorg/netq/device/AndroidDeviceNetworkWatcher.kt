package com.yourorg.netq.device

import android.content.Context
import com.sal7one.netq.observer.NetworkConnectivity
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.ObserverConfig
import com.sal7one.netq.observer.RouteAvailability
import com.sal7one.netq.observer.TransferOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Opt-in Android 7.0+ traffic watcher. Requires ACCESS_NETWORK_STATE. Construction does not start polling.
 * Uses supported TrafficStats APIs from JNI, a C++ delta sampler, and an owned native estimator.
 * Route callbacks stay registered while started, but counter polling pauses without a default route.
 * Does not probe servers, capture packets, identify other apps, or measure capacity while idle.
 * Start/stop with the host lifecycle; close releases callbacks, worker, and native resources.
 */
class AndroidDeviceNetworkWatcher internal constructor(
    val config: DeviceWatcherConfig,
    private val resources: DeviceWatcherResources,
) : AutoCloseable {
    constructor(context: Context, config: DeviceWatcherConfig = DeviceWatcherConfig()) :
        this(config, androidDeviceResources(context, config))

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + resources.pollingDispatcher)
    private val observer = NetworkQualityObserver(resources.backend,
        ObserverConfig(config.staleAfterMillis, refreshIntervalMillis = 0), resources.clock)
    private val state = MutableStateFlow(DeviceTrafficReport(config.scope))
    private val snapshots = state.asStateFlow()
    private var running = false
    private var closed = false
    private var generation = 0L
    private var worker: Job? = null
    private var registration: AutoCloseable? = null
    private var route = DeviceRoute()

    fun current(): DeviceTrafficReport = state.value
    fun reports(): StateFlow<DeviceTrafficReport> = snapshots
    fun currentConnectivity(): NetworkConnectivity = state.value.assessment.connectivity
    fun connectivityChanges(): Flow<NetworkConnectivity> = state.map { it.assessment.connectivity }.distinctUntilChanged()
    fun currentQuality(): NetworkQuality = state.value.assessment.quality
    fun qualityChanges(): Flow<NetworkQuality> = state.map { it.assessment.quality }.distinctUntilChanged()

    /** Idempotent, not reference-counted. Returns false if startup was stopped or registration failed. */
    fun start(): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        if (running) return@synchronized true
        generation++
        val session = generation
        running = true
        // Construction and every session exit leave the observer and sampler empty.
        state.value = DeviceTrafficReport(config.scope, DeviceTrafficStatus.STARTING, observer.current())
        // A synchronous reports collector may stop, close or restart us at either publication.
        if (!isRunning(session)) return@synchronized false
        val pending = try {
            resources.registerRoute { updateRoute(session, it) }
        } catch (_: Exception) {
            if (isRunning(session)) {
                stopLocked()
                state.value = DeviceTrafficReport(config.scope, DeviceTrafficStatus.ERROR, observer.current())
            }
            return@synchronized false
        }
        if (!isRunning(session)) {
            unregister(pending)
            return@synchronized false
        }
        registration = pending
        restartPollingLocked(session)
        true
    }

    /** No final sample is fabricated; stopped-session bytes are excluded on restart. */
    fun stop() = synchronized(lock) {
        if (closed || !running) return@synchronized
        stopLocked()
        state.value = DeviceTrafficReport(config.scope, DeviceTrafficStatus.STOPPED, observer.current())
    }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        stopLocked()
        scope.cancel()
        observer.close()
        resources.counters.close()
        state.value = DeviceTrafficReport(config.scope, DeviceTrafficStatus.CLOSED, observer.current())
    }

    private fun isRunning(session: Long) = running && generation == session

    private fun restartPollingLocked(session: Long) {
        worker?.cancel()
        worker = null
        if (!resources.automaticPolling || registration == null ||
            route.availability != RouteAvailability.HAS_DEFAULT_ROUTE) return
        worker = scope.launch {
            while (isActive) {
                synchronized(lock) {
                    // Cancellation can race a handover while this worker waits for the lock.
                    if (!isActive || !isRunning(session)) return@launch
                    pollLocked()
                }
                delay(config.pollIntervalMillis)
            }
        }
    }

    internal fun poll() = synchronized(lock) {
        if (running && route.availability != RouteAvailability.NO_DEFAULT_ROUTE) pollLocked()
    }

    private fun pollLocked() {
        val window = try { resources.counters.read() } catch (_: Exception) {
            resources.counters.reset()
            observer.resetMeasurements()
            publish(DeviceTrafficStatus.ERROR)
            return
        }
        // Recording and resetting already publish a fresh assessment.
        when (window.status) {
            DeviceTrafficStatus.COUNTER_RESET, DeviceTrafficStatus.CLOCK_RESET,
            DeviceTrafficStatus.SAMPLING_GAP, DeviceTrafficStatus.UNSUPPORTED -> observer.resetMeasurements()
            DeviceTrafficStatus.ACTIVE -> if (window.receivedBytes > 0) {
                observer.recordTransfer(observer.beginTransfer(), window.receivedBytes,
                    window.durationMillis, TransferOutcome.PROGRESS)
            } else observer.refresh()
            else -> observer.refresh()
        }
        publish(window.status, window)
    }

    private fun updateRoute(session: Long, next: DeviceRoute) = synchronized(lock) {
        if (!isRunning(session) || next == route) return@synchronized
        val changed = next.invalidatesWindow(route)
        route = next
        observer.updateRoute(next.availability, next.identity, next.validation, next.transport)
        if (changed) {
            resources.counters.reset()
            restartPollingLocked(session)
            publish(DeviceTrafficStatus.BASELINE)
        } else {
            // Link hints and the first positive capabilities are not measurements.
            val previous = state.value
            state.value = previous.copy(assessment = observer.current(),
                linkDownstreamHintKbps = next.downstreamKbps, linkUpstreamHintKbps = next.upstreamKbps,
                isMetered = next.metered, isVpn = next.vpn)
        }
    }

    private fun publish(status: DeviceTrafficStatus, window: CounterWindow? = null) {
        val validWindow = window?.takeIf {
            it.durationMillis > 0 && (status == DeviceTrafficStatus.ACTIVE || status == DeviceTrafficStatus.IDLE)
        }
        state.value = DeviceTrafficReport(config.scope, status, observer.current(),
            sampledAtElapsedRealtimeMillis = window?.atMillis?.takeIf { it >= 0 },
            windowMillis = validWindow?.durationMillis,
            receivedBytes = validWindow?.receivedBytes,
            sentBytes = validWindow?.sentBytes,
            observedDownloadKbps = validWindow?.let { it.receivedBytes.toDouble() * 8 / it.durationMillis },
            observedUploadKbps = validWindow?.let { it.sentBytes.toDouble() * 8 / it.durationMillis },
            linkDownstreamHintKbps = route.downstreamKbps, linkUpstreamHintKbps = route.upstreamKbps,
            isMetered = route.metered, isVpn = route.vpn)
    }

    private fun stopLocked() {
        running = false
        generation++
        worker?.cancel()
        worker = null
        registration?.let(::unregister)
        registration = null
        route = DeviceRoute()
        if (!closed) {
            resources.counters.reset()
            observer.updateRoute(RouteAvailability.UNKNOWN)
            observer.resetMeasurements()
        }
    }

    private fun unregister(callback: AutoCloseable) {
        try { callback.close() } catch (_: Exception) { /* Late callbacks fail the session check. */ }
    }
}
