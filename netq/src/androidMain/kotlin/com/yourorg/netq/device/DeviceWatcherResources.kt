package com.yourorg.netq.device

import android.Manifest
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.sal7one.netq.observer.InternetValidation
import com.sal7one.netq.observer.NetworkTransport
import com.sal7one.netq.observer.QualityBackend
import com.sal7one.netq.observer.RouteAvailability
import com.sal7one.netq.observer.netqTransport
import com.sal7one.netq.observer.netqValidation
import com.yourorg.netq.NativeNetworkQualityMonitor
import com.yourorg.netq.asQualityBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal data class DeviceRoute(
    val identity: String? = null,
    val availability: RouteAvailability = RouteAvailability.UNKNOWN,
    val validation: InternetValidation = InternetValidation.UNKNOWN,
    val downstreamKbps: Int? = null,
    val upstreamKbps: Int? = null,
    val metered: Boolean? = null,
    val vpn: Boolean? = null,
    val transport: NetworkTransport = NetworkTransport.UNKNOWN,
) {
    // Match the observer's route boundary even before it has accepted a sample.
    // The first positive capabilities can simply complete an earlier onAvailable.
    fun invalidatesWindow(previous: DeviceRoute): Boolean =
        availability != previous.availability || identity != previous.identity ||
            (previous.transport != NetworkTransport.UNKNOWN && transport != previous.transport) ||
            (validation != previous.validation &&
                (previous.validation != InternetValidation.UNKNOWN || validation != InternetValidation.VALIDATED))
}

internal class DeviceWatcherResources(
    val backend: QualityBackend,
    val counters: TrafficCounters,
    val clock: () -> Long,
    val registerRoute: ((DeviceRoute) -> Unit) -> AutoCloseable,
    val automaticPolling: Boolean = true,
    val pollingDispatcher: CoroutineDispatcher = Dispatchers.Default,
)

/** One per registration. Blocked callers have no usable default, even if the network survives. */
internal class DeviceRouteEvents(private val listener: (DeviceRoute) -> Unit) {
    private val offline = DeviceRoute(availability = RouteAvailability.NO_DEFAULT_ROUTE)
    private var current: DeviceRoute? = null
    private var blocked = false

    @Synchronized fun available(route: DeviceRoute) {
        if (current != null && current?.identity == route.identity) return
        current = route
        blocked = false
        listener(route)
    }

    @Synchronized fun capabilities(route: DeviceRoute) {
        if (current?.identity != route.identity) return
        current = route
        if (!blocked) listener(route)
    }

    @Synchronized fun blocked(identity: String, value: Boolean) {
        val route = current ?: return
        if (route.identity != identity || blocked == value) return
        blocked = value
        listener(if (value) offline else route)
    }

    @Synchronized fun lost(identity: String) {
        if (current?.identity == identity) available(offline)
    }
}

@TargetApi(24)
internal fun androidDeviceResources(context: Context, config: DeviceWatcherConfig): DeviceWatcherResources {
    require(Build.VERSION.SDK_INT >= 24) { "Device watching requires Android 7.0/API 24" }
    val app = context.applicationContext
    if (app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
        throw SecurityException("Device watching requires ACCESS_NETWORK_STATE in the app manifest")
    }
    val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val counters = NativeTrafficCounters(
        if (config.scope == DeviceTrafficScope.WHOLE_DEVICE) -1 else Process.myUid(),
        config.monitorConfig.maxDurationMillis,
    )
    val backend = try { NativeNetworkQualityMonitor(config.monitorConfig).asQualityBackend() }
    catch (failure: Throwable) { counters.close(); throw failure }
    return DeviceWatcherResources(backend, counters, SystemClock::elapsedRealtime, registerRoute = { listener ->
        val events = DeviceRouteEvents(listener)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = events.available(deviceRoute(network, null))
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                events.capabilities(deviceRoute(network, capabilities))
            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                events.blocked(network.networkHandle.toString(), blocked)
            override fun onLost(network: Network) = events.lost(network.networkHandle.toString())
        }
        // Subscribe first to avoid missing a loss. Serialize the initial snapshot with callbacks;
        // never query ConnectivityManager synchronously from a network callback.
        val registration = AutoCloseable { manager.unregisterNetworkCallback(callback) }
        synchronized(events) {
            manager.registerDefaultNetworkCallback(callback)
            try {
                val network = manager.activeNetwork
                events.available(deviceRoute(network, network?.let(manager::getNetworkCapabilities)))
            } catch (failure: Throwable) {
                runCatching { registration.close() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
        registration
    })
}

private fun deviceRoute(network: Network?, caps: NetworkCapabilities?): DeviceRoute = DeviceRoute(
    identity = network?.networkHandle?.toString(),
    availability = if (network == null) RouteAvailability.NO_DEFAULT_ROUTE else RouteAvailability.HAS_DEFAULT_ROUTE,
    validation = caps?.netqValidation() ?: InternetValidation.UNKNOWN,
    transport = caps?.netqTransport() ?: NetworkTransport.UNKNOWN,
    downstreamKbps = caps?.linkDownstreamBandwidthKbps?.takeIf { it > 0 },
    upstreamKbps = caps?.linkUpstreamBandwidthKbps?.takeIf { it > 0 },
    metered = caps?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) },
    vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
)
