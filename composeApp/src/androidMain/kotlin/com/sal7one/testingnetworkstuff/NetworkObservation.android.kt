package com.sal7one.testingnetworkstuff

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import com.sal7one.netq.ktor.observedBy
import com.sal7one.netq.observer.AndroidRouteObservation
import com.sal7one.netq.observer.NetworkQualityObserver
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

internal actual fun observedGithubClient(provider: () -> NetworkQualityObserver?): HttpClient =
    HttpClient(OkHttp.observedBy(provider)) { githubTimeouts() }

@Composable
internal actual fun ObserveDashboardRoute(observer: NetworkQualityObserver?) {
    val context = LocalContext.current
    DisposableEffect(observer, context) {
        val routeObservation = observer?.let { AndroidRouteObservation(context, it) }
        onDispose { routeObservation?.close() }
    }
}
