package com.sal7one.testingnetworkstuff

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.sal7one.netq.streaming.MediaTransfer
import com.sal7one.netq.streaming.NetqMedia3Adapter
import com.sal7one.netq.streaming.PlaybackPhase
import com.sal7one.netq.streaming.StreamingController
import kotlinx.coroutines.delay

internal actual fun streamNowMs(): Long = SystemClock.elapsedRealtime()

@UnstableApi
@Composable
internal actual fun PlatformStreamingPlayer(url: String, controlled: Boolean, playing: Boolean,
    controller: StreamingController, onTransfer: (MediaTransfer) -> Unit, onStatus: (StreamPlayerStatus) -> Unit,
    onRouteChanged: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val latestPlaying by rememberUpdatedState(playing)
    val latestStatus by rememberUpdatedState(onStatus)
    val latestTransfer by rememberUpdatedState(onTransfer)
    val latestRouteChanged by rememberUpdatedState(onRouteChanged)
    val result = remember(url, controlled, controller) {
        runCatching {
            val adapter = NetqMedia3Adapter(controller, onTransfer = { latestTransfer(it) })
            val selector = if (controlled) DefaultTrackSelector(context, adapter.trackSelectionFactory()) else DefaultTrackSelector(context)
            ExoPlayer.Builder(context)
                .setTrackSelector(selector)
                .setMediaSourceFactory(DefaultMediaSourceFactory(adapter.dataSourceFactory(context)))
                .build().apply {
                    try {
                        setMediaItem(MediaItem.fromUri(url))
                        prepare()
                    } catch (error: Throwable) {
                        release()
                        throw error
                    }
                }
        }
    }
    val player = result.getOrNull()
    if (player == null) {
        Text("Player initialization failed: ${result.exceptionOrNull()?.message}", modifier)
        return
    }
    val observation = remember(player) { Media3Observation() }

    // Rebinding a lifecycle owner must not release the still-remembered player.
    DisposableEffect(player) { onDispose { player.release() } }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) observation.seeking = true
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) observation.seeking = false
            }
        }
        val analytics = object : AnalyticsListener {
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFramesCount: Int, elapsedMs: Long) {
                observation.droppedFrames += droppedFramesCount
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                player.pause()
                latestStatus(StreamPlayerStatus(streamNowMs(), PlaybackPhase.PAUSED))
            } else if (event == Lifecycle.Event.ON_START) player.playWhenReady = latestPlaying
        }
        player.addListener(listener)
        player.addAnalyticsListener(analytics)
        lifecycle.lifecycle.addObserver(observer)
        onDispose {
            lifecycle.lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.removeAnalyticsListener(analytics)
        }
    }

    DisposableEffect(player) {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val main = Handler(Looper.getMainLooper())
        var network: Network? = connectivity.activeNetwork
        var disposed = false
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun changed() {
                main.post {
                    if (!disposed) {
                        controller.reset()
                        latestRouteChanged()
                    }
                }
            }
            override fun onAvailable(next: Network) {
                if (network != next) changed()
                network = next
            }
            override fun onLost(lost: Network) {
                if (network == lost) {
                    network = null
                    changed()
                }
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        onDispose { disposed = true; connectivity.unregisterNetworkCallback(callback) }
    }

    LaunchedEffect(player, lifecycle, playing) {
        player.playWhenReady = playing && lifecycle.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }
    LaunchedEffect(player, lifecycle) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val phase = when {
                    player.playerError != null -> PlaybackPhase.ERROR
                    player.playbackState == Player.STATE_ENDED -> PlaybackPhase.ENDED
                    !player.playWhenReady -> PlaybackPhase.PAUSED
                    player.playbackState == Player.STATE_BUFFERING -> PlaybackPhase.BUFFERING
                    player.isPlaying -> PlaybackPhase.PLAYING
                    else -> PlaybackPhase.IDLE
                }
                val format = player.videoFormat
                latestStatus(StreamPlayerStatus(streamNowMs(), phase,
                    (player.bufferedPosition - player.currentPosition).coerceAtLeast(0),
                    (format?.bitrate?.coerceAtLeast(0) ?: 0) / 1000.0,
                    format?.let { "${it.width}x${it.height}/${it.bitrate}" }, observation.droppedFrames,
                    player.playerError?.let { "${it.errorCodeName}: ${it.message}" }, observation.seeking))
                delay(250)
            }
        }
    }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } },
        update = { it.player = player }, modifier = modifier)
}

private class Media3Observation { var droppedFrames = 0; var seeking = false }

internal actual val supportsDash = true
