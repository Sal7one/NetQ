# Observe app downloads

Use `NetworkQualityObserver` to turn body transfers into a shared Android/iOS
`NetworkAssessment`. It starts an expiry worker, not a download or device poll.
For Ktor, use [automatic observation](../netq-ktor/README.md) **instead of**
the manual measurement below.

## Own one observer

Follow [source setup](../AGENTS.md#4-add-modules-as-source-dependencies):
include `:netq-observer` and one backend in settings. Depend on the backend in
`commonMain`; it exposes the observer API.

```kotlin
import com.yourorg.netq.nonnative.kotlinQualityObserver

val observer = kotlinQualityObserver()
```

For `:netq`, import `com.yourorg.netq.nativeQualityObserver` and call
`nativeQualityObserver()`. Both factories accept an optional `ObserverConfig`
and a backend-specific `monitorConfig` (`NativeMonitorConfig` or `NetqConfig`).
For example, an app that polls every 60 seconds could use
`kotlinQualityObserver(ObserverConfig(staleAfterMillis = 75_000))`.

To inject a custom clock, use the chosen backend's `asQualityBackend` extension
and construct `NetworkQualityObserver(monitor.asQualityBackend(), clockMillis = clock)`.
Construct the observer once per session. It resets, mutates and closes its
monitor. Keep all writes behind the observer.

## Instrument a custom transport

Example for a small, **network-only** image download. Pass your existing
suspending read that returns the transferred body bytes and throws on failure.
Measure after a cache miss, before decoding. Don't buffer a stream just to count it.

```kotlin
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.TransferOutcome
import kotlinx.coroutines.CancellationException

suspend fun readImage(
    observer: NetworkQualityObserver,
    readNetworkBody: suspend () -> ByteArray,
): ByteArray {
    val token = observer.beginTransfer()
    val body = try {
        readNetworkBody()
    } catch (failure: Throwable) {
        val outcome = if (failure is CancellationException) {
            TransferOutcome.CANCELLED
        } else {
            TransferOutcome.FAILED
        }
        observer.endTransfer(token, 0, outcome)
        throw failure
    }
    observer.endTransfer(token, body.size.toLong())
    return body
}
```

- `endTransfer` measures from token creation, including any server/header wait.
  If a cache hit is discovered after starting, finish with `TransferOutcome.CACHED`
  and zero bytes. A rejected sample doesn't make a download fail.
- For streaming reads use `recordTransfer(token, bytes, durationMillis, outcome)`
  **instead**. Reuse the token for disjoint deltas, report `PROGRESS`, then
  `SUCCESS` with only the remainder. `COMPLETED` can mean earlier progress was
  accepted but the tail didn't qualify. Never send a full total after progress.
- Failed, cancelled, cached and rejected events don't refresh evidence or undo
  accepted windows. Surface the request result separately from throughput.

## Interpret the snapshot

Read `observer.current()` or collect `observer.assessments()` in an owned
coroutine. For just the band use `currentQuality()` or `qualityChanges()`.

| What you see | What it means with defaults |
| --- | --- |
| `UNKNOWN`, no estimate | No accepted sample yet, no route, reset, stale or closed. Check `reason`. |
| `FRESH` but `UNKNOWN` | An estimate exists. Classification needs three accepted windows, not necessarily three requests. |
| `POOR`, `MODERATE`, `GOOD`, `EXCELLENT` | Initial boundaries are 150, 550 and 2,000 kbps. These are smoothed observations, not capacity guarantees. |
| `STALE` | Current quality is `UNKNOWN` and estimate is null. `lastKnownQuality` is historical; don't use it to start a prefetch. |

Default windows require at least 8,000 bytes, 50 to 30,000 ms and at least
10 kbps (`bytes * 8.0 / durationMillis`). The first 20 accepted rates form a
running geometric mean, then a log-space moving average uses weight 0.05.
Later band changes require five qualifying estimates and 20% hysteresis.

Evidence expires when its age **exceeds** 15 seconds, checked every second
while fresh. The expiry worker waits for fresh evidence between sessions;
it doesn't poll the OS or wake every second while offline or stale.
`current()` reads a snapshot; `refresh()` rechecks expiry. Tune
`ObserverConfig.staleAfterMillis` to the request cadence. By default the first
qualifying window after expiry starts a fresh history. With `refreshIntervalMillis = 0`
the host must call `refresh()` for idle expiry. Timestamps use the observer's
monotonic clock, relative to construction by default, not epoch time.

## Route and lifecycle

**Android only, one shot:** add just `:netq-observer` (API 23+) and declare
`<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />`.
Call `com.sal7one.netq.observer.currentNetworkRoute(context)` outside hot loops.
It reads the app's default network synchronously, registers nothing and never
estimates throughput. A missing permission is a configuration error, not offline.

**Live:** declare the same permission on Android. Attach once, in platform
code, and pass the returned observer to shared networking code:

```kotlin
import com.sal7one.netq.observer.observeRoutes
import com.yourorg.netq.nonnative.kotlinQualityObserver

// androidMain: initial snapshot, then callbacks
val observer = kotlinQualityObserver().observeRoutes(context)
// iosMain instead: first path is asynchronous
// val observer = kotlinQualityObserver().observeRoutes()
```

The native factory works identically. Read `observer.current()` for one
consistent snapshot, or collect `assessments()` to see transport changes too.
For connectivity alone use `currentConnectivity()` and `connectivityChanges()`.
Route observation never runs a speed test or contacts your backend.

| `connectivity` | What the app can say |
| --- | --- |
| `UNKNOWN` | No route evidence yet, indeterminate path, or observer closed. |
| `OFFLINE` | No usable default path for this app. Offer cached content. |
| `CONNECTED` | A path exists but validation is unknown. Normal for a satisfied iOS path. |
| `UNVALIDATED` | Android hasn't confirmed internet access. Wi-Fi may be local-only or still connecting. |
| `CAPTIVE_PORTAL` | Android reports a sign-in network. Prompt the user to sign in. |
| `SUSPENDED` | Android reports data transfer temporarily suspended. |
| `VALIDATED` | Android validated internet access. Your service can still fail. |

`transport` identifies the **default route**, not every connected radio. For
example, Android may use cellular while Wi-Fi has no internet. A VPN takes
precedence over its underlying transports on Android. See
[Android network state](https://developer.android.com/develop/connectivity/network-ops/reading-network-state)
and [Apple NWPath](https://developer.apple.com/documentation/network/nwpath).
An idle connection is not a slow one. Handle service errors and timeouts in
your HTTP client, not by treating a missing speed estimate as an outage.

- Offline, unvalidated, captive and suspended routes suppress throughput.
  Route switches, loss of validation and recovery clear history and invalidate
  in-flight tokens. Initial validation on the same route can retain samples.
- For custom callbacks **instead of** `observeRoutes`, call `routeChanged()`
  once per switch or `updateRoute` with availability, stable identity,
  validation and transport. Don't mix route owners.
- `resetMeasurements()` clears history without erasing route observations.
  A token from another observer or an invalidated session returns `OLD_SESSION`.
- Stop producers and cancel collectors, then call `observer.close()`. This
  detaches managed routes, cancels expiry and publishes `CLOSED`. Registration
  failure closes the observer and propagates the error. If you create a separate
  `AndroidRouteObservation` or `IosRouteObservation` instead, close it yourself
  before the observer. Flows don't complete and aren't per-request logs.

[Assessment types](src/commonMain/kotlin/com/sal7one/netq/observer/QualityApi.kt) |
[Observer implementation](src/commonMain/kotlin/com/sal7one/netq/observer/NetworkQualityObserver.kt)
