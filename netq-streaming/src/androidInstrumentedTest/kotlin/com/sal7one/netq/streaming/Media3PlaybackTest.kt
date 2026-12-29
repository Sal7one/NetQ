package com.sal7one.netq.streaming

import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Network smoke tests: a public sample CDN is not a deterministic performance benchmark. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class Media3PlaybackTest {
    @Test fun netqHlsActuallySelectsAndPlays() = play(HLS, controlled = true)
    @Test fun netqDashActuallySelectsAndPlays() = play(DASH, controlled = true)
    @Test fun stockHlsPlaysWithShadowMeasurement() = play(HLS, controlled = false)
    @Test fun stockDashPlaysWithShadowMeasurement() = play(DASH, controlled = false)

    private fun play(url: String, controlled: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val playing = CountDownLatch(1)
        val measured = CountDownLatch(1)
        val selected = CountDownLatch(if (controlled) 1 else 0)
        val failure = AtomicReference<PlaybackException?>()
        val controller = StreamingController()
        var player: ExoPlayer? = null
        instrumentation.runOnMainSync {
            val adapter = NetqMedia3Adapter(controller, onTransfer = { transfer ->
                // Initialization bytes may arrive before a usable media window.
                if (transfer.bytes > 0 && controller.estimate(transfer.atMs).estimatedKbps != null) {
                    measured.countDown()
                }
            })
            val selector = if (controlled) DefaultTrackSelector(context, adapter.trackSelectionFactory()) else DefaultTrackSelector(context)
            player = ExoPlayer.Builder(context).setTrackSelector(selector)
                .setMediaSourceFactory(DefaultMediaSourceFactory(adapter.dataSourceFactory(context)))
                .build().apply {
                    addListener(object : Player.Listener {
                        override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) playing.countDown() }
                        override fun onPlayerError(error: PlaybackException) {
                            failure.set(error); playing.countDown(); measured.countDown(); selected.countDown()
                        }
                    })
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
                            mediaLoadData: MediaLoadData, retryCount: Int) {
                            if (mediaLoadData.trackSelectionData is StreamingDecision) selected.countDown()
                        }
                    })
                    setMediaItem(MediaItem.fromUri(url)); prepare(); playWhenReady = true
                }
        }
        try {
            assertTrue("Playback did not start", playing.await(40, TimeUnit.SECONDS))
            assertNull("Player failed", failure.get())
            assertTrue("No real HTTP media measurement", measured.await(15, TimeUnit.SECONDS))
            assertTrue("NetQ was not the active track selector", selected.await(15, TimeUnit.SECONDS))
            assertNull("Player failed while measuring", failure.get())
            val estimate = controller.estimate(android.os.SystemClock.elapsedRealtime())
            assertTrue("Expected a fresh measured rate: $estimate", estimate.sampleCount > 0 && estimate.estimatedKbps != null)
        } finally { instrumentation.runOnMainSync { player?.release() } }
    }

    companion object {
        private const val HLS = "https://storage.googleapis.com/shaka-demo-assets/angel-one-hls/hls.m3u8"
        private const val DASH = "https://storage.googleapis.com/shaka-demo-assets/angel-one/dash.mpd"
    }
}
