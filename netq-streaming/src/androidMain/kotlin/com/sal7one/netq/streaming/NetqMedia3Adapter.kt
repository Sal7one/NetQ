package com.sal7one.netq.streaming

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.source.chunk.MediaChunkIterator
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.BaseTrackSelection
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.io.IOException

/** Use this factory only for media playback; local/cache DataSources are not measured as network. */
@UnstableApi
class NetqMedia3Adapter(
    val controller: StreamingController = StreamingController(),
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val onTransfer: (MediaTransfer) -> Unit = {},
) {
    fun dataSourceFactory(context: Context): DataSource.Factory {
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(10_000).setReadTimeoutMs(8_000)
        return DefaultDataSource.Factory(context, DataSource.Factory {
            RecordingHttpSource(http.createDataSource(), nowMs, controller::generation) { transfer, epoch, expected ->
                controller.recordMediaWindow(transfer, epoch, expected)
                // Telemetry must not turn a successful video read into a playback failure.
                if (epoch == controller.generation()) runCatching { onTransfer(transfer) }
            }
        })
    }

    fun trackSelectionFactory(): ExoTrackSelection.Factory = object : ExoTrackSelection.Factory {
        private val standard = AdaptiveTrackSelection.Factory()
        override fun createTrackSelections(definitions: Array<out ExoTrackSelection.Definition?>,
            bandwidthMeter: BandwidthMeter, mediaPeriodId: MediaPeriodId, timeline: Timeline): Array<ExoTrackSelection?> {
            val result = standard.createTrackSelections(definitions, bandwidthMeter, mediaPeriodId, timeline)
            val audio = definitions.filterNotNull().filter { it.group.type == C.TRACK_TYPE_AUDIO }
                .flatMap { definition -> definition.tracks.map { definition.group.getFormat(it).let { format ->
                    maxOf(format.peakBitrate, format.averageBitrate)
                } } }
                .filter { it > 0 }.maxOrNull()?.div(1000.0) ?: 128.0
            definitions.forEachIndexed { index, definition ->
                if (definition != null && definition.group.type == C.TRACK_TYPE_VIDEO && definition.tracks.size > 1 &&
                    definition.tracks.all { definition.group.getFormat(it).let { format -> maxOf(format.peakBitrate, format.averageBitrate) > 0 } }) {
                    result[index] = NetqSelection(definition, controller, nowMs, audio)
                }
            }
            return result
        }
    }
}

@UnstableApi
private class NetqSelection(definition: ExoTrackSelection.Definition, private val controller: StreamingController,
    private val nowMs: () -> Long, private val audioKbps: Double) :
    BaseTrackSelection(definition.group, definition.tracks, definition.type) {
    private var selected = length - 1
    private var speed = 1.0
    private var rebuffering = false
    private var reason = C.SELECTION_REASON_INITIAL
    private var decision: StreamingDecision? = null

    override fun getSelectedIndex(): Int = selected
    override fun getSelectionReason(): Int = reason
    override fun getSelectionData(): Any? = decision
    override fun onPlaybackSpeed(playbackSpeed: Float) { speed = playbackSpeed.toDouble() }
    override fun onRebuffer() { rebuffering = true }

    override fun updateSelectedTrack(playbackPositionUs: Long, bufferedDurationUs: Long,
        availableDurationUs: Long, queue: List<MediaChunk>, mediaChunkIterators: Array<out MediaChunkIterator>) {
        val now = nowMs()
        val formats = (0 until length).filter { !isTrackExcluded(it, now) }.map { index ->
            val format = getFormat(index)
            VideoVariant(index.toString(), maxOf(format.peakBitrate, format.averageBitrate) / 1000.0,
                format.width.coerceAtLeast(0), format.height.coerceAtLeast(0))
        }
        if (formats.isEmpty()) return
        val iterator = mediaChunkIterators.getOrNull(selected)
        val segmentMs = if (iterator != null && iterator.next())
            ((iterator.chunkEndTimeUs - iterator.chunkStartTimeUs) / 1000).coerceAtLeast(1) else 4_000L
        val state = PlaybackState(now, (bufferedDurationUs / 1000).coerceAtLeast(0), segmentMs,
            selected.toString(), speed, audioKbps, isRebuffering = rebuffering,
            liveAvailableMs = if (availableDurationUs == C.TIME_UNSET) null else (availableDurationUs / 1000).coerceAtLeast(0))
        decision = controller.select(formats, state)
        val next = decision!!.variant.id.toInt()
        if (next != selected) reason = C.SELECTION_REASON_ADAPTIVE
        selected = next
        rebuffering = false
    }
}

@UnstableApi
private class RecordingHttpSource(private val delegate: DataSource, private val nowMs: () -> Long,
    private val generation: () -> Long, private val onTransfer: (MediaTransfer, Long, Long) -> Unit) : DataSource {
    private var measurement: MediaReadWindow? = null
    private var expected = C.LENGTH_UNSET.toLong()
    private var failed = false
    private var ended = false
    private var epoch = 0L

    override fun addTransferListener(transferListener: TransferListener) = delegate.addTransferListener(transferListener)
    override fun getUri(): Uri? = delegate.uri
    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        failed = false; ended = false
        expected = C.LENGTH_UNSET.toLong()
        epoch = generation()
        val path = dataSpec.uri.path.orEmpty().lowercase()
        measurement = if (path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".key") ||
            dataSpec.isFlagSet(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED)) null else MediaReadWindow(nowMs())
        try {
            expected = delegate.open(dataSpec)
            val mime = delegate.responseHeaders.entries.firstOrNull { it.key.equals("content-type", true) }
                ?.value?.firstOrNull()?.substringBefore(';')?.lowercase().orEmpty()
            if (mime.isNotEmpty() && !mime.startsWith("video/") && !mime.startsWith("audio/") &&
                mime != "application/octet-stream") measurement = null
            return expected
        } catch (error: IOException) { failed = true; throw error }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        try {
            val result = delegate.read(buffer, offset, length)
            if (result == C.RESULT_END_OF_INPUT) ended = true
            if (result > 0) measurement?.read(result, nowMs())?.let { onTransfer(it, epoch, expected) }
            return result
        } catch (error: IOException) { failed = true; throw error }
    }

    override fun close() {
        val window = measurement
        measurement = null
        try {
            delegate.close()
        } catch (error: IOException) {
            failed = true
            throw error
        } finally {
            if (window != null) onTransfer(window.finish(nowMs(), expected, ended, failed), epoch, expected)
        }
    }
}

// Tiny initialization and subtitle bodies can also have a video/* content type.
// Use declared length only to filter objects, never to compute transferred bytes.
internal fun StreamingController.recordMediaWindow(transfer: MediaTransfer, epoch: Long, expected: Long): Boolean {
    if (transfer.outcome != TransferOutcome.FAILED) {
        if (expected in 1L until 4_096L) return false
        if (transfer.bytes in 1L until 4_096L &&
            (transfer.outcome == TransferOutcome.SUCCESS || expected < 0)) return false
    }
    return record(transfer, epoch)
}

internal class MediaReadWindow(private val start: Long) {
    private var windowStart = start
    private var firstByteAt: Long? = null
    private var lastReadAt = start
    private var windowBytes = 0L
    private var totalBytes = 0L

    fun read(bytes: Int, at: Long): MediaTransfer? {
        if (firstByteAt == null) firstByteAt = at
        lastReadAt = at
        windowBytes += bytes
        totalBytes += bytes
        return if (at - windowStart >= 1_000) emit(at, TransferOutcome.PROGRESS) else null
    }

    fun finish(at: Long, expected: Long, ended: Boolean, failed: Boolean): MediaTransfer {
        val outcome = when {
            failed || ended && expected >= 0 && totalBytes < expected -> TransferOutcome.FAILED
            ended || expected >= 0 && totalBytes >= expected -> TransferOutcome.SUCCESS
            else -> TransferOutcome.CANCELLED
        }
        return emit(at, outcome)
    }

    private fun emit(at: Long, outcome: TransferOutcome): MediaTransfer {
        // A single read cannot separate body time from first-byte wait. Use the whole interval.
        val latency = firstByteAt?.takeIf { windowStart == start && it < lastReadAt }?.minus(start)
        val transfer = MediaTransfer(windowBytes, at - windowStart, at, latency, outcome = outcome)
        windowStart = at; windowBytes = 0
        return transfer
    }
}
