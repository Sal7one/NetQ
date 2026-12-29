# Android Device Traffic Watcher

`com.yourorg.netq.device.AndroidDeviceNetworkWatcher` is an opt-in Android 7.0+
API in `netq`. It observes aggregate receive/send traffic without requiring your
app to download anything. Other apps' traffic can supply evidence in whole-device
mode. It does not download probes, open sockets, capture packets, or inspect URLs.

Only need to know if a route exists or Wi-Fi needs sign-in? Use the
[route APIs](../netq-observer/README.md#route-and-lifecycle) instead.
They don't require native code or polling.

Choose the scope explicitly, as in the demo's **Device** tab:

| `DeviceTrafficScope` | Use it for |
| --- | --- |
| `THIS_APP` | Traffic for the calling UID across interfaces. Prefer this for app diagnostics. |
| `WHOLE_DEVICE` (default) | Combined traffic from all apps and interfaces, not per-app attribution. |

## What It Can And Cannot Tell You

- `observedDownloadKbps` / `observedUploadKbps`: network-layer counter deltas divided
  by actual elapsed time. These are current traffic rates, not maximum speed.
- `assessment`: smoothed **observed download** quality, sample count, and freshness.
  Defaults match NetQ's existing 150/550/2,000-kbps bands and acceptance policy.
- `status`: distinguish idle, baseline, unsupported counters, resets, gaps, errors,
  stopped, and closed. Zero bytes do not become a poor-quality sample.
- Route availability, Android internet validation, meteredness, VPN presence, and
  advertised link bandwidth are independent hints, never fabricated measurements.

**Idle device = no bandwidth evidence.** This API solves observing traffic outside
your own app, not measuring available speed when the entire device is idle.
Decreased traffic can also mean another app finished downloading, used its cache,
or slowed its server. No passive counter can distinguish that from congestion.
Do not label this an accurate speed test or promise reliable congestion detection.
Use real media transfers and buffer state for video adaptation, not these labels.

Whole-device totals cover all interfaces, not only the app's default route. Local
traffic, VPNs, simultaneous networks, and unrelated traffic can affect the result.
The default-network hints must not be interpreted as attribution of those totals.
`THIS_APP` uses the calling UID, which can cover multiple processes/shared-UID apps;
it still cannot identify a request, cache hit, protocol, latency, loss, or server.
Android accounting granularity can produce bursts/zero windows; default polling
is one second. It is not a packet-level real-time stream.

## Kotlin Integration

Include `:netq` and `:netq-observer` in settings, depend on `:netq` and retain
the canonical `native/` tree. Follow [native setup](../AGENTS.md#4-add-modules-as-source-dependencies).
No changes are needed to the host's HTTP client/player.

Declare `android.permission.ACCESS_NETWORK_STATE` in the **host app** manifest.
There is no usage-access, location, root, VPN, or packet-capture permission request.
The watcher itself makes no network requests; `INTERNET` is needed by the host's
own network operations, not by counter polling. Android API 24+ is required for
the watcher; existing native monitoring APIs retain API 23 support. Check the
API level **before construction**; missing permission throws at construction too.

For a host already using AndroidX Lifecycle, launch this function in a
lifecycle-owned coroutine only while the user has opted in. Pass the selected
scope and render `status`, `observedDownloadKbps` and `assessment.quality`.

```kotlin
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.yourorg.netq.device.AndroidDeviceNetworkWatcher
import com.yourorg.netq.device.DeviceTrafficReport
import com.yourorg.netq.device.DeviceTrafficScope
import com.yourorg.netq.device.DeviceWatcherConfig

suspend fun watchTraffic(
    context: Context,
    lifecycle: Lifecycle,
    scope: DeviceTrafficScope,
    render: (DeviceTrafficReport) -> Unit,
) {
    val watcher = AndroidDeviceNetworkWatcher(context, DeviceWatcherConfig(scope = scope))
    try {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (!watcher.start()) {
                render(watcher.current())
                return@repeatOnLifecycle
            }
            try {
                watcher.reports().collect { render(it) }
            } finally {
                watcher.stop()
            }
        }
    } finally {
        watcher.close()
    }
}
```

On opt-out or scope change, cancel and join the job before starting another.
Each watcher has a fixed scope. Keep it across recompositions. `start()` returns
false after close, if startup is interrupted or if route registration fails;
check `current().status`.
Restarting after `stop()` starts fresh history. Calls are idempotent, not
reference-counted. The reports flow never completes; cancel collectors yourself.
`currentQuality()` and `qualityChanges()` expose the band alone.

Read `current().assessment` for both `transport` and `connectivity`, or use
`currentConnectivity()` / `connectivityChanges()` for status alone. The watcher
reads an initial route snapshot at startup, before the first counter window.
It already owns the Android callback. Don't attach a second route monitor.

| Default route | Counter behavior |
| --- | --- |
| Absent or blocked for this app | `OFFLINE`, `BASELINE`, no sample timestamp or rates. Polling pauses until a route returns. |
| Unvalidated, captive or suspended | Raw traffic can be visible, but quality is `UNKNOWN` and the estimate is null. |
| Restored or switched | Start a new baseline. Old in-flight samples cannot carry over. |

`ACTIVE` can mean uploads only, or a receive window too small to classify.
`IDLE` means zero traffic in that window, not a poor link. A previously accepted
download can remain fresh in both cases. Show missing rates as unavailable,
not as zero.

## Policy And Clocks

`DeviceWatcherConfig.monitorConfig` accepts `NativeMonitorConfig`. Tune minimum
bytes/rate, thresholds, smoothing, and confirmation deliberately for your product.
The default 8,000-byte / 10-kbps floor can reject very slow or sparse traffic.
Raw rates still appear even when a window is rejected; idle never enters the EMA.
Lowering the floor observes smaller transfers but increases workload/idle bias.
The watcher is not a stall-aware streaming controller.

All window/event/freshness clocks use Android `SystemClock.elapsedRealtime()`;
there are no wall-clock/NTP jumps in its measurement path. JNI reads public
`TrafficStats.getTotalRxBytes/getTotalTxBytes`, or own-UID equivalents, then C++
calculates disjoint deltas. A baseline is established before any sample, counters
decreasing or becoming unsupported discard evidence, and gaps over the configured
monitor maximum duration discard history instead of inventing a slow/huge window.
Route/session changes reset both the delta baseline and estimator; late callbacks
from stopped sessions are ignored. Idle/rejected samples do not refresh freshness.
Accepted evidence becomes stale/UNKNOWN after 15 seconds by default.

Do not also send Ktor/media measurements into this watcher's estimator. It owns a
separate monitor. Request observers, whole-device telemetry, and the streaming
controller can coexist as separately labeled views, not one mixed sample history.

## Platform Boundary And Provenance

The public NDK networking interface does not expose a separate device bandwidth
meter. Supported Android framework counters are invoked through JNI; native code
does not bypass Android's sandbox or improve their accuracy. Android 10+ restricts
`/proc/net` access, so there is no hidden `/proc`, raw netlink, eBPF, root, or private
service fallback. Unsupported/error status is explicit rather than fake success.

Facebook's archived `DeviceBandwidthSampler` informed the periodic-counter idea.
This is a new implementation, with no Facebook source incorporated or dependency.
It avoids that implementation's static baseline, stop-counter underflow, and
unclosed HandlerThread. This API is Android-only; it is not an iOS device watcher.
Polling is owned by the app lifecycle, not an automatically started foreground
service. Android may delay/suspend a background process; no always-on guarantee.

Primary references:
[TrafficStats](https://developer.android.com/reference/android/net/TrafficStats),
[NDK networking](https://developer.android.com/ndk/reference/group/networking),
[Android 10 `/proc/net` restriction](https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem),
[network callbacks](https://developer.android.com/develop/connectivity/network-ops/reading-network-state).

Tests: `:netq:testDebugUnitTest`, native CTest, and
`:netq:connectedDebugAndroidTest` (counter/JNI/lifecycle smoke checks without probes).
Validate the host's minified APK and physical-device/OEM/VPN behavior before shipping.
