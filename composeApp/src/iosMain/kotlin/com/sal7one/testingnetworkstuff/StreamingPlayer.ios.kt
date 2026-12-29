@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.sal7one.testingnetworkstuff

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.sal7one.netq.streaming.MediaTransfer
import com.sal7one.netq.streaming.NetqAvPlayerAdapter
import com.sal7one.netq.streaming.PlaybackPhase
import com.sal7one.netq.streaming.PlaybackState
import com.sal7one.netq.streaming.StreamingController
import kotlinx.cinterop.useContents
import kotlinx.cinterop.readValue
import kotlinx.coroutines.delay
import platform.AVFoundation.*
import platform.UIKit.UIView
import platform.UIKit.UIColor
import platform.QuartzCore.CATransaction
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreGraphics.CGRectMake
import platform.Foundation.*
import platform.Network.*
import platform.darwin.dispatch_get_main_queue

internal actual fun streamNowMs(): Long = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()

@Composable
internal actual fun PlatformStreamingPlayer(url: String, controlled: Boolean, playing: Boolean,
    controller: StreamingController, onTransfer: (MediaTransfer) -> Unit, onStatus: (StreamPlayerStatus) -> Unit,
    onRouteChanged: () -> Unit, modifier: Modifier) {
    if (url.substringBefore('?').endsWith(".mpd", ignoreCase = true)) {
        Text("AVPlayer supports HLS, not DASH. Select the HLS sample on iOS.", modifier)
        return
    }
    val lifecycle = LocalLifecycleOwner.current
    val latestPlaying by rememberUpdatedState(playing)
    val latestStatus by rememberUpdatedState(onStatus)
    val latestTransfer by rememberUpdatedState(onTransfer)
    val mediaUrl = remember(url) { NSURL.URLWithString(url) }
    if (mediaUrl == null || mediaUrl.host.isNullOrBlank()) {
        Text("Invalid HLS URL.", modifier)
        return
    }
    val player = remember(url, controller) { AVPlayer(AVPlayerItem(mediaUrl)) }
    val adapter = remember(player) { NetqAvPlayerAdapter(player, controller) { latestTransfer(it) } }
    val latestRouteChanged by rememberUpdatedState(onRouteChanged)
    val observation = remember(player) { AppleObservation() }
    DisposableEffect(player) { onDispose { player.pause(); player.replaceCurrentItemWithPlayerItem(null) } }
    DisposableEffect(player) {
        val monitor = nw_path_monitor_create()
        var initial = true
        var disposed = false
        nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
        nw_path_monitor_set_update_handler(monitor) {
            if (!disposed && !initial) { adapter.reset(); latestRouteChanged() }
            initial = false
        }
        nw_path_monitor_start(monitor)
        val seekObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            AVPlayerItemTimeJumpedNotification, player.currentItem, NSOperationQueue.mainQueue) {
            observation.seeking = true
        }
        onDispose {
            disposed = true
            nw_path_monitor_cancel(monitor)
            NSNotificationCenter.defaultCenter.removeObserver(seekObserver)
        }
    }
    LaunchedEffect(player, playing) {
        if (playing && lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) player.play() else player.pause()
    }
    LaunchedEffect(player, lifecycle) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (latestPlaying) player.play()
            try {
                while (true) {
                    val item = player.currentItem
                    val now = streamNowMs()
                    val position = CMTimeGetSeconds(player.currentTime()).let { if (it.isFinite()) it else 0.0 }
                    val buffered = item?.loadedTimeRanges?.filterIsInstance<NSValue>()?.map { value ->
                        value.CMTimeRangeValue.useContents {
                            val startSeconds = CMTimeGetSeconds(start.readValue())
                            val endSeconds = startSeconds + CMTimeGetSeconds(duration.readValue())
                            if (position >= startSeconds && position <= endSeconds) endSeconds - position else 0.0
                        }
                    }?.maxOrNull()?.let { (it * 1000).toLong().coerceAtLeast(0) } ?: 0L
                    val ended = item?.duration?.let { CMTimeGetSeconds(it) }?.let { it.isFinite() && it > 0 && position >= it - 0.1 } == true
                    val phase = when {
                        item?.status == AVPlayerItemStatusFailed -> PlaybackPhase.ERROR
                        ended -> PlaybackPhase.ENDED
                        !latestPlaying -> PlaybackPhase.PAUSED
                        player.timeControlStatus == AVPlayerTimeControlStatusPlaying -> PlaybackPhase.PLAYING
                        player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate -> PlaybackPhase.BUFFERING
                        else -> PlaybackPhase.PAUSED
                    }
                    adapter.tick(PlaybackState(now, buffered,
                        isRebuffering = phase == PlaybackPhase.BUFFERING && !observation.seeking), controlled)
                    val log = item?.accessLog()?.events?.lastOrNull() as? AVPlayerItemAccessLogEvent
                    val indicated = log?.indicatedBitrate?.takeIf { it.isFinite() && it > 0 }
                    val bitrate = (log?.averageVideoBitrate?.takeIf { it.isFinite() && it > 0 } ?: indicated ?: 0.0) / 1000
                    latestStatus(StreamPlayerStatus(now, phase, buffered, bitrate,
                        indicated?.let { "indicated ${(it / 1000).toLong()} kbps" },
                        error = item?.error?.localizedDescription, seeking = observation.seeking))
                    if (phase == PlaybackPhase.PLAYING) observation.seeking = false
                    delay(500)
                }
            } finally {
                player.pause()
                latestStatus(StreamPlayerStatus(streamNowMs(), PlaybackPhase.PAUSED))
            }
        }
    }
    UIKitView(factory = { InlineVideoView(player) }, modifier = modifier,
        properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true))
}

private class AppleObservation { var seeking = false }

private class InlineVideoView(player: AVPlayer) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    private val video = AVPlayerLayer.playerLayerWithPlayer(player).apply { videoGravity = AVLayerVideoGravityResizeAspect }
    init { backgroundColor = UIColor.blackColor; layer.addSublayer(video) }
    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        video.frame = bounds
        CATransaction.commit()
    }
}

internal actual val supportsDash = false
