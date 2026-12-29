package com.sal7one.testingnetworkstuff

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.sal7one.netq.ktor.observedBy
import com.sal7one.netq.observer.IosRouteObservation
import com.sal7one.netq.observer.NetworkQualityObserver
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

internal actual fun observedGithubClient(provider: () -> NetworkQualityObserver?): HttpClient =
    HttpClient(Darwin.observedBy(provider)) { githubTimeouts() }

@Composable
internal actual fun ObserveDashboardRoute(observer: NetworkQualityObserver?) {
    DisposableEffect(observer) {
        val routeObservation = observer?.let { IosRouteObservation(it) }
        onDispose { routeObservation?.close() }
    }
}
