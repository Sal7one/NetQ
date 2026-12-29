# Facebook Connection Class Compared With NetQ

NetQ already provides simple network-quality bands. The next usability improvement
should be an easier observation API and traffic adapters, not another number that
claims to describe accuracy. Keep app-network advice separate from playback
adaptation: video decisions also need the player's buffer and available formats.

This describes the original source-study baseline and proposals; it is not the
current API reference. Follow-up work implemented `netq-observer`, `netq-ktor`,
streaming assessment flows, configurable native policy, and the opt-in Android
[device traffic watcher](../netq/DEVICE_WATCHER.md), without copying Facebook source.
See the root README and [math benchmark](estimator-comparison.md) for current behavior.

## Study Scope

Reviewed on October 4, 2026:

- Facebook checkout: commit `7282817fcf890c9ace568d0cc260e51c83954d7a`.
- NetQ baseline: the original v0.1.0 implementation, before the clean publication snapshot.
- All five Facebook library types, their nested types, the sample activity,
  its helpers, and the test class were inspected.
- The external reference clone is a sibling checkout named
  `network-connection-class-reference`, not a NetQ module or dependency.

Facebook's last commit is from September 2015. GitHub marks the
[repository](https://github.com/facebookarchive/network-connection-class)
archived on March 3, 2020. It is a Java Android library, not a C++ streaming SDK.

## The Idea Without the Math

The library observes received bytes during network activity. It divides bytes by
elapsed time, smooths successive rates, and groups the result into a quality band.
An app can then choose lighter images or defer optional work.

```text
Observed traffic -> measured download rate -> smoothed estimate -> quality band
```

That measures the traffic actually observed, not the maximum capacity of the
connection. A small response, a slow server, or an idle downloader can limit what
the measurement reveals. No recent download is not evidence that the phone is
offline. Facebook's
[README](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/README.md)
describes passive observation and application-level adaptation; it does not
implement a video player or choose its tracks.

## Class-by-Class Study

### ConnectionClassManager

The central singleton accepts bytes/duration through `addBandwidth`, exposes
an estimated rate and quality getter, and manages change listeners. It combines
smoothing, confirmation, and hysteresis.

Its getter maps the estimate immediately; listeners and `register` use a
separately confirmed state. These can disagree. Reset does not clear every
transition field or notify listeners. Registration, removal, and reset are not
serialized with all measurements; callbacks run inside the measurement lock.
Negative bytes with negative duration can pass validation.

`ConnectionClassManagerHolder` lazily creates the singleton.
`ConnectionClassStateChangeListener` is its one-method callback contract.
These are helper types, not separate estimators.
See the
[manager source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/main/java/com/facebook/network/connectionclass/ConnectionClassManager.java).

### ConnectionQuality

A five-value enum: `POOR`, `MODERATE`, `GOOD`, `EXCELLENT`, `UNKNOWN`.
Nominal boundaries are 150, 550, and 2,000 kbps. These are downstream speed
categories, not connectivity states, upload measurements, or video resolutions.
`UNKNOWN` is last in Facebook's declaration but first in NetQ's: never convert
between implementations using enum ordinals.
See the
[enum source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/main/java/com/facebook/network/connectionclass/ConnectionQuality.java).

### ExponentialGeometricAverage

A package-private smoother operating in logarithmic space. The first observation
initializes it. With default decay 0.05, its early newcomer weight is
`0.05 + 0.95 / (n + 1)`, where `n` is the existing observation count.
Steady-state weight 0.05 begins on observation 22.

NetQ instead uses `1 / (n + 1)` during its first 20 observations, then 0.05.
The approaches are related, but they are **not identical ports**. Neither legacy
smoother weights an observation by its transfer duration or expires idle data.
See the
[Facebook smoother](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/main/java/com/facebook/network/connectionclass/ExponentialGeometricAverage.java)
and NetQ's [active C++ implementation](../native/src/log_ema_estimator.cpp).

### DeviceBandwidthSampler

An optional singleton sampler using a background `HandlerThread`, roughly
one-second counter deltas, and monotonic elapsed time. `startSampling` and
`stopSampling` reference-count active users.

It calls `TrafficStats.getTotalRxBytes`: measurements cover the **whole device**,
not one app, request, or video. `DeviceBandwidthSamplerHolder` creates the
singleton; `SamplingHandler` schedules polling. There is no thread shutdown.
Unbalanced stops can underflow the counter; an already-running poll can race a
stop and schedule another poll. There is no transfer/cache/failure attribution
or explicit unsupported-counter handling.
See the
[sampler source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/main/java/com/facebook/network/connectionclass/DeviceBandwidthSampler.java).

Android documents total counters as network-layer traffic across interfaces.
Own-UID counters can narrow observation to an app, but still do not identify an
individual request. Prefer request/media instrumentation for scoped evidence;
do not present device polling as a portable KMP capability.
See [Android TrafficStats](https://developer.android.com/reference/android/net/TrafficStats#getTotalRxBytes()).

### ByteArrayScanner

A package-private delimiter parser over a byte array. It reads strings and
unsigned decimal integers, compares tokens, and skips fields. It has no callers
in this checkout, so it is not part of the active measurement pipeline.

Integer overflow is unchecked, the supplied length is not checked against the
array size, and strings use the default charset. NetQ does not need a port of
this unused utility.
See the
[scanner source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/main/java/com/facebook/network/connectionclass/ByteArrayScanner.java).

### ConnectionClassTest and Its Listener

`ConnectionClassTest` has nine tests covering the moving average, ignored low
rates, notification counts, and adjacent hysteresis transitions.
`TestBandwidthStateChangeListener` records notifications and registers itself.
Listeners are not removed between tests, and the singleton's partial reset
allows test state to persist.

The suite does not exercise the sampler, scanner, concurrent lifecycle operations,
staleness, route changes, or multi-band transitions.
See the
[test source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass/src/test/java/com/facebook/network/connectionclass/ConnectionClassTest.java).

### MainActivity and Its Helpers

The demonstration activity shows a quality label and a download button.
`ConnectionChangedListener` moves callback updates onto the UI thread.
`DownloadImage` uses `AsyncTask` to consume a response while sampling, then
retries while quality remains unknown. Anonymous click/runnable handlers wire
the button and UI update.

This is a historical download demonstration, not a player. Its plain-HTTP
endpoint, lack of explicit timeouts/cancellation, and lifecycle ownership should
not be copied into a modern app.
See the
[sample source](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/connectionclass-sample/src/main/java/com/facebook/network/connectionclass/sample/MainActivity.java).

## Capability Comparison

| Capability | Facebook Connection Class | NetQ today |
| --- | --- | --- |
| Platforms | Android Java | Android/iOS Kotlin APIs; native or Kotlin monitor |
| Simple quality labels | Five bands | Same named bands and nominal default boundaries |
| Measurement ownership | Manual bytes/time or device-wide sampler | Host feeds transfers; media adapters instrument playback |
| Early smoothing | Facebook-specific weighted warmup | Running geometric mean warmup in both backends |
| Read/observe consistency | Immediate getter vs confirmed callback state | Same confirmed immutable report for reads and Flow |
| Multi-band hysteresis | Tests the current band's boundary | Tests the target entry boundary |
| Reset/lifecycle | Global state, partial reset, manual listener removal | Per-instance reset, route hints, idempotent close |
| Idle freshness | No expiry | Legacy monitors: no expiry; streaming: explicit freshness |
| Failures/cache/buffer | No dedicated model | Legacy monitors: host handles these; streaming: dedicated inputs/policy |
| Automatic video adaptation | Not implemented | Experimental Media3 selector and AVPlayer advisory adapter |
| Beginner-friendly integration | Small API plus sampler | Bands exist; shared facade and general HTTP adapters are missing |

The NetQ comparison is grounded in its
[native Kotlin API](../netq/src/commonMain/kotlin/com/yourorg/netq/Api.kt),
[Kotlin monitor](../non-native-netq/src/commonMain/kotlin/com/yourorg/netq/NativeNetworkQualityMonitor.kt),
[C++ classifier](../native/src/quality_classifier.cpp), and
[streaming controller](../netq-streaming/src/commonMain/kotlin/com/sal7one/netq/streaming/StreamingController.kt).

Both legacy monitors discard rates below 10 kbps by default. NetQ also requires
at least 8,000 bytes and 50-30,000 ms. These policies filter questionable
observations but can hide very slow transfers; a legacy band is not a stall-aware
playback policy. NetQ's confidence/stability fields are heuristics, not calibrated
accuracy probabilities. Native execution does not make the same estimator more
accurate than Kotlin execution.

## Small Behavior Checks

The unchanged Facebook classes were compiled directly with JDK 17 and a cached
annotation dependency. A temporary assertion harness passed these checks:

| Check | Observed result |
| --- | --- |
| Fresh manager after one 100-kbps sample | Getter `POOR`; confirmed state `UNKNOWN`; no notification |
| Repeated identical samples in a fresh process | First confirmed notification on sample 6 |
| Reset after that confirmation | No reset notification; next confirmation on sample 5 |
| Negative bytes and negative duration | Accepted as a positive 100-kbps measurement |
| Scanner reading `2147483648` | Wrapped to `-2147483648` |
| Smoothing 100 then 10,000 kbps | Facebook: 1,122.018454; NetQ C++: 1,000.000000 |

The NetQ number was checked by compiling its active C++ EMA source separately;
its Kotlin source uses the same warmup formula. These are targeted behavior
checks, not the original nine-test suite, an Android sampler run, or a playback
benchmark. The original Android build was not run: it pins Gradle 2.6, Android
plugin 1.3.0, and SDK 21. No new NetQ app/device validation was performed for this
documentation-only change.

## Use the Existing Simple API Today

Developers do not have to interpret confidence or stability to observe bands.
The following uses the **existing Kotlin-only API**, not a proposed extension:

```kotlin
import com.yourorg.netq.nonnative.ConnectionQuality
import com.yourorg.netq.nonnative.NetworkQualityMonitor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

fun observedQuality(monitor: NetworkQualityMonitor): Flow<ConnectionQuality> =
    monitor.updates()
        .map { it.quality }
        .distinctUntilChanged()
```

Call `monitor.current().quality` for the matching snapshot. For the native
backend, use its corresponding `com.yourorg.netq` types instead; the packages'
types are not interchangeable.

The host must still feed actual transfers. Creating a monitor or collecting
its Flow does not start observing network traffic automatically. Collect in an
owned lifecycle scope, reset on route changes, cancel collectors, and close
the owned monitor. Keep durations monotonic and event/reset timestamps in one
consistent domain. See [AGENTS.md](../AGENTS.md) for both backends' clock rules.

## Proposed Developer API

This section is a design recommendation. **None of these new names is exported
by the current SDK.** Preserve existing APIs and add a small facade with separate
backend bindings. A Kotlin-only integration must not acquire an NDK dependency
just to use the facade.

### App Network Observation

Provide `currentQuality()` and `qualityChanges()` for the simplest case.
Provide a richer immutable `NetworkAssessment` for applications that need to
make decisions safely:

| Proposed field | Meaning |
| --- | --- |
| `quality` | Confirmed observed-throughput band |
| `freshness` | `UNKNOWN`, `FRESH`, or `STALE` evidence |
| `routeAvailability` | `UNKNOWN`, `NO_DEFAULT_ROUTE`, or `HAS_DEFAULT_ROUTE`, supplied by platform observation |
| `reason` | Explanation such as insufficient samples, recent transfer, route change, or old evidence |
| `estimatedKbps` | Optional diagnostic value; absent as a usable estimate when stale |

Default-route availability is not proof that a particular server or the internet
is reachable. Authentication errors, server failures, and missing route evidence
must not be converted into a fabricated speed measurement or an `OFFLINE` band.

Freshness should track the last **accepted transfer**, not
`QualityReport.lastUpdatedAtMillis`, which hints/reset can also change. Use an
owned monotonic clock and expiry task so a quiet app can publish a stale
assessment without waiting for another request. Preserve the historical band
if useful, but clearly mark it stale and do not use it to justify heavier work.

Add opt-in HTTP-client adapters that observe the host's existing traffic,
preserving authentication, cache, streaming bodies, and cancellation. Count
network bytes once; do not buffer entire responses or launch speed probes by
default. Tag evidence by session/route and ignore old in-flight completions.
Keep failed, cached, and rejected transfers distinguishable from accepted samples.

Configurable application policies can then translate an assessment into actions
such as lighter images or deferred prefetch. Those are host policy choices, not
universal promises about what every `GOOD` connection can support.

### Playback Observation

Build a separate convenience surface over the existing `StreamingController`
and platform adapters. Expose the decision, its reason, estimate freshness,
buffer state, and observed playback metrics without requiring an app to
understand filter internals.

The existing `StreamingDecision` already explains `LOW_BUFFER`, `FAILURE`,
`STALE`, `BANDWIDTH_DROP`, `HOLD`, and `UPGRADE` (plus `STARTUP`). A lifecycle-owned
decision/status Flow would improve observability without adding a second
adaptation algorithm. On iOS, distinguish an advisory bitrate budget from the
actual rendition AVPlayer chooses; do not invent exact track control.

Never map `EXCELLENT` directly to 1080p. Use manifest bitrates, player buffer,
audio reserve, playback speed, failures, and freshness. Keep one adaptation
owner and follow the existing [streaming contract](../netq-streaming/README.md).

### Implementation Order and Acceptance

1. Add equivalent quality-only helpers for both monitor packages and examples.
2. Add the opt-in engine-neutral assessment facade with explicit freshness,
   route evidence, clock, and lifecycle ownership.
3. Instrument one HTTP client first; add other clients only with ownership,
   cache, cancellation, and real-transfer tests.
4. Add streaming decision observation without replacing the existing selector.

Verify read/observe consistency, band-only deduplication, silent expiry,
insufficient data, rejected samples, route-generation handling, backend selection,
and close during concurrent traffic. Playback still requires repeated controlled
stock/NetQ comparisons on physical devices. A clearer API is a usability
improvement, not evidence of superior prediction or Google/YouTube endorsement.

## Source-Reuse Boundary

No Facebook implementation source was added to NetQ by this study. Its
[LICENSE](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/LICENSE)
contains BSD-style terms and it also includes a separate
[PATENTS file](https://github.com/facebookarchive/network-connection-class/blob/7282817fcf890c9ace568d0cc260e51c83954d7a/PATENTS).
The sample activity additionally carries a non-commercial testing/evaluation
header. Review those files and clarify the sample's terms before copying code;
NetQ's Apache-2.0 selection does not replace upstream terms or resolve the
provenance of earlier inherited/draft material.
