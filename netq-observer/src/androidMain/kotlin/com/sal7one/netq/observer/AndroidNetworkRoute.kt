package com.sal7one.netq.observer

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Synchronously reads the app's default route. Requires ACCESS_NETWORK_STATE.
 * Does not register callbacks, probe a server, or measure throughput.
 */
fun currentNetworkRoute(context: Context): NetworkAssessment =
    context.connectivityManager().readRoute().assessment()

/** Android's internet evidence, not a guarantee that a particular service is reachable. */
fun NetworkCapabilities.netqValidation(): InternetValidation =
    androidValidation(Build.VERSION.SDK_INT, ::hasCapability)

/** A VPN takes precedence over any underlying transports Android also reports. */
fun NetworkCapabilities.netqTransport(): NetworkTransport = androidTransport(::hasTransport)

internal inline fun androidValidation(sdk: Int, has: (Int) -> Boolean): InternetValidation = when {
    has(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> InternetValidation.CAPTIVE_PORTAL
    sdk >= Build.VERSION_CODES.P && !has(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) ->
        InternetValidation.SUSPENDED
    has(NetworkCapabilities.NET_CAPABILITY_INTERNET) && has(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ->
        InternetValidation.VALIDATED
    else -> InternetValidation.NOT_VALIDATED
}

internal inline fun androidTransport(has: (Int) -> Boolean): NetworkTransport = when {
    has(NetworkCapabilities.TRANSPORT_VPN) -> NetworkTransport.VPN
    has(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransport.WIFI
    has(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransport.CELLULAR
    has(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransport.ETHERNET
    else -> NetworkTransport.OTHER
}

internal fun Context.connectivityManager(): ConnectivityManager =
    applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

@SuppressLint("MissingPermission")
internal fun ConnectivityManager.readRoute(): AndroidRoute {
    val network = activeNetwork ?: return AndroidRoute()
    return network.route(getNetworkCapabilities(network))
}

internal fun Network.route(capabilities: NetworkCapabilities?) = AndroidRoute(
    networkHandle,
    capabilities?.netqValidation() ?: InternetValidation.UNKNOWN,
    capabilities?.netqTransport() ?: NetworkTransport.UNKNOWN,
)

internal data class AndroidRoute(
    val handle: Long? = null,
    val validation: InternetValidation = InternetValidation.UNKNOWN,
    val transport: NetworkTransport = NetworkTransport.UNKNOWN,
) {
    val availability: RouteAvailability
        get() = if (handle == null) RouteAvailability.NO_DEFAULT_ROUTE else RouteAvailability.HAS_DEFAULT_ROUTE

    fun assessment() = NetworkAssessment(
        routeAvailability = availability,
        internetValidation = validation,
        transport = transport,
        reason = when {
            handle == null -> AssessmentReason.NO_ROUTE
            validation.limited -> AssessmentReason.LIMITED_ROUTE
            else -> AssessmentReason.NO_MEASUREMENTS
        },
    )
}
