package com.sal7one.testingnetworkstuff

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.dp
import com.sal7one.netq.streaming.*
import io.ktor.http.Url
import kotlin.math.roundToInt

internal data class StreamPlayerStatus(
    val atMs: Long,
    val phase: PlaybackPhase,
    val bufferedMs: Long = 0,
    val videoKbps: Double = 0.0,
    val variant: String? = null,
    val droppedFrames: Int? = null,
    val error: String? = null,
    val seeking: Boolean = false,
)

internal expect fun streamNowMs(): Long

@Composable
internal expect fun PlatformStreamingPlayer(url: String, controlled: Boolean, playing: Boolean,
    controller: StreamingController, onTransfer: (MediaTransfer) -> Unit, onStatus: (StreamPlayerStatus) -> Unit,
    onRouteChanged: () -> Unit, modifier: Modifier)

private const val HLS_SAMPLE = "https://storage.googleapis.com/shaka-demo-assets/angel-one-hls/hls.m3u8"
private const val DASH_SAMPLE = "https://storage.googleapis.com/shaka-demo-assets/angel-one/dash.mpd"

internal fun validStreamUrl(url: String): Boolean {
    if (!url.startsWith("https://") || url.any { it.isWhitespace() || it == '\\' || it.isISOControl() }) return false
    val authority = url.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
    return authority.isNotEmpty() && '@' !in authority && runCatching {
        val parsed = Url(url)
        parsed.host.isNotEmpty() && parsed.user == null && parsed.password == null
    }.getOrDefault(false)
}

@Composable
internal fun StreamingLab() {
    val preview = LocalInspectionMode.current
    var url by remember { mutableStateOf(HLS_SAMPLE) }
    var activeUrl by remember { mutableStateOf<String?>(null) }
    var controlled by remember { mutableStateOf(true) }
    var engine by remember { mutableStateOf(Engine.KOTLIN) }
    var playing by remember { mutableStateOf(false) }
    var session by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var status by remember(session) { mutableStateOf<StreamPlayerStatus?>(null) }
    var metrics by remember(session) { mutableStateOf(PlaybackMetrics()) }
    val controller = remember(session) { StreamingController() }
    val advice by key(controller) { remember { controller.assessments() }.collectAsState() }
    val tracker = remember(session) { PlaybackMetricsTracker(streamNowMs()) }
    val backend = remember(session) {
        if (activeUrl == null) null else runCatching {
            DashboardMonitor.create(engine).backend.apply { reset(streamNowMs()) }
        }.getOrNull()
    }
    DisposableEffect(backend) { onDispose { backend?.close() } }

    fun stop() {
        playing = false
        activeUrl = null
        session++
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val videoHeight = minOf(maxHeight * 0.39f, 230.dp)
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            // Scrolling diagnostics must never dispose a playing surface.
            activeUrl?.let { source ->
                key(session) {
                    PlatformStreamingPlayer(source, controlled, playing, controller,
                        onTransfer = { transfer ->
                            if (!transfer.fromCache) {
                                tracker.addNetworkBytes(transfer.bytes)
                                if (transfer.outcome == TransferOutcome.SUCCESS || transfer.outcome == TransferOutcome.PROGRESS) {
                                    backend?.record(transfer.bytes, transfer.durationMs, transfer.atMs)
                                }
                            }
                        },
                        onStatus = {
                            status = it
                            metrics = tracker.update(it.atMs, it.phase, it.variant, it.videoKbps, it.seeking)
                        },
                        onRouteChanged = {
                            // The platform resets the controller and its own media counters together.
                            backend?.reset(streamNowMs())
                            status = null
                        },
                        modifier = Modifier.fillMaxWidth().height(videoHeight).clip(RoundedCornerShape(16.dp)))
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 24.dp),
                verticalArrangement = rhythm) {
                Switcher(listOf("Stock player", "NetQ adaptive"), if (controlled) 1 else 0) {
                    stop()
                    controlled = it == 1
                }
                if (activeUrl != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button({ playing = !playing }, Modifier.weight(1f)) { Text(if (playing) "Pause" else "Resume") }
                        OutlinedButton({ stop() }, Modifier.weight(1f)) { Text("Stop") }
                    }
                    val estimate = status?.let { controller.estimate(streamNowMs()) }
                    val diagnostic = backend?.current()
                    Panel {
                        Caption(status?.phase?.displayName()?.uppercase() ?: "LOADING", Mint)
                        status?.error?.let { Note(it, Amber) }
                        DataRow("Playing", rate(status?.videoKbps?.takeIf { it > 0 }))
                        status?.variant?.let { DataRow("Format", it) }
                        DataRow("Buffer", "${(status?.bufferedMs ?: 0) / 1000.0} s")
                        if (controlled) advice?.let {
                            DataRow("Video budget", rate(it.safeVideoKbps), Mint)
                            DataRow("Policy", it.reason.displayName())
                        }
                        DataRow("Estimate", rate(estimate?.estimatedKbps))
                        DataRow("Evidence", estimate?.freshness?.displayName() ?: "Pending")
                        DataRow("Samples / failures", "${estimate?.sampleCount ?: 0} / ${estimate?.consecutiveFailures ?: 0}")
                        DataRow("${engine.label} diagnostic", diagnostic?.let {
                            "${it.quality.displayName()} / ${rate(it.estimatedKbps)}"
                        } ?: "Unavailable")
                        HorizontalDivider(color = Line)
                        DataRow("Startup", metrics.startupMs?.let { "$it ms" } ?: "Pending")
                        DataRow("Rebuffer", "${metrics.rebufferMs} ms / ${metrics.rebufferCount} events")
                        DataRow("Rebuffer ratio", "${(metrics.rebufferRatio * 1000).roundToInt() / 10.0}%")
                        DataRow("Switches", metrics.qualitySwitches.toString())
                        DataRow("Played average", rate(metrics.averageVideoKbps))
                        DataRow("Network", "${metrics.downloadedBytes / 1000} kB")
                        status?.droppedFrames?.let { DataRow("Dropped frames", it.toString()) }
                    }
                }
                Panel {
                    Text("Media source", style = MaterialTheme.typography.titleLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ url = HLS_SAMPLE }) { Text("HLS sample") }
                        if (supportsDash) OutlinedButton({ url = DASH_SAMPLE }) { Text("DASH sample") }
                    }
                    OutlinedTextField(url, { url = it; message = null }, modifier = Modifier.fillMaxWidth(),
                        label = { Text("HTTPS manifest") }, singleLine = true)
                    message?.let { Note(it, Amber) }
                    Action(if (activeUrl == null) "Start playback" else "Restart playback", !preview) {
                        val source = url.trim()
                        if (!validStreamUrl(source)) {
                            message = "Enter an HTTPS media URL without credentials."
                        } else {
                            message = null
                            activeUrl = source
                            session++
                            playing = true
                        }
                    }
                    Note(if (supportsDash) "Plays external media over HLS or DASH using Media3."
                        else "Plays HLS using AVPlayer. NetQ suggests a bitrate cap.")
                }
                TraceComparison()
                Panel {
                    Caption("DIAGNOSTIC ENGINE")
                    Switcher(Engine.entries.map { it.label }, engine.ordinal) { stop(); engine = Engine.entries[it] }
                    Note("This second estimate is for comparison only. Changing the engine or player stops playback.")
                }
            }
        }
    }
}

@Composable
private fun TraceComparison() {
    var results by remember { mutableStateOf<Map<ReplayPolicy, ReplayResult>>(emptyMap()) }
    Panel {
        Caption("OFFLINE SIMULATION", Amber)
        Text("Three seconds offline", style = MaterialTheme.typography.titleLarge)
        Note("30 segments. A drop from 8 Mbps to 500 kbps, an outage, then recovery at 4 Mbps. Compare NetQ with a last-transfer rule.")
        if (results.isEmpty()) {
            OutlinedButton({
                val trace = listOf(NetworkPeriod(20_000, 8_000.0), NetworkPeriod(10_000, 500.0),
                    NetworkPeriod(3_000, 0.0), NetworkPeriod(180_000, 4_000.0, 250))
                val variants = listOf(VideoVariant("180p", 250.0), VideoVariant("360p", 1_000.0), VideoVariant("1080p", 4_000.0))
                results = ReplayPolicy.entries.associateWith { TraceReplay.run(trace, variants, it, segments = 30) }
            }, Modifier.fillMaxWidth()) { Text("Run comparison") }
        }
        results.forEach { (policy, result) ->
            HorizontalDivider(color = Line)
            val m = result.metrics
            Text(if (policy == ReplayPolicy.NETQ) "NetQ" else "Last transfer", color = if (policy == ReplayPolicy.NETQ) Mint else Ice)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Metric("Startup", "${m.startupMs} ms")
                Metric("Rebuffer", "${m.rebufferMs} ms")
                Metric("Switches", m.qualitySwitches.toString())
            }
            DataRow("Average played", rate(m.averageVideoKbps))
        }
    }
}

internal expect val supportsDash: Boolean
