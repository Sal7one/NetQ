package com.sal7one.testingnetworkstuff

import androidx.compose.runtime.Composable
import com.sal7one.netq.observer.NetworkQualityObserver
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout

internal expect fun observedGithubClient(provider: () -> NetworkQualityObserver?): HttpClient

internal fun io.ktor.client.HttpClientConfig<*>.githubTimeouts() {
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = 30_000
        connectTimeoutMillis = 10_000
        socketTimeoutMillis = 30_000
    }
}

@Composable
internal expect fun ObserveDashboardRoute(observer: NetworkQualityObserver?)
