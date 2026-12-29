package com.sal7one.netq.observer

/**
 * Follows the default path asynchronously until this observer closes. Call once at
 * construction. A failed registration closes the observer. A path does not validate internet.
 */
fun NetworkQualityObserver.observeRoutes(): NetworkQualityObserver =
    attachRoute { IosRouteObservation(this) }
