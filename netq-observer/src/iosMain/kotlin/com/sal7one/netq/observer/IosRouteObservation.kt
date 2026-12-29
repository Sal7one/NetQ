@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.sal7one.netq.observer

import platform.Foundation.NSUUID
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_loopback
import platform.Network.nw_interface_type_other
import platform.Network.nw_interface_type_t
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_get_status
import platform.Network.nw_path_is_equal
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_cancel_handler
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_invalid
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_status_t
import platform.Network.nw_path_status_unsatisfied
import platform.Network.nw_path_t
import platform.Network.nw_path_uses_interface_type
import platform.darwin.dispatch_queue_create
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Starts passive default-path observation. The first snapshot arrives asynchronously.
 * A usable path does not validate internet access. Retain and close before [observer].
 * Closing detaches queued callbacks without waiting for a publication already in progress.
 */
class IosRouteObservation(observer: NetworkQualityObserver) : AutoCloseable {
    private val updates = IosRouteUpdates(observer)
    private var monitor = startPathMonitor(updates)

    override fun close() {
        if (updates.stop()) {
            nw_path_monitor_cancel(monitor)
            monitor = null
        }
    }
}

private fun startPathMonitor(updates: IosRouteUpdates): nw_path_monitor_t {
    val monitor = checkNotNull(nw_path_monitor_create())
    val queue = checkNotNull(dispatch_queue_create("com.sal7one.netq.observer.route", null))
    nw_path_monitor_set_queue(monitor, queue)
    // nw_path_t is an Objective-C object. Hold one strong reference on the serial queue,
    // not a borrowed pointer. Neither block captures the monitor or its owner.
    var previous: nw_path_t = null
    nw_path_monitor_set_cancel_handler(monitor) { previous = null }
    nw_path_monitor_set_update_handler(monitor) { path ->
        val status = path?.let { nw_path_get_status(it) } ?: nw_path_status_invalid
        val samePath = status == nw_path_status_satisfied && previous != null && nw_path_is_equal(previous, path)
        previous = path.takeIf { status == nw_path_status_satisfied }
        val transport = if (status == nw_path_status_satisfied) {
            iosPathTransport { nw_path_uses_interface_type(path, it) }
        } else NetworkTransport.UNKNOWN
        updates.update(status, samePath, transport)
    }
    nw_path_monitor_start(monitor)
    return monitor
}

internal inline fun iosPathTransport(uses: (nw_interface_type_t) -> Boolean): NetworkTransport = when {
    uses(nw_interface_type_wifi) -> NetworkTransport.WIFI
    uses(nw_interface_type_cellular) -> NetworkTransport.CELLULAR
    uses(nw_interface_type_wired) -> NetworkTransport.ETHERNET
    uses(nw_interface_type_other) || uses(nw_interface_type_loopback) -> NetworkTransport.OTHER
    else -> NetworkTransport.UNKNOWN
}

@OptIn(ExperimentalAtomicApi::class)
internal class IosRouteUpdates(observer: NetworkQualityObserver) {
    private val target = AtomicReference<NetworkQualityObserver?>(observer)
    // Only the serial path queue updates the identity. close() may run on any thread.
    private var identity: String? = null

    fun update(status: nw_path_status_t, samePath: Boolean, transport: NetworkTransport) {
        val availability = when (status) {
            nw_path_status_satisfied -> RouteAvailability.HAS_DEFAULT_ROUTE
            nw_path_status_unsatisfied -> RouteAvailability.NO_DEFAULT_ROUTE
            nw_path_status_satisfiable -> RouteAvailability.UNKNOWN // A request may bring up the path.
            else -> RouteAvailability.UNKNOWN
        }
        // Different paths can use the same transport. Never reuse an identity across monitor lifetimes.
        identity = when {
            availability != RouteAvailability.HAS_DEFAULT_ROUTE -> null
            samePath && identity != null -> identity
            else -> NSUUID().UUIDString
        }
        // Publication can synchronously invoke a collector that closes this observation.
        val observer = target.load() ?: return
        observer.updateRoute(availability, identity, InternetValidation.UNKNOWN, transport)
    }

    fun stop(): Boolean = target.exchange(null) != null
}
