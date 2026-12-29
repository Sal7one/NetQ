package com.sal7one.testingnetworkstuff

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.sal7one.netq.observer.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

internal class LiveMonitor(monitor: DashboardMonitor) {
    val observer = NetworkQualityObserver(monitor.backend, ObserverConfig(staleAfterMillis = 90_000))
    val scores = monitor.scores
    var report by mutableStateOf(observer.current())
        private set
    var history by mutableStateOf(emptyList<Double>())
        private set

    fun update(next: NetworkAssessment) {
        val estimate = next.estimatedKbps
        if (next.lastAcceptedAtMillis == null) history = emptyList()
        if (estimate != null && (next.lastAcceptedAtMillis != report.lastAcceptedAtMillis ||
                next.sampleCount != report.sampleCount)) {
            history = if (next.sampleCount <= report.sampleCount) listOf(estimate)
                else (history + estimate).takeLast(48)
        }
        report = next
    }
}

@Composable
internal fun rememberLiveMonitor(engine: Engine, github: GithubSession?, poll: Boolean): LiveMonitor? {
    if (github == null) return null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val live = remember(engine) {
        runCatching { LiveMonitor(DashboardMonitor.create(engine)) }.getOrNull()
    }
    DisposableEffect(live) {
        github.observer.value = live?.observer
        onDispose {
            github.observer.value = null
            live?.observer?.close()
        }
    }
    ObserveDashboardRoute(live?.observer)
    LaunchedEffect(live) { live?.observer?.assessments()?.collect { live.update(it) } }
    LaunchedEffect(poll, live, lifecycle, github.trigger) {
        if (!poll || live == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // The first iOS path arrives asynchronously. Don't stall on an indeterminate path.
            if (live.observer.currentConnectivity() == NetworkConnectivity.UNKNOWN) {
                withTimeoutOrNull(500) {
                    live.observer.connectivityChanges().first { it != NetworkConnectivity.UNKNOWN }
                }
            }
            live.observer.assessments().map { it.routeWarning == null }
                .distinctUntilChanged().collectLatest { available ->
                    while (available && isActive && !github.paused) {
                        github.fetch()
                        delay(github.intervalSeconds * 1000L)
                    }
                }
        }
    }
    return live
}

@Composable
internal fun MonitorScreen(engine: Engine, select: (Engine) -> Unit, replay: Boolean,
    live: LiveMonitor?, github: GithubSession?) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val frames = remember(engine, replay) {
        if (replay) runCatching { replayFrames(engine) }.getOrDefault(emptyList()) else emptyList()
    }
    var index by remember(replay) { mutableIntStateOf(0) }
    var playing by remember(replay) { mutableStateOf(true) }
    val frame = frames.getOrNull(index)
    val report = if (replay) frame?.assessment else live?.report
    val scores = if (replay) frame?.scores else live?.scores?.invoke()
    val complete = index == frames.lastIndex
    var access by remember { mutableStateOf(false) }
    var showRepos by remember { mutableStateOf(false) }
    val uri = LocalUriHandler.current
    LaunchedEffect(replay, playing, lifecycle, frames) {
        if (playing && replay) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (index < frames.lastIndex) {
                delay(500)
                index++
                if (index == frames.lastIndex) playing = false
            }
        }
    }
    if (access && github != null) AccessDialog(github) { access = false }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = gutter, verticalArrangement = rhythm) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Caption(if (replay) "SIMULATION" else "GITHUB LIVE", if (replay) Amber else Mint)
                Spacer(Modifier.weight(1f))
                Switcher(Engine.entries.map { it.label }, engine.ordinal, Modifier.width(174.dp)) {
                    select(Engine.entries[it])
                }
            }
        }
        if (report == null) {
            item { Note("This engine is unavailable. Choose the other engine to continue.", Amber) }
            return@LazyColumn
        }
        if (!replay) item { RouteStatus(report) }
        item { Dial(report.estimatedKbps, report.label(), "DOWNLOAD", report.quality.tint) }
        item {
            Panel {
                if (replay) {
                    val visible = frames.take(index + 1)
                    RateChart(visible.mapNotNull { it.assessment.estimatedKbps }, "Slowdown & recovery", "",
                        comparison = visible.map { it.inputKbps.toDouble() }, secondLabel = "Input")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Slider(index.toFloat(), { playing = false; index = it.roundToInt() },
                            Modifier.weight(1f), valueRange = 0f..frames.lastIndex.toFloat(),
                            colors = SliderDefaults.colors(inactiveTrackColor = Line))
                        TextButton(onClick = {
                            if (complete) { index = 0; playing = true } else playing = !playing
                        }) { Text(if (complete) "Restart" else if (playing) "Pause" else "Resume") }
                    }
                } else {
                    RateChart(live!!.history, "Download history",
                        report.routeWarning ?: "Waiting for an eligible transfer. Try Replay for an offline walkthrough.")
                }
                HorizontalDivider(color = Line)
                val usable = scores?.takeIf { report.quality != NetworkQuality.UNKNOWN }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Metric("Samples", report.sampleCount.toString())
                    Metric("Stability", percent(usable?.stability?.takeIf { report.sampleCount >= 4 }))
                    Metric("Confidence", percent(usable?.confidence))
                }
            }
        }
        if (replay) {
            item {
                Note("Sample ${index + 1} of ${frames.size} at 2x speed. Drag to explore the simulated drop and recovery. Switch engines to compare the same sample.")
            }
        } else if (github != null && live != null) {
            item {
                Action(when {
                    github.paused -> "Update GitHub access"
                    report.routeWarning != null -> "Waiting for internet"
                    github.loading -> "Sampling..."
                    else -> "Sample again"
                }, enabled = !github.loading && (github.paused || report.routeWarning == null)) {
                    if (github.paused) access = true else github.refresh()
                }
            }
            if (github.error != null || github.latest?.notice != null ||
                report.lastTransferResult == ObservationResult.REJECTED) item {
                github.error?.let { Note(it, Amber) }
                github.latest?.notice?.let { Note(it, Amber) }
                if (report.lastTransferResult == ObservationResult.REJECTED) {
                    Note("The last window did not meet the sampling limits. Small or very fast responses can be skipped.")
                }
            }
            item {
                Panel {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("github.com/sal7one", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton({ access = true }) { Text("Access") }
                    }
                    Note(if (github.paused || report.routeWarning != null) "Automatic requests paused." else "Automatic requests every ${github.intervalSeconds}s while visible.")
                    DataRow("Downloads", "${github.requests}   /   ${github.totalBytes / 1000} kB")
                    github.latest?.let { last ->
                        DataRow(if (last.source == GithubSampleSource.API) "Last API body" else "Last profile",
                            "${last.bytes / 1000} kB in ${last.durationMillis} ms")
                    }
                    DataRow("Evidence", report.freshness.displayName())
                    DataRow("Last window", report.lastTransferResult?.displayName() ?: "Pending")
                    HorizontalDivider(color = Line)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ live.observer.resetMeasurements() }) { Text("Reset history") }
                        // Reset the session without erasing the actual platform's route metadata.
                        TextButton(
                            onClick = { live.observer.resetMeasurements(); github.refresh() },
                            enabled = !github.paused && !github.loading && report.routeWarning == null,
                        ) { Text("Reset & sample") }
                    }
                }
            }
            val repos = github.latest?.repos.orEmpty()
            if (repos.isNotEmpty()) {
                item {
                    OutlinedButton({ showRepos = !showRepos }, Modifier.fillMaxWidth()) {
                        Text(if (showRepos) "Hide repositories" else "View ${repos.size} repositories")
                    }
                }
                if (showRepos) items(repos, key = { it.id }) { repo ->
                    Column(Modifier.fillMaxWidth().clickable {
                        if (repo.htmlUrl.startsWith("https://github.com/")) runCatching { uri.openUri(repo.htmlUrl) }
                    }.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(repo.fullName, color = Mint, style = MaterialTheme.typography.titleMedium)
                        repo.description?.let { Note(it) }
                        Note(listOfNotNull(repo.language, "${repo.stars} stars", "${repo.forks} forks",
                            "${repo.openIssues} issues", "Archived".takeIf { repo.archived }).joinToString("  /  "))
                    }
                }
            }
        }
        item {
            Panel {
                Caption("READING THE DIAL")
                Note("Each quarter is one band. Moderate starts at 150 kbps, Good at 550 kbps and Excellent at 2 Mbps. The label waits for three samples and resists brief swings.")
                Note("Stability tracks consistency from sample four. Confidence is a heuristic score. Only windows of 8 kB or more over 50 ms to 30 s at 10 kbps or faster count.")
            }
        }
    }
}

private fun percent(value: Double?) = value?.let { "${(it * 100).roundToInt()}%" } ?: "–"

@Composable
internal fun RouteStatus(report: NetworkAssessment) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Caption("DEFAULT ROUTE")
        Text(report.routeLabel(), color = when {
            report.routeWarning != null -> Amber
            report.connectivity == NetworkConnectivity.VALIDATED -> Mint
            else -> Ice
        }, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun Metric(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = Soft, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun AccessDialog(session: GithubSession, dismiss: () -> Unit) {
    var draft by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("GitHub access") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = rhythm) {
                Note("Optional. Use a read-only token for public data. Stored in memory for this session. Polls every 12s with a token or 75s without.")
                OutlinedTextField(draft, { draft = it }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), label = { Text("Token") })
                if (session.authenticated) TextButton({ session.updateToken(null); dismiss() }) { Text("Remove token") }
            }
        },
        confirmButton = {
            TextButton({ session.updateToken(draft); dismiss() },
                enabled = draft.isNotBlank() && draft.trim().all { it.code in 33..126 }) { Text("Apply") }
        },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } })
}
