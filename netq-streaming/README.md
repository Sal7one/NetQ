# NetQ Streaming (Experimental)

Use real media transfers and the player's buffer to select video tracks on
[Android](#android-media3-hlsdash) or advise [AVPlayer](#ios-avplayer-hls).
No NetQ monitor, quality label, Ktor wrapper or custom C++ build is required.

Add `include(":netq-streaming")` to `settings.gradle.kts` and
`implementation(project(":netq-streaming"))` to `commonMain.dependencies`.
Merge the [module's catalog aliases](build.gradle.kts) using the
[source setup guide](../AGENTS.md#4-add-modules-as-source-dependencies).
Targets here are Android API 24+ and iOS arm64 device/simulator.

Keep one adapter and controller per player. Both adapters already record media
transfers. `onTransfer` is telemetry only: don't feed it back to the controller.
Keep callbacks short; Android can call them on a media-loading thread.

## Shared policy

`controller.assessments()` is a StateFlow of `StreamingAssessment?`. It starts
null and returns to null on reset. `select()` / `videoBudget()` publish the reason,
freshness/estimate, supplied buffer state, and safe video budget. Exact selection
can include `requestedVariant`; this is requested advice, not proof of the player's
actual rendition. Media3 evaluates selection automatically; controlled AVPlayer
ticks evaluate the advisory budget. Stock AVPlayer does not emit a NetQ decision
unless the host explicitly evaluates it. Cancel collectors with the player; the
controller starts no polling worker and this flow does not complete on disposal.

For a custom transport, supply real [media windows, supported variants and
playback state](src/commonMain/kotlin/com/sal7one/netq/streaming/StreamingApi.kt)
to [`StreamingController`](src/commonMain/kotlin/com/sal7one/netq/streaming/StreamingController.kt).
Use one monotonic millisecond clock for transfer and playback timestamps.

- Positive slow transfers are evidence; there is no 10-kbps rejection floor or
  30-second rejection ceiling. Invalid times, cache hits, cancelled transfers,
  and out-of-order events are rejected.
- Duration-weighted fast/slow log-space filters constrain optimistic estimates.
  The fast estimate follows a downward sample immediately; upward recovery is
  smoothed. These constants are **tunable heuristics**, not trained/calibrated values.
- Only disjoint progress byte/time windows may be recorded. Never record the
  full transfer again after recording its progress windows.
- Failed transfers penalize the budget without fabricating zero throughput or
  counting an empty transfer as a successful sample. A failed transfer with
  timed partial bytes can still contribute a rate. Successful completion
  clears the penalty; progress alone does not.
- `estimate(nowMs)` expires stale estimates even without new samples. This module
  deliberately provides no misleading numeric "accuracy confidence" score.
  Healthy prefetched buffers may hold their existing quality while idle; stale
  evidence never permits an upgrade, and draining buffers restore the safe budget.
- Selection uses manifest video bitrates, reserved audio bandwidth, playback
  speed, first-byte latency when available, and caller-supplied decoder/viewport
  restrictions. It does not map "Excellent" to 1080p.
- Low buffer/rebuffering and budget drops bypass upgrade hold time. Upgrades
  require headroom, fresh evidence, sufficient buffer, and elapsed hold time.
- `reset()` clears route history. For in-flight requests, capture `generation()`
  when they start and pass it to `record(transfer, generation)` so old-route
  completions cannot repopulate the new route's estimate.

Do not report cached/local bytes as network capacity. Concurrent transfers can
share capacity; this policy conservatively sees individual transfer rates rather
than asserting that their sum is a reliable available-bandwidth prediction.

## Android: Media3 HLS/DASH

This example uses the adapter's default HTTP source. If your app already
uses custom headers, auth, caching, DRM or another transport, don't replace
that stack. Keep your source and record disjoint network windows into
`adapter.controller` instead. Never count cached reads.

```kotlin
import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.sal7one.netq.streaming.NetqMedia3Adapter

@UnstableApi
fun createPlayer(context: Context, adapter: NetqMedia3Adapter): ExoPlayer =
    ExoPlayer.Builder(context)
        .setTrackSelector(DefaultTrackSelector(context, adapter.trackSelectionFactory()))
        .setMediaSourceFactory(DefaultMediaSourceFactory(adapter.dataSourceFactory(context)))
        .build()
```

Pass a retained `NetqMedia3Adapter()` and use the returned player with your
existing media items. Add `media3-exoplayer-hls` or `media3-exoplayer-dash`
in `androidMain` as needed. Match Media3 versions (here 1.11.1).
The adapter measures only its HTTP source, not local sources. Path suffixes,
request flags and content types filter likely manifests, keys and other
non-media requests; they can't identify every such response. Data is
reported in disjoint roughly one-second read windows; a stalled blocking read is
only observed on return or timeout (8 seconds by default).

Short initialization or subtitle responses can look like video to the HTTP
source. The adapter excludes known objects under 4 KiB, tiny final windows
and sub-4 KiB progress on unknown-length responses from rate estimation.
These bytes still reach the telemetry callback. Slow progress on larger,
known-length media and failures still reach the controller. This heuristic
may skip small low-latency chunks or delay detecting a slow chunked transfer.
The custom transport API and AVPlayer do not apply this Media3-specific filter.

Android hosts need `android.permission.INTERNET`. Register connectivity callbacks
with `ACCESS_NETWORK_STATE` and call `adapter.controller.reset()` on route
or session changes. The adapter uses `SystemClock.elapsedRealtime()` by default.
Unregister callbacks and call `player.release()` at disposal. Background playback
and audio focus remain the host's responsibility. See the
[Android demo](../composeApp/src/androidMain/kotlin/com/sal7one/testingnetworkstuff/StreamingPlayer.android.kt).

`NetqSelection` replaces video adaptation, not decoding, buffering, audio selection,
DRM, or networking. Media3 filters unsupported tracks and handles temporary
exclusions. Unknown-bitrate or single-track groups keep standard Media3 selection.
The selector uses the higher of declared peak and average bitrate.
HLS declarations may include an associated
audio rendition, so the additional audio reserve can be deliberately conservative.
Buffered chunks are retained; there is no aggressive cancellation/discard policy.

The demo's Stock mode retains stock Media3 track selection while using the exact
same instrumented HTTP source for shadow measurement. This keeps playback modes
separate instead of making two adaptive controllers fight each other.

## iOS: AVPlayer HLS

Retain `NetqAvPlayerAdapter(player, controller)` in `iosMain`. On the main
thread, call `adapter.tick(playbackState, enabled)` periodically with actual
buffer, speed and rebuffering state. Use uptime milliseconds for `nowMs`.
The adapter consumes deltas of Apple's access-log bytes/transfer durations
and applies `preferredPeakBitRate`. Call `adapter.reset()` on route changes
and after replacing the item; resetting just the controller leaves the old log
baseline. Stop ticks and remove observers when playback ends. See the
[iOS demo](../composeApp/src/iosMain/kotlin/com/sal7one/testingnetworkstuff/StreamingPlayer.ios.kt).

AVPlayer retains rendition selection and recovery. Access logs are aggregate and
delayed; cache attribution and exact per-segment progress are not exposed here.
Native AVPlayer cannot play DASH. Stock mode sets the preference to zero. This is
an advisory integration, **not** identical control authority to the Android adapter.

## Metrics and Replay

`PlaybackMetricsTracker` measures startup, played wall time, rebuffer time/count,
time-weighted reported bitrate, switches, and network bytes. Pause/background and
user-initiated seeking must be reported separately from buffer depletion.

`TraceReplay.run(...)` models sequential segment requests against piecewise
bandwidth, latency, and outages. `LAST_TRANSFER` is a simple illustrative policy,
**not stock Media3/AVPlayer**. The model ignores transport congestion behavior,
parallel audio/video requests, decoding, DRM, variable-size segments, and content
perceptual quality. Its outputs are regression evidence, not real-world QoE proof.

```sh
./gradlew :netq-streaming:testDebugUnitTest :netq-streaming:iosSimulatorArm64Test
./gradlew :netq-streaming:connectedDebugAndroidTest
```

The Android instrumented smoke tests need an emulator/device and internet access.
They verify real HLS/DASH playback in stock/controller modes, HTTP measurements,
and that controlled media loads carry NetQ track-selection decisions.
`assembleRelease` builds the Android library AAR; consumers still need Media3 and
format dependencies. For KMP consumers, include the module as a project dependency.

## Release Gates

Before production adoption: replay recorded traces, test on physical Android/iOS
devices, compare repeated stock/controller sessions under controlled shaping,
cover live and low-latency content, seeking, cache/DRM, route changes, and malformed
manifests, and measure CPU/battery/memory and release-build compatibility. Report
startup/rebuffer distributions and bitrate/switch tradeoffs, not just an average
"accuracy" percentage. This implementation has no Google/YouTube endorsement.

NetQ is licensed under Apache-2.0; see [LICENSE](../LICENSE) and [NOTICE](../NOTICE). Verify inherited
source provenance before redistribution, and retain dependency licenses and
attribution listed in [third-party notices](../THIRD_PARTY_NOTICES.md).
