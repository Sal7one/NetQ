package com.sal7one.netq.observer

import android.content.Context

/**
 * Reads and follows the app's default route until this observer closes. Requires
 * ACCESS_NETWORK_STATE. Call once at construction. A failed registration closes the observer.
 */
fun NetworkQualityObserver.observeRoutes(context: Context): NetworkQualityObserver =
    attachRoute { AndroidRouteObservation(context, this) }
