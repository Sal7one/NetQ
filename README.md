# NetQ

[Download the signed Android demo](https://github.com/Sal7one/NetQ/releases/download/v0.3.0/netq-demo-v0.3.0.apk)
| [Release notes](docs/releases/v0.3.0.md) | [Integration guide](AGENTS.md)

NetQ reports **connectivity without a speed test** and estimates **download
throughput from traffic your app already receives**.
Use it in Kotlin Multiplatform on Android and iOS to decide when to prefetch
images, defer optional downloads, or show network diagnostics. It starts no
speed test. A slow server or a busy client can affect the estimate; it doesn't
measure spare capacity or tell you whether a service is reachable.

<p align="center">
  <img src="docs/images/live.png" width="30%" alt="NetQ showing validated cellular and 12 observed windows from GitHub downloads on Android">
  <img src="docs/images/replay.gif" width="30%" alt="Accelerated replay of a simulated slowdown and recovery through the Kotlin estimator">
  <img src="docs/images/streaming.png" width="30%" alt="Playback lab with HLS, DASH and offline simulation controls">
</p>

[Try the demo](composeApp/README.md) to watch a slowdown, compare C++ and Kotlin
at the same point in a replay, or run a real stream through Media3 or AVPlayer.

With the source modules installed, a Kotlin-only Ktor setup takes two lines
inside your existing client owner:

```kotlin
val observer = kotlinQualityObserver()
val client = HttpClient(OkHttp.observedBy(observer))
```

Use `nativeQualityObserver()` for the C++ backend. Both return the same
`NetworkQualityObserver`. The [quick start](#quick-start-prefetch-images-with-ktor)
covers imports, dependencies and cleanup.

| I want to... | Start here |
| --- | --- |
| Check offline, Wi-Fi sign-in or internet validation | [Route observation](netq-observer/README.md#route-and-lifecycle), no HTTP client required |
| Observe an existing Ktor client | [Ktor engine wrapper](netq-ktor/README.md) plus one monitor |
| Measure my own transport or use the C++ backend | [Shared observer](netq-observer/README.md) plus one monitor |
| Watch Android device or app-UID traffic | [Opt-in Android watcher](netq/DEVICE_WATCHER.md), API 24+, native build |
| Adapt video to media throughput and buffer state | [Streaming](netq-streaming/README.md), experimental Media3 / AVPlayer adapters, no monitor required |

## Is there a connection?

On Android, declare `android.permission.ACCESS_NETWORK_STATE`. For a one-time
check with just `:netq-observer` (API 23+), no monitor or NDK is needed:

```kotlin
import com.sal7one.netq.observer.currentNetworkRoute

val route = currentNetworkRoute(context)
// Read route.connectivity and route.transport together, e.g. UNVALIDATED + WIFI.
```

For ongoing updates, attach once when creating either monitor's observer:

```kotlin
import com.sal7one.netq.observer.observeRoutes
import com.yourorg.netq.nativeQualityObserver

val observer = nativeQualityObserver().observeRoutes(context) // Android
// iOS: nativeQualityObserver().observeRoutes()
val snapshot = observer.current() // connectivity, transport, quality, estimatedKbps
// Collect observer.assessments() in your scope. Call observer.close() at teardown.
```

`OFFLINE` means no usable default route. `UNVALIDATED` is **not** proof of
an outage. Android can also report `CAPTIVE_PORTAL` or `SUSPENDED`. iOS reports
path availability, not internet validation. None of these checks calls a server.
Watch your own request errors separately. To get a speed estimate, instrument
downloads below or opt in to [Android traffic counters](netq/DEVICE_WATCHER.md).

## Quick start: prefetch images with Ktor

**1. Add source modules.** For an existing Ktor 2.3.12 app, place
`netq-observer/`, `non-native-netq/` and `netq-ktor/` at your Gradle root.
Merge the required plugin and library aliases from the [version catalog](gradle/libs.versions.toml)
into yours. This path uses Android API 24+ and needs no custom C++ build.
See [source setup](AGENTS.md#4-add-modules-as-source-dependencies) for the
toolchain and native alternative. This checkout has no Maven publishing setup.

```kotlin
// settings.gradle.kts
include(":netq-observer", ":non-native-netq", ":netq-ktor")
```

```kotlin
// shared/build.gradle.kts, inside kotlin { sourceSets { ... } }
commonMain.dependencies {
    implementation(project(":non-native-netq")) // exposes netq-observer
    implementation(project(":netq-ktor"))
}
```

**2. Wrap the engine factory** where you build your client. This Android
example assumes your existing OkHttp engine dependency and `INTERNET` permission.
Keep the same client configuration. On iOS use `io.ktor.client.engine.darwin.Darwin`
and `Darwin.observedBy(observer)`.

```kotlin
import com.sal7one.netq.ktor.observedBy
import com.sal7one.netq.observer.NetworkQuality
import com.yourorg.netq.nonnative.kotlinQualityObserver
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

// Adapt your existing client owner. Create once per session, not per request.
class FeedNetwork : AutoCloseable {
    val observer = kotlinQualityObserver()
    val client = HttpClient(OkHttp.observedBy(observer)) {
        // Keep your existing engine settings, plugins, auth, cache and timeouts.
    }

    fun extraImagesToPrefetch(dataSaver: Boolean): Int =
        if (dataSaver) 0 else when (observer.currentQuality()) {
            NetworkQuality.EXCELLENT -> 4
            NetworkQuality.GOOD -> 2
            else -> 0
        }

    override fun close() {
        client.close()
        observer.close()
    }
}
```

**3. Use the result** when scheduling the next batch of off-screen images.
Always load visible images. The counts above are example app policy, not NetQ
defaults. Only requests through this client feed the observer; don't also record
their totals. An image loader with its own client isn't instrumented by this code.

Expect `UNKNOWN` until three windows qualify (at least 8,000 bytes, 50 to
30,000 ms and at least 10 kbps each). After 15 seconds without accepted evidence,
quality returns to `UNKNOWN` on refresh. Tiny responses may never qualify.
Use `observer.current().reason` to distinguish warm-up from stale evidence.

Use the [managed Android/iOS helper](netq-observer/README.md#route-and-lifecycle)
at observer creation, or call `observer.routeChanged()` on a real route switch.
At session end stop requests and any manual callbacks, cancel collectors, then
call `FeedNetwork.close()`. The observer owns the monitor.

## Explore the project

- [Build and run the Compose demo](composeApp/README.md): **Monitor** compares
  backends using live GitHub traffic or an isolated simulated Replay. **Device**
  (Android only) shows app or device counters. **Streaming** compares stock
  and NetQ playback. Your integration doesn't need GitHub or a token.
- [Integration checklist](AGENTS.md), [estimator comparison](docs/estimator-comparison.md)
  and [Connection Class study](docs/facebook-network-connection-class-study.md).
  Both monitors implement the same default policy; native isn't an accuracy upgrade.
- [Reproduce the C++ benchmarks](tools/native-bench/README.md). These measure
  the host core, not Android framework calls or end-to-end phone performance.

## License

For private reporting and artifact verification, see [Security](SECURITY.md).

Apache-2.0. Retain [LICENSE](LICENSE), [NOTICE](NOTICE) and applicable
[third-party notices](THIRD_PARTY_NOTICES.md). Verify inherited and draft source
provenance before redistribution; the project license doesn't override other rights.
