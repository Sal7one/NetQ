package com.sal7one.testingnetworkstuff

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.yourorg.netq.device.*
import kotlinx.coroutines.CancellationException

internal actual val supportsDeviceTraffic = true

@Composable
internal actual fun DeviceTrafficPanel() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preview = LocalInspectionMode.current
    var enabled by remember { mutableStateOf(false) }
    var scope by remember { mutableStateOf(DeviceTrafficScope.THIS_APP) }
    var report by remember(scope, enabled) { mutableStateOf(DeviceTrafficReport(scope)) }
    var history by remember(scope, enabled) { mutableStateOf(emptyList<Double>()) }
    var error by remember(scope) { mutableStateOf<String?>(null) }

    LaunchedEffect(enabled, scope, lifecycle, context) {
        if (!enabled || preview) return@LaunchedEffect
        try {
            AndroidDeviceNetworkWatcher(context, DeviceWatcherConfig(scope)).use { watcher ->
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    history = emptyList()
                    try {
                        check(watcher.start())
                        watcher.reports().collect { next ->
                            val value = next.observedDownloadKbps
                            if (next.status == DeviceTrafficStatus.BASELINE ||
                                next.status == DeviceTrafficStatus.COUNTER_RESET ||
                                next.status == DeviceTrafficStatus.CLOCK_RESET ||
                                next.status == DeviceTrafficStatus.SAMPLING_GAP) history = emptyList()
                            if (value != null && next.sampledAtElapsedRealtimeMillis != report.sampledAtElapsedRealtimeMillis) {
                                history = (history + value).takeLast(48)
                            }
                            report = next
                        }
                    } finally { watcher.stop() }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = "Watcher unavailable. Check network-state permission."
            enabled = false
        } catch (_: UnsatisfiedLinkError) {
            error = "This device could not load the native monitor."
            enabled = false
        }
    }

    val assessment = report.assessment
    LazyColumn(Modifier.fillMaxSize(), contentPadding = gutter, verticalArrangement = rhythm) {
        item {
            Switcher(listOf("This app", "Whole device"), if (scope == DeviceTrafficScope.THIS_APP) 0 else 1) {
                enabled = false
                scope = if (it == 0) DeviceTrafficScope.THIS_APP else DeviceTrafficScope.WHOLE_DEVICE
            }
        }
        if (enabled) item { RouteStatus(assessment) }
        item {
            Dial(report.observedDownloadKbps, if (assessment.routeWarning != null) assessment.label()
                else report.status.displayName(), "RECEIVING", Mint)
        }
        item {
            Panel {
                if (history.isNotEmpty()) assessment.routeWarning?.let { Note(it, Amber) }
                RateChart(history, "Incoming traffic", assessment.routeWarning ?:
                    if (enabled) "Waiting for counter readings." else "Start watching to collect samples.")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Metric("Received", rate(report.observedDownloadKbps))
                    Metric("Sent", rate(report.observedUploadKbps))
                    Metric("Quality", assessment.label())
                }
            }
        }
        item {
            Action(if (enabled) "Stop watching" else "Start watching", !preview) {
                error = null
                enabled = !enabled
            }
        }
        error?.let { item { Note(it, Amber) } }
        item {
            Panel {
                Text(if (scope == DeviceTrafficScope.THIS_APP) "This app's UID" else "All apps and interfaces",
                    style = MaterialTheme.typography.titleMedium)
                Note("Android byte counters, sampled every second while this screen is active. No test downloads. Idle traffic cannot reveal spare capacity.")
                if (enabled) {
                    DataRow("Route", assessment.routeAvailability.displayName())
                    DataRow("Internet", assessment.internetValidation.displayName())
                    DataRow("Evidence", assessment.freshness.displayName())
                    report.isMetered?.let { DataRow("Metered", if (it) "Yes" else "No") }
                    report.isVpn?.let { DataRow("VPN", if (it) "Yes" else "No") }
                }
            }
        }
    }
}
