# NetQ Compose demo

The demo compares the Kotlin and C++ monitors in one Android/iOS client. It
includes both builds; [integrating NetQ](../README.md) usually needs only one.
Switching backends starts a new history without discarding the GitHub client,
credentials, cached repository list or rate limits.

## Run locally

Use JDK 17 and Android SDK 36, the NDK and CMake 3.22.1. Set `sdk.dir` in
`local.properties`. From the repository root run:

```sh
./gradlew :composeApp:assembleDebug
```

Run `composeApp` from Android Studio on API 24+. For iOS use macOS with full
Xcode and the required SDK, not just Command Line Tools. Select the developer
directory (`DEVELOPER_DIR=/Applications/Xcode-beta.app/Contents/Developer` for
beta Xcode), open [the Xcode project](../iosApp/iosApp.xcodeproj) and select a
signing team for physical devices. The demo targets arm64 devices and simulators.
Override host/iOS CMake with `-Pnetq.cmakeExecutable=/path/to/cmake` if needed.
Windows users can substitute `gradlew.bat` for Android.

## What to try

- **Monitor, GitHub live:** real GitHub requests fetch one page of up to 50
  recently updated public repositories for `sal7one`. The request timeout is
  30 seconds and the response limit is 2 MiB. [Ktor](../netq-ktor/README.md)
  observes the body, not the parsed repository count. A request or parse error
  doesn't undo earlier accepted windows. The demo uses a 90-second freshness
  limit to accommodate slow polling, not the observer's 15-second default.
- **Monitor, Replay:** opt in to 52 simulated one-second downloads played
  at 2x speed. The blue line is input throughput and the mint line is the
  estimator output. Pause, scrub to sample 20, and switch C++ / Kotlin to
  compare the same input. Replay never feeds the live estimator.
- **Device** (Android only): opt in and choose the calling UID (`THIS_APP`)
  or aggregate counters across apps (`WHOLE_DEVICE`). Both are independent
  of HTTP observations. [Limits and lifecycle](../netq/DEVICE_WATCHER.md).
- **Streaming:** start playback to compare stock and NetQ adaptation on HLS
  (Android/iOS) or DASH (Android). The diagnostic monitor does not drive the
  player. [Streaming](../netq-streaming/README.md) is experimental; playback
  uses external media and consumes data.

The four dial sectors use 150, 550 and 2,000 kbps as boundaries. The estimate
can cross a boundary before the label changes. Three accepted windows unlock
the first label. After that, hysteresis and confirmation damp short swings.
Stability needs four windows. Confidence and stability are heuristic scores.
The live chart shows up to 48 observed estimates, in order, with no idle
samples invented between requests.

[View a paused replay](../docs/images/replay.png). At sample 28, the input
has already recovered to 6.3 Mbps while the smoothed estimate is still
828 kbps. A player needs faster feedback about its buffer and actual media
transfers. This is why Streaming has its own policy.

Live follows the app's Android default network or iOS path. Automatic requests
pause while offline or when Android reports unvalidated, captive or suspended
access. On recovery, old samples are discarded. iOS reports path availability,
not internet validation. Replay needs no internet. Playback handles route
changes separately. See [route states](../netq-observer/README.md#route-and-lifecycle).

<p>
  <img src="../docs/images/offline.png" width="32%" alt="No default route: Offline, no estimate, automatic requests paused">
  <img src="../docs/images/unvalidated.png" width="32%" alt="Wi-Fi connected but internet unverified, with no speed estimate">
</p>

These are two different Android 15 emulator states in the release app. The
first has no default network. In the second, Android's validation checks
were made to fail while Wi-Fi remained connected. Neither is a 0 Mbps sample.
When the route recovers, Live waits for new measurements before showing a band.

## GitHub access

No token is required. Polling runs only in foreground Live mode, every 75 seconds
anonymously or 12 seconds with an optional in-memory token. Leaving the foreground
cancels polling and in-flight work. A 401 with a token pauses automatic requests
until replacement or removal. During a credential's API cooldown, the demo can
fetch the public profile without the token and label repository data as cached
or unavailable. Neither polling nor credentials are required by the libraries.

## Verification

Run only the tasks relevant to your changes. `netq` and `composeApp` JVM tests
also build host JNI and require a host C++ compiler and CMake. The other unit
tests don't need that build. Android connected tests require a device or emulator;
the iOS tests need an installed simulator runtime.

```sh
./gradlew :composeApp:testDebugUnitTest :netq:testDebugUnitTest :non-native-netq:testDebugUnitTest
./gradlew :netq-observer:testDebugUnitTest :netq-ktor:testDebugUnitTest :netq-streaming:testDebugUnitTest
./gradlew :netq:connectedDebugAndroidTest
./gradlew :composeApp:iosSimulatorArm64Test :non-native-netq:iosSimulatorArm64Test
./gradlew :netq-streaming:iosSimulatorArm64Test
./gradlew :composeApp:linkDebugFrameworkIosSimulatorArm64
```

Standalone C++ regression suite:

```sh
cmake -S native -B build/native-tests -DNETQ_BUILD_TESTS=ON
cmake --build build/native-tests
ctest --test-dir build/native-tests --output-on-failure
```

## Release APK

`./gradlew :composeApp:assembleRelease` enables code and resource shrinking.
[Settings](../settings.gradle.kts) pin R8 8.13.19 for Kotlin 2.3 metadata with
AGP 8.11.2. Check shrinker compatibility in your host before changing plugins.
The demo supplies a no-op SLF4J backend; the libraries don't require one.

To sign it, supply a private properties file at
`~/.android/netq-release/signing.properties`, or specify a different file with
`-Pnetq.signingProperties=/path/to/signing.properties`:

```properties
storeFile=release.keystore
storePassword=YOUR_PRIVATE_PASSWORD
keyAlias=netq-release
keyPassword=YOUR_PRIVATE_PASSWORD
```

Relative keystore paths resolve beside that properties file. Keep the keystore
and passwords outside the repository; back them up securely to preserve the
ability to sign future updates. Without that file the release APK is unsigned
and must be signed before installation.

The signed output is `composeApp/build/outputs/apk/release/composeApp-release.apk`.
A different signing key cannot update a debug installation of the same app;
uninstalling removes local data. The [JNI target](../netq/src/androidMain/cpp/CMakeLists.txt)
sets 16 KB ELF alignment. Check APK ZIP alignment and every packaged native
library in a minified build; test JNI loading on the ABIs you ship. Keep the
[license and attribution requirements](../README.md#license) with any redistribution.
