# NetQ Integration Guide for Developers and AI Assistants

Use this guide when integrating NetQ into another app or changing an integration
in this repository. Inspect the actual source before proposing API changes.
Preserve existing app behavior and unrelated changes. Do not replace the host
app with the demo, delete either implementation, or treat draft files as active code.

Start with the [Ktor prefetch example](README.md#quick-start-prefetch-images-with-ktor)
or [manual transport example](netq-observer/README.md#instrument-a-custom-transport).
For the comparison app, see [demo setup, tests and signing](composeApp/README.md).

## 1. Choose the Right Component

| Goal | Module | Public entry point |
| --- | --- | --- |
| Observe throughput with the C++ implementation | `netq` | `com.yourorg.netq.NativeNetworkQualityMonitor` |
| Observe throughput without a custom native build | `non-native-netq` | `com.yourorg.netq.nonnative.PureKotlinNetworkQualityMonitor` |
| Shared quality, freshness, and session handling | `netq-observer` | `com.sal7one.netq.observer.NetworkQualityObserver` |
| Default route without a probe | `netq-observer` | `currentNetworkRoute(context)` on Android; `observeRoutes` on an Android/iOS observer |
| Observe real Ktor traffic automatically | `netq-ktor` | engine factory `observedBy(observer)` |
| Opt-in Android device/own-UID traffic | Android API in `netq` | `com.yourorg.netq.device.AndroidDeviceNetworkWatcher` |
| Adapt video playback using throughput and buffer state | `netq-streaming` | `com.sal7one.netq.streaming.StreamingController` plus a platform adapter |

The first two modules implement the same default estimation/classification policy.
Native code does not make an estimate inherently more accurate. Choose one for
ordinary monitoring; include both only for comparison, selectable backends, or
an explicit product requirement. A runtime switch does not remove the native
module's build/packaging requirements from an app that depends on it.

The streaming module is independent of both monitors. They can accompany it as
diagnostics, but their quality labels are not its adaptation inputs. Monitoring
alone does not automatically control a player. All modules currently declare
Android/iOS targets, but streaming and the demo declare only arm64 iOS device
and simulator targets. The device watcher is Android-only. Do not promise desktop,
web, or standalone Swift support without implementing and validating those exports.

## 2. Read These Sources First

- `README.md`: minimal setup and sample host policy. `composeApp/README.md`:
  demo behavior, build prerequisites and limitations.
- `netq/src/commonMain/kotlin/com/yourorg/netq/Api.kt`: native Kotlin API.
- `non-native-netq/src/commonMain/kotlin/com/yourorg/netq/Api.kt`: Kotlin API/config.
- `non-native-netq/src/commonMain/kotlin/com/yourorg/netq/NativeNetworkQualityMonitor.kt`:
  implementation of `PureKotlinNetworkQualityMonitor`, despite the filename.
- `native/src/` and `native/include/`: canonical C++ implementation and C API.
- `netq/build.gradle.kts` and `netq/src/androidMain/cpp/CMakeLists.txt`: native wiring.
- `netq-observer/README.md`, `netq-ktor/README.md`, and their common sources:
  measurement ownership, session tokens, and freshness.
- `netq/DEVICE_WATCHER.md` and `netq/src/androidMain/kotlin/com/yourorg/netq/device/`:
  Android-only device traffic contracts; opt-in, never a bandwidth guarantee.
- `netq-streaming/README.md` and its `src/commonMain/`: streaming contract/policy.
- `LICENSE`, `NOTICE`, and `THIRD_PARTY_NOTICES.md`: Apache-2.0 project license,
  dependency attribution, and inherited-source provenance requirements.

`draft code/`, `netq/src/androidMain/cpp/core/`, and copied interop headers are
retained references, not the canonical core build inputs. Do not fix a mirror
and assume the active library changed. Do not rename JNI-visible packages/classes
without updating JNI lookup names and `netq/consumer-rules.pro` together.

Examples to inspect, not copy wholesale:

- `composeApp/src/commonMain/kotlin/com/sal7one/testingnetworkstuff/Dashboard.kt`:
  app-owned `DashboardMonitor` and shared backend bindings. The Monitor tab's
  opt-in simulated Replay must stay separate from live GitHub measurements.
- `composeApp/src/androidMain/kotlin/com/sal7one/testingnetworkstuff/DeviceTrafficPanel.android.kt`:
  Android-only Device tab, lifecycle and choice of calling UID or whole device.
- `composeApp/src/commonMain/kotlin/com/sal7one/testingnetworkstuff/StreamingLab.kt`:
  independent controller/diagnostic monitor ownership and playback metrics.
- `composeApp/src/androidMain/kotlin/com/sal7one/testingnetworkstuff/StreamingPlayer.android.kt`:
  Media3 ownership and connectivity callbacks.
- `composeApp/src/iosMain/kotlin/com/sal7one/testingnetworkstuff/StreamingPlayer.ios.kt`:
  main-thread AVPlayer polling and route resets.

These demo helpers are private/internal, not exported SDK APIs. GitHub polling,
tokens, repository parsing, and website downloads are not integration requirements.

## 3. Integration Workflow

1. Inspect the host's build files, platforms, minimum OS versions, networking,
   player, lifecycle, and existing dependency versions before editing.
2. Confirm whether the user wants monitoring, playback adaptation, or both.
   Ask only for missing information that materially affects the integration.
3. Choose the smallest dependency set. Keep existing networking/authentication,
   playback features, architecture, and design unless changes are necessary.
4. Add one lifecycle-owned measurement boundary. Count actual network bytes once
   and define clocks explicitly; do not add synthetic speed probes by default.
5. Implement backend conversion/selection, lifecycle cleanup, and route handling.
6. Add integration tests, build supported targets, and report unverified targets
   honestly. Do not call an untested integration production-ready.

## 4. Add Modules as Source Dependencies

No Maven publication is configured here. Do not invent Maven Central/JitPack
coordinates, artifact versions, or a ready-to-import Swift framework.

| Use case | Gradle projects to include in settings | Host dependencies |
| --- | --- | --- |
| Kotlin monitor | `:netq-observer`, `:non-native-netq` | `:non-native-netq` |
| C++ monitor or Android watcher | `:netq-observer`, `:netq` plus root `native/` source tree | `:netq` |
| Automatic Ktor | Either monitor row plus `:netq-ktor` | Selected monitor, `:netq-ktor`, existing platform engine |
| Playback only | `:netq-streaming` | `:netq-streaming` and Android format modules as needed |

Place only the selected modules at the host Gradle root, beside the app or
shared module. For Kotlin-only monitoring, merge into the host's `settings.gradle.kts`:

```kotlin
include(":netq-observer", ":non-native-netq")
```

For a KMP host, add to its existing `commonMain` dependencies:

```kotlin
commonMain.dependencies {
    implementation(project(":non-native-netq"))
}
```

For an Android-only host, use the corresponding `implementation(project(...))`
entries in its normal `dependencies` block. Both monitors expose `:netq-observer`
via `api`. For native instead, replace `:non-native-netq` with `:netq` in both
places and supply `native/`. For selectable backends, include both.

Merge the required version-catalog/plugin aliases instead of overwriting the
host's catalog. Use `google()` and `mavenCentral()` as appropriate. These modules
reference `libs` aliases; copying their folders alone does not supply the catalog.
For the Kotlin path, merge these keys and their version references from
[the catalog](gradle/libs.versions.toml), or adapt the module build scripts:

- Plugins: `kotlinMultiplatform`, `androidLibrary`. Check the host root's
  plugin declarations against [the root build](build.gradle.kts).
- Versions: `android-compileSdk`, `android-minSdk`. Libraries:
  `kotlinx-coroutines-core`, `kotlin-test`.
- With Ktor: add `ktor-client-core` and `ktor-client-mock` (tests), plus your
  existing engine dependencies in the platform source sets. For native or
  streaming, check their build scripts for target SDK, test and Media3 aliases.

This checkout uses Gradle 8.14.3, Kotlin 2.3.0, AGP 8.11.2 and Android compile
SDK 36. Do not blindly upgrade the host or move it to AGP 9 during integration.
This checkout overrides R8 to 8.13.19 in `settings.gradle.kts` for Kotlin 2.3
metadata compatibility. Check the host's shrinker compatibility too; copying
module dependencies does not copy that settings-level override. The demo's
SLF4J no-op backend is an app dependency, not a requirement for either SDK.

Native path requirements are intentional: Gradle resolves `rootProject.file("native")`,
Android CMake finds a sibling root `native/`, and host JNI tests locate `../netq/`
from that directory. If vendoring under another folder or using an external
checkout, adapt all affected references explicitly. A `projectDir` redirect alone
does not fix the Gradle root-native path.

Platform prerequisites:

- Use this checkout's JDK 17 build setup. Native Android needs an installed NDK
  and CMake 3.22.1; `non-native-netq` has no custom NDK/JNI/cinterop build.
- Android `minSdk` is 23 for `netq`, observer and Ktor; the watcher itself
  requires API 24. The Kotlin backend, streaming module and demo use 24.
- iOS requires macOS, full Xcode, and the relevant SDK/runtime even for Kotlin-only
  code. Native CMake currently specifies an iOS 15.0 deployment target.
- For native iOS, retain `kotlin.mpp.enableCInteropCommonization=true`. Gradle
  builds a per-target static archive and embeds it in the cinterop library;
  consumers should not add an unrelated second `libnetq-core.a` manually.
- Preserve native consumer shrinker rules and validate the host's minified build.
  Check its supported ABIs/native page-size requirements on target devices.

If beta Xcode is installed but native tasks cannot find `xcodebuild`, run with its
actual developer directory, for example:

```sh
DEVELOPER_DIR=/Applications/Xcode-beta.app/Contents/Developer ./gradlew :netq:compileKotlinIosSimulatorArm64
```

Use `-Pnetq.cmakeExecutable=/actual/path/to/cmake` for host/iOS builds if necessary.
Do not disable native errors or remove iOS targets merely to conceal missing tools.

## 5. Use Either Monitor Correctly

The packages intentionally differ. Their `ThroughputSample`, `QualityReport`,
`NetworkHint`, `ConnectionQuality`, and `NetworkQualityMonitor` types are separate
Kotlin types, not interchangeable values. Alias imports or convert explicitly.

Native example, inside an owned monitoring session:

```kotlin
import com.yourorg.netq.NativeNetworkQualityMonitor
import com.yourorg.netq.ThroughputSample

val monitor = NativeNetworkQualityMonitor()
val accepted = monitor.record(
    ThroughputSample(bytes = networkBytes, durationMillis = elapsedMs, atMillis = epochMs)
)
val report = monitor.current()
```

Kotlin-only equivalent:

```kotlin
import com.yourorg.netq.nonnative.PureKotlinNetworkQualityMonitor
import com.yourorg.netq.nonnative.ThroughputSample

val monitor = PureKotlinNetworkQualityMonitor()
val accepted = monitor.record(
    ThroughputSample(bytes = networkBytes, durationMillis = elapsedMs, atMillis = epochMs)
)
val report = monitor.current()
```

`networkBytes`, `elapsedMs`, and `epochMs` above are measured values supplied by
the host, not SDK globals. Create only the chosen monitor unless comparing both.
The non-native package's `NativeNetworkQualityMonitor` is a compatibility typealias;
prefer the correctly named `PureKotlinNetworkQualityMonitor` in new integrations.

The Kotlin constructor accepts its own `NetqConfig` and `nowMillisProvider`.
The native wrapper has default and `NativeMonitorConfig` constructors. These
configuration types are distinct; do not pass the Kotlin config into the native
wrapper. Defaults retain the same estimation policy.

For selectable backends using the new APIs, prefer each concrete monitor's
`asQualityBackend()` binding and the shared `NetworkAssessment` model. Each
observer owns one backend; switching should replace/close its owned observer
while preserving the host's HTTP/auth/cache state. If retaining the legacy report
API instead, use a small app-owned adapter. Map legacy fields
and enum values explicitly, not through unchecked casts. Decide whether switching
creates a new history or restores separate retained histories, then test that
behavior. Do not unexpectedly share estimator state between engines.

### Measurement and Clocks

- Count actual transferred body bytes, not `Content-Length`, decoded text length,
  cached/local reads, or fabricated throughput. Define whether latency/header time
  is included. Compression and server behavior affect the interpretation.
- Measure duration with a monotonic timer. Throughput in kbps is
  `bytes.toDouble() * 8.0 / durationMillis`, not bytes/sec or kilobytes/sec.
- With default constructors, use non-negative epoch milliseconds for `atMillis`
  and route hints. The init/reset clocks are wall clocks; durations can still be
  measured monotonically. Keep every monitor's event timestamps in one domain.
- Kotlin callers can instead inject one monotonic millisecond clock using
  `PureKotlinNetworkQualityMonitor(nowMillisProvider = monotonicNowMillis)` and
  use it for every sample/hint. That function is supplied by the host.
- Native callers have no clock-injection constructor. If using monotonic event
  timestamps, initialize/reset history using `DefaultRouteChanged` at the same
  monotonic time, not wall-clock `reset()`. The final close snapshot still uses
  wall time. Epoch event timestamps are the simpler default for both backends.
- Do not overlap recorded windows or record a whole response after its chunks.
  Track a route/session generation in the host and ignore old in-flight completions
  after resetting a legacy monitor; neither legacy `record()` accepts a generation.

Default acceptance requires at least 8,000 bytes, 50-30,000 ms, and 10 kbps.
`record()` returning `false` is not a crash or successful measurement. Failures,
cache hits, and rejected samples must remain visible in host status separately.
The defaults discard very slow/long transfers: these monitors alone are unsuitable
as a stall-aware streaming controller.

After three accepted samples, classification starts at boundaries 150/550/2,000
kbps. Log-space smoothing, hysteresis, and confirmation delay later transitions.
The estimate can be non-null after one sample while quality is still `UNKNOWN`.
Confidence and stability are heuristics, not calibrated accuracy probabilities
or guarantees about internet capacity, connectivity, or playable resolution.

Legacy estimates do not automatically expire. Prefer `NetworkQualityObserver`
with `monitor.asQualityBackend()` for fresh/STALE/UNKNOWN assessments and opaque
session tokens, rather than rebuilding those rules in each app. It owns/closes
the backend, uses one monotonic clock, and resets stale history before accepting
new evidence by default. `netq-ktor` instruments transport body windows; cache
hits that bypass the engine are invisible, but engine-internal caches may not
be. Do not also record the response total. Accepted progress survives a later
failure. Defaults expire after 15 seconds; tune freshness to request cadence.

Without this shared wrapper, maintain your own last accepted
transfer time/freshness policy. Do not use `lastUpdatedAtMillis` alone as evidence
of a recent successful transfer, because hints/reset can update that timestamp.
Link hints are optional independent OS observations, not bandwidth measurements.
Send `DefaultRouteChanged` with the matching timestamp on actual route changes.

### Connectivity Without Probes

Read [route and lifecycle](netq-observer/README.md#route-and-lifecycle). On
Android declare `android.permission.ACCESS_NETWORK_STATE`. For a point-in-time
check, `com.sal7one.netq.observer.currentNetworkRoute(context)` only requires
`:netq-observer` (API 23+). No NDK, traffic counters or client are needed.
For live observation import `com.sal7one.netq.observer.observeRoutes` and call
`nativeQualityObserver().observeRoutes(context)` once in Android platform code
or `kotlinQualityObserver().observeRoutes()` on iOS. Both factories support
both platforms. Close this observer to release callbacks. Don't install a
second route subscription or reset route metadata from a timer.

Use `current().connectivity` with `transport`, or collect `assessments()` for
changes. `OFFLINE` is no usable default path. `UNVALIDATED` isn't proof of
an outage. A satisfied iOS path is `CONNECTED`, not `VALIDATED`. Don't promote
either to a claim that a specific service works. Keep HTTP failures separate.
Test initial unknown, idle, offline, Wi-Fi sign-in, suspended access, validation
loss, handover and recovery. Restricted routes must not retain an old band
or accept measurements; old tokens must not survive the transition.

### Shared Quality And Request APIs

Prefer one of these session factories for a new integration. Both return the
same `NetworkQualityObserver` and take optional `config: ObserverConfig` and
backend-specific `monitorConfig` parameters.

- Kotlin-only: `com.yourorg.netq.nonnative.kotlinQualityObserver()`.
- Native: `com.yourorg.netq.nativeQualityObserver()`.

Use `asQualityBackend()` instead if the app must supply its own monitor instance
or inject the observer clock. Do not create a second observer for that monitor.

Use the [observer setup and manual measurement example](netq-observer/README.md)
or [wrap the Ktor engine](netq-ktor/README.md), not both for the same bytes.
Collect `observer.assessments()` or `observer.qualityChanges()` in an
owned coroutine; `currentQuality()` reads the current snapshot. `lastKnownQuality`
is history, not usable current quality when evidence is stale. Transfer tokens
must come from `beginTransfer()` before I/O and belong to the same observer.
Stop producers/route callbacks, cancel collectors, and close the observer; do not
also mutate or close its backend directly. Assessment flows do not complete.

Optional `netq-ktor` wraps the host's existing engine factory with
`com.sal7one.netq.ktor.observedBy`, such as `OkHttp.observedBy(observer)` on Android
or `Darwin.observedBy(observer)` on iOS. Keep engine configuration/auth/cache and
timeouts intact. A provider `observedBy({ selectedObserver })` supports switching
without recreating the HTTP client. Request `excludeFromNetq()` opts out. This
checkout pins Ktor 2.3.12; inspect compatibility before using another version.
Measurements are engine-delivered body bytes (potentially decompressed), not
packet/header/TLS bytes. App backpressure and server pacing affect rates. It is
not upload/WebSocket monitoring or a speed test. See both module READMEs before
adding another listener; avoid overlapping windows or total-response recording.

### Lifecycle and Concurrency

- Methods are synchronous and mutations use platform locks. Do not wrap them in
  `runBlocking` plus a coroutine mutex or change the public API to `suspend`.
  Network I/O remains asynchronous and outside the monitor's lock.
- `current()` returns an immutable snapshot. Collect `updates()` with an owned,
  lifecycle-aware coroutine; its public return type is `Flow<QualityReport>`.
  StateFlow conflation means it is not a complete per-transfer event log.
- In Compose, retain a monitor across recompositions and close it when its owner
  leaves. Do not construct one on every render or close a shared singleton when
  just one screen disappears. Avoid loading JNI in design previews.
- Stop producers, unregister route callbacks, cancel collectors, then `close()`.
  Close is idempotent, publishes an empty report, and ignores future mutations.
  `updates()` does not complete on close: collectors must be cancelled separately.
- The raw C API has separate pointer-lifetime obligations. C++ callers must finish
  concurrent operations before destroy; Kotlin wrapper safety does not cover raw
  pointers managed outside those wrappers.

## 6. Device Telemetry and Playback

### Android Device Counters Are Separate Telemetry

`AndroidDeviceNetworkWatcher` is Android API 24+ and part of native `netq`, not
`non-native-netq` or an iOS API. It requires `ACCESS_NETWORK_STATE`, explicit
start/stop lifecycle ownership, and close/collector cancellation. It has an owned
native monitor; do not feed Ktor/media samples into it or combine aggregate and
request evidence in one estimator. WHOLE_DEVICE counts all interfaces/all apps;
THIS_APP counts the calling UID. Neither attributes bytes to the default route
or distinguishes cache, server latency, unrelated traffic, VPN overhead, or LAN.

Public TrafficStats counters are read from JNI; C++ computes disjoint deltas.
Do not replace this with hidden Android APIs, `/proc/net`, root, eBPF, or packet
capture as a sandbox bypass. NDK execution does not grant extra privileges or
accuracy. Counter resets, unsupported values, route changes, and long sampling
gaps invalidate evidence; idle is not poor and does not refresh throughput.
Quality while the entire device is idle is unknowable without active traffic.
The watcher already owns its route callbacks. No default route pauses counter
polls; restricted routes can show raw bytes but not an internet speed estimate.
Keep Android route validation/link hints separate from measured speed. This is
opt-in telemetry, not a universally reliable congestion or background watcher.
Read [the Android watcher guide](netq/DEVICE_WATCHER.md) for scope selection,
lifecycle and limitations. Create a new watcher when changing scope.

### Playback Integration

Use `netq-streaming`, not a hardcoded `EXCELLENT -> 1080p` mapping. Feed real media
transfers and actual player buffer/bitrate state. Its controller uses fresh
throughput, failures, buffer level, audio reserve, playback speed, and upgrade
headroom/hold time. It does not fetch manifests, decode video, or predict perceptual
quality. See [the streaming guide](netq-streaming/README.md) for configuration
and limitations.

`controller.assessments()` exposes `StreamingAssessment?` via StateFlow, initially
null and null again on reset. Reports are emitted when `select()` or `videoBudget()`
evaluates real player state; there is no assessment polling worker. They contain
decision reason, fresh/stale estimate, buffer state, and advisory video budget.
`requestedVariant` is requested advice, not the player's actual rendition. Stock
AVPlayer does not produce a NetQ decision unless the host evaluates it; controlled
ticks evaluate the advisory cap. Use player telemetry for actual playback and
cancel assessment collectors with the owner.
The controller itself has no `close()` API; releasing the player does not complete
the assessment flow.

Use the [Media3 setup](netq-streaming/README.md#android-media3-hlsdash) in
`androidMain`, not `commonMain`. Retain the adapter beside its player so the
host can reset its controller on route changes. Add compatible Media3 HLS/DASH
modules for the protocols used.
Add `INTERNET`; add `ACCESS_NETWORK_STATE` when using connectivity callbacks.
The default data source may need adaptation to preserve the host's authentication,
headers, DRM/cache stack, or transport. Never discard these features silently.
Keep one adaptation authority: stock mode uses a standard selector, while NetQ
mode installs the adapter's selection factory. Do not also force competing tracks.

For iOS HLS, create `NetqAvPlayerAdapter(player, controller)`, call
`tick(playbackState, enabled)` on the main thread, and call `adapter.reset()` on
route/item-session changes. Resetting just the controller does not reset adapter
access-log counters. Derive buffer/rebuffering state from the real player and
cancel periodic ticks when the owner ends. AVPlayer's bitrate preference is
advisory, not exact rendition control; native AVPlayer does not support DASH.

All streaming timestamps must use one monotonic clock: Android
`SystemClock.elapsedRealtime()`, or an iOS uptime-based millisecond clock such as
`NSProcessInfo.processInfo.systemUptime * 1000`. Never mix these with epoch monitor
timestamps. Supply real buffer state; fixed example values are not an integration.

Both platform adapters already call `controller.record()`. Their transfer callbacks
are telemetry: do not feed them into that controller again. They may feed optional
legacy diagnostics with timestamp conversion and validation. Keep callbacks short
and respect their thread; Android callbacks can run on media-loading threads.

For custom players, supply supported `VideoVariant` bitrates/dimensions and real
`PlaybackState`. Use disjoint transfer windows. Capture `controller.generation()`
when a request starts and pass it to `record(transfer, generation)` to reject
old-route results. Report failures/cancellations/cache attribution accurately.
Release/pause players, manage audio focus/background playback, and remove platform
observers in the host; the controller does not own these resources.

## 7. Verification and Delivery

Choose the relevant [build and test tasks](composeApp/README.md#verification)
and [streaming checks](netq-streaming/README.md#metrics-and-replay). Adapt task
paths to the host; distinguish JVM tests from simulator and device checks.

The shared parity tests compare default/configured native/Kotlin behavior and
observer freshness/route bindings. Run them when
changing common algorithms. Include tests for rejected samples, route resets,
concurrency/close, clock consistency, engine switching, cached/failed transfers,
and lifecycle recreation. Test Android native loading in a minified build, not
only debug. For iOS consumers, also link/run the host framework and app.

For streaming, compare repeated stock/NetQ sessions on physical devices under
controlled bandwidth, latency, outages, seeking, cache/DRM, and route changes.
Measure startup/rebuffer distributions, bitrate/switch tradeoffs, battery, CPU,
and memory. Report pauses/seeks separately from rebuffering. Trace replay and
smoke tests are regression tools, not proof of real-world superiority. The
streaming controller is experimental and has no Google/YouTube endorsement.

Before redistribution/publication, resolve inherited source provenance and retain
the Apache-2.0 project `LICENSE`/`NOTICE` and required dependency notices. The
project license does not override third-party rights. Do not assume arbitrary
public code is licensed, copy OSS without reviewing its license, or fabricate attribution.
Do not log credentials or add active downloads without the developer's intent.

When finishing, report changed files, chosen modules, clock/lifecycle ownership,
commands and results, unresolved build/platform issues, and remaining limitations.
Distinguish verified behavior from assumptions. Never claim a target was tested
when it only compiled or when the test environment was unavailable.

## 8. Prompt for Your AI Coding Assistant

Paste this into the host app's assistant and replace the bracketed values:

```text
Read the NetQ checkout's AGENTS.md, API sources, module build files, and README.
Integrate [netq / non-native-netq / both with a backend selector] into this app.
Platforms: [Android / iOS / both]. NetQ source location: [local checkout path].
Goal: [app-request diagnostics / opt-in Android device traffic / video adaptation / combination].
Existing network client/player: [names and versions]. For automatic adaptation,
also integrate netq-streaming with the appropriate Media3 or AVPlayer adapter.
For shared quality/freshness, include netq-observer and the chosen backend binding;
add netq-ktor only for automatic Ktor traffic instrumentation. Android device
traffic needs native netq's AndroidDeviceNetworkWatcher, API 24+, network-state
permission, and explicit start/stop/close; it is not a Kotlin-only or iOS API.
Inspect this app first and preserve its auth, cache, DRM, lifecycle, and UI design.
Use actual network/media bytes, explicit clock domains, and one adaptation owner.
Handle route changes, stale/failed data, cleanup, and independent backend types.
Do not invent published artifacts, JNI-free native support, or accuracy promises.
Add focused tests, run available builds, and summarize what remains unverified.
Flag licensing/provenance requirements before proposing redistribution.
```
