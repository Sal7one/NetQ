package com.sal7one.testingnetworkstuff

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sal7one.netq.observer.*
import com.yourorg.netq.NativeNetworkQualityMonitor
import com.yourorg.netq.asQualityBackend
import com.yourorg.netq.nonnative.PureKotlinNetworkQualityMonitor
import com.yourorg.netq.nonnative.asQualityBackend as kotlinBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.roundToInt

internal enum class Engine(val label: String) { NATIVE("C++"), KOTLIN("Kotlin") }

internal data class Scores(val stability: Double, val confidence: Double)

internal class DashboardMonitor private constructor(
    val backend: QualityBackend,
    val scores: () -> Scores,
) {
    companion object {
        fun create(engine: Engine): DashboardMonitor = when (engine) {
            Engine.NATIVE -> NativeNetworkQualityMonitor().let { monitor ->
                DashboardMonitor(monitor.asQualityBackend()) {
                    monitor.current().let { Scores(it.stability, it.confidence) }
                }
            }
            Engine.KOTLIN -> PureKotlinNetworkQualityMonitor().let { monitor ->
                DashboardMonitor(monitor.kotlinBackend()) {
                    monitor.current().let { Scores(it.stability, it.confidence) }
                }
            }
        }
    }
}

internal data class ReplayFrame(val inputKbps: Int, val assessment: NetworkAssessment, val scores: Scores)

// Simulated one-second windows. Only the input is scripted. Both engines run their real policy.
internal fun replayFrames(engine: Engine): List<ReplayFrame> {
    val monitor = DashboardMonitor.create(engine)
    var clock = 0L
    val observer = NetworkQualityObserver(monitor.backend, ObserverConfig(refreshIntervalMillis = 0)) { clock }
    return observer.use {
        val inputs = listOf(4200, 5100, 3900, 4700, 4100, 5200) +
            List(14) { listOf(100, 80, 130, 90)[it % 4] } +
            List(32) { listOf(6300, 4500, 5900, 5200, 7200, 6100, 5600)[it % 7] }
        inputs.map { kbps ->
            val token = observer.beginTransfer()
            clock += 1000
            observer.recordTransfer(token, kbps * 125L, 1000)
            ReplayFrame(kbps, observer.current(), monitor.scores())
        }
    }
}

internal fun rateValue(kbps: Double?): String = when {
    kbps == null -> "–"
    kbps >= 1000 -> ((kbps / 100).roundToInt() / 10.0).toString()
    kbps > 0 && kbps < 1 -> "<1"
    else -> kbps.roundToInt().toString()
}

internal fun rateUnit(kbps: Double?): String = if (kbps != null && kbps < 1000) "kbps" else "Mbps"
internal fun rate(kbps: Double?) = if (kbps == null) "Pending" else "${rateValue(kbps)} ${rateUnit(kbps)}"

internal fun NetworkAssessment.label() = when (reason) {
    AssessmentReason.NO_ROUTE -> "Offline"
    AssessmentReason.LIMITED_ROUTE -> when (connectivity) {
        NetworkConnectivity.CAPTIVE_PORTAL -> "Sign in"
        NetworkConnectivity.SUSPENDED -> "Suspended"
        else -> "Unverified"
    }
    AssessmentReason.STALE_MEASUREMENTS -> "Stale"
    AssessmentReason.INSUFFICIENT_SAMPLES -> "Learning $sampleCount/3"
    AssessmentReason.RECENT_MEASUREMENT -> quality.displayName()
    else -> "Waiting"
}

internal val NetworkAssessment.routeWarning: String?
    get() = when (connectivity) {
        NetworkConnectivity.OFFLINE -> "No network available. Waiting for a connection."
        NetworkConnectivity.CAPTIVE_PORTAL -> "Sign in to the network to continue."
        NetworkConnectivity.SUSPENDED -> "Data is temporarily suspended on this network."
        NetworkConnectivity.UNVALIDATED -> "Internet access is unverified. This network may only provide local access."
        else -> null
    }

internal fun NetworkAssessment.routeLabel(): String {
    val name = when (transport) {
        NetworkTransport.UNKNOWN -> "Network"
        NetworkTransport.WIFI -> "Wi-Fi"
        NetworkTransport.VPN -> "VPN"
        else -> transport.displayName()
    }
    return when (connectivity) {
        NetworkConnectivity.UNKNOWN -> "Checking network"
        NetworkConnectivity.OFFLINE -> "Offline"
        NetworkConnectivity.CONNECTED -> "$name connected"
        NetworkConnectivity.UNVALIDATED -> "$name unverified"
        NetworkConnectivity.CAPTIVE_PORTAL -> "$name sign-in"
        NetworkConnectivity.SUSPENDED -> "$name suspended"
        NetworkConnectivity.VALIDATED -> "$name validated"
    }
}

internal fun Enum<*>.displayName() = name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }

// A client session outlives the selected screen and engine. Only live HTTP sees this provider.
internal class GithubSession : AutoCloseable {
    val observer = MutableStateFlow<NetworkQualityObserver?>(null)
    private val api = GithubApi(client = observedGithubClient { observer.value })
    private var token by mutableStateOf<String?>(null)
    val authenticated get() = token != null
    val intervalSeconds get() = if (authenticated) 12 else 75
    var paused by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var latest by mutableStateOf<GithubFetchResult?>(null)
        private set
    var requests by mutableStateOf(0)
        private set
    var totalBytes by mutableStateOf(0L)
        private set
    var trigger by mutableStateOf(0)
        private set

    fun updateToken(value: String?) {
        token = value?.trim()?.ifBlank { null }
        paused = false
        error = null
        refresh()
    }

    fun refresh() { trigger++ }

    suspend fun fetch() {
        loading = true
        error = null
        try {
            val result = api.fetchUserRepos("sal7one", accessToken = token)
            latest = result
            requests++
            totalBytes += result.bytes
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (invalid: GithubAuthenticationException) {
            paused = true
            error = invalid.message
        } catch (_: Exception) {
            error = "GitHub unavailable. Try again or use Replay offline."
        } finally {
            loading = false
        }
    }

    override fun close() {
        observer.value = null
        token = null
        api.close()
    }
}
