package com.sal7one.netq.observer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * Publishes the app's current default route synchronously, then observes changes.
 * Requires ACCESS_NETWORK_STATE. Close before the observer; this does not own it.
 */
class AndroidRouteObservation(
    context: Context,
    observer: NetworkQualityObserver,
) : AutoCloseable {
    private val tracker: AndroidRouteTracker

    init {
        val app = context.applicationContext
        val manager = app.connectivityManager()
        tracker = AndroidRouteTracker(observer, Build.VERSION.SDK_INT, manager::readRoute) { listener ->
            manager.registerRoutes(app, listener)
        }
    }

    override fun close() = tracker.close()
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun ConnectivityManager.registerRoutes(app: Context, tracker: AndroidRouteTracker): AutoCloseable {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = tracker.available(network.networkHandle)
            override fun onLost(network: Network) = tracker.lost(network.networkHandle)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                tracker.capabilities(network.route(capabilities))
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                tracker.blocked(network.networkHandle, blocked)
        }
        registerDefaultNetworkCallback(callback)
        return AutoCloseable { unregisterNetworkCallback(callback) }
    }

    // API 23 callbacks describe all matching networks, not necessarily the default.
    // The broadcast also catches a default switch between two already available networks.
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = tracker.requestRefresh()
        override fun onLost(network: Network) = tracker.requestRefresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            tracker.requestRefresh()
    }
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isInitialStickyBroadcast) tracker.requestRefresh()
        }
    }
    val request = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
    registerNetworkCallback(request, callback)
    try {
        app.registerReceiver(receiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
    } catch (failure: Throwable) {
        runCatching { unregisterNetworkCallback(callback) }.onFailure(failure::addSuppressed)
        throw failure
    }
    return AutoCloseable {
        try { app.unregisterReceiver(receiver) } finally { unregisterNetworkCallback(callback) }
    }
}

private val registering = AutoCloseable {}

/** Serializes startup, ordered default callbacks and legacy snapshots. */
internal class AndroidRouteTracker(
    private val observer: NetworkQualityObserver,
    private val sdk: Int,
    private val readRoute: () -> AndroidRoute,
    private val executor: Executor = Dispatchers.IO.asExecutor(),
    register: (AndroidRouteTracker) -> AutoCloseable,
) : AutoCloseable {
    private val lock = Any()
    private var current: AndroidRoute? = null
    private var published: AndroidRoute? = null
    private var blocked = false
    private var reading = true
    private var invalidated = false
    private val registration = AtomicReference<AutoCloseable?>(registering)
    private val closed get() = registration.get() == null

    init {
        try {
            val subscription = register(this)
            if (registration.compareAndSet(registering, subscription)) initialize() else subscription.close()
        } catch (failure: Throwable) {
            runCatching { close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    private fun initialize() {
        // Subscribe first. A callback during the binder read can already have newer data.
        val initial = readRoute()
        synchronized(lock) {
            if (current == null || (current?.handle == initial.handle && needsCapabilities())) update(initial)
            reading = false
            if (invalidated) requestRefresh()
        }
    }

    fun available(handle: Long) = synchronized(lock) {
        if (closed) return@synchronized
        if (current?.handle != handle) update(AndroidRoute(handle))
        // Only O+ guarantees a capabilities event immediately after onAvailable.
        if (sdk < Build.VERSION_CODES.O && needsCapabilities()) requestRefresh()
    }

    fun capabilities(route: AndroidRoute) = synchronized(lock) {
        if (!closed && current?.handle == route.handle) update(route)
    }

    fun lost(handle: Long) = synchronized(lock) {
        if (!closed && current?.handle == handle) update(AndroidRoute())
    }

    fun blocked(handle: Long, value: Boolean) = synchronized(lock) {
        if (closed || current?.handle != handle || blocked == value) return@synchronized
        blocked = value
        publish()
    }

    private fun needsCapabilities() = current?.handle != null && current?.validation == InternetValidation.UNKNOWN

    // Coalesce legacy signals without querying ConnectivityManager on the callback thread.
    fun requestRefresh() = synchronized(lock) {
        if (closed) return@synchronized
        invalidated = true
        if (!reading) {
            reading = true
            executor.execute(::refresh)
        }
    }

    private fun refresh() {
        synchronized(lock) {
            invalidated = false
            if (closed || (sdk >= Build.VERSION_CODES.N && !needsCapabilities())) {
                reading = false
                return
            }
        }
        val snapshot = try {
            readRoute()
        } catch (_: RuntimeException) {
            // A failed binder read is not evidence of route loss. Retry on the next signal.
            null
        }
        synchronized(lock) {
            reading = false
            if (closed) return
            if (invalidated) requestRefresh()
            else if (snapshot != null &&
                (sdk < Build.VERSION_CODES.N || (needsCapabilities() && current?.handle == snapshot.handle))) {
                update(snapshot)
            }
        }
    }

    private fun update(route: AndroidRoute) {
        if (current?.handle != route.handle) blocked = false
        current = route
        publish()
    }

    private fun publish() {
        // activeNetwork is null when access is blocked for this caller.
        val route = if (blocked) AndroidRoute() else current ?: return
        if (closed || published == route) return
        published = route
        observer.updateRoute(route.availability, route.handle?.toString(), route.validation, route.transport)
    }

    override fun close() {
        // A synchronous collector can close the observer while another callback holds
        // lock and is waiting for the observer. Never acquire lock on the close path.
        registration.getAndSet(null)?.close()
    }
}
