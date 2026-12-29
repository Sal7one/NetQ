# Android Device Watcher Validation

Checked October 4, 2026. This records regression/smoke checks, not a calibrated
capacity estimate, battery benchmark, or proof of congestion detection.

## Implementation Boundary

New Android `netq` API: `com.yourorg.netq.device.AndroidDeviceNetworkWatcher`.
The watcher owns a C++ counter-delta sampler and native monitor, an Android
default-route callback, and a Kotlin polling coroutine. It uses JNI to supported
TrafficStats/SystemClock APIs, not private Android kernel/service interfaces.
Both existing monitoring implementations remain intact. Measurement views stay
separate: request bytes, whole-device traffic, and media/controller evidence are
not fed twice into the same estimator.

## Checks Run

- All six modules' Android JVM suites: 73 tests, zero failures/errors. Includes
  nine new watcher tests for lifecycle/idempotence, receive/send separation,
  idle/upload-only expiry, counter reset/unsupported/gap handling, independent
  route/link hints, late callbacks, errors/retry, concurrent close, and config.
- Host native CTest: one executable, five regression groups, all passing.
  Delta tests include boot baseline, disjoint bytes, idle, duplicate timestamps,
  clock rollback, unsupported counters, counter rollback, sampling gaps, reset,
  and integer-limit arithmetic.
- Shared iOS suites: 62 tests across all six modules; zero failures/errors.
  Debug simulator framework linked successfully.
  This is regression coverage; no device-wide iOS watcher is implemented.
- Real Android API 36/arm64 emulator instrumentation: two tests passed. JNI reads
  aggregate and own-UID counters, resets baselines, and runs the public watcher
  through start/stop/restart/close against Android services, without test downloads.
- Signed minified demo: built, installed, launched; native library loaded and the
  **Watch device traffic** panel enabled. Live UI showed idle receive/send zero
  with UNKNOWN/stale evidence, not a fabricated POOR result. Disabling Wi-Fi/data
  showed no default route and cleared measurement evidence. Re-enabling restored
  route/validation; no fatal/native-link errors were found. The stop button worked.
- APK signature verification and ZIP alignment checks passed. `libnetq_jni.so`
  has 16-KiB LOAD alignment in all four ABIs. This does not validate every bundled
  dependency or establish physical 16-KiB-device compatibility.
- `git diff --check` passed.

The Android tests used a separately launched read-only emulator; the existing
user emulator and its data were not modified. The local preview APK and checksum
are under `build/releases/netq-device-watcher-preview-2026-10-04.*`. Existing
v0.1.0 release assets were preserved. This validation was recorded before GitHub
publication; see [v0.2.0 release notes](releases/v0.2.0.md) for the versioned APK.

## Reproduction

Use JDK 17 and this checkout's pinned Android SDK/NDK/CMake tooling:

```sh
./gradlew :netq:testDebugUnitTest :non-native-netq:testDebugUnitTest \
  :netq-observer:testDebugUnitTest :netq-ktor:testDebugUnitTest \
  :netq-streaming:testDebugUnitTest :composeApp:testDebugUnitTest \
  :composeApp:assembleRelease
ctest --test-dir build/native-host --output-on-failure
./gradlew :netq:connectedDebugAndroidTest
DEVELOPER_DIR=/Applications/Xcode-beta.app/Contents/Developer ./gradlew \
  :netq-observer:iosSimulatorArm64Test :netq-ktor:iosSimulatorArm64Test \
  :non-native-netq:iosSimulatorArm64Test :netq-streaming:iosSimulatorArm64Test \
  :composeApp:iosSimulatorArm64Test :composeApp:linkDebugFrameworkIosSimulatorArm64
DEVELOPER_DIR=/Applications/Xcode-beta.app/Contents/Developer ./gradlew :netq:iosSimulatorArm64Test
```

Actual Android instrumentation was also run by installing the library's test APK
and running `com.yourorg.netq.test/androidx.test.runner.AndroidJUnitRunner` on the
isolated emulator. The library test target uses SDK 36 so modern Android does not
reject it as a deprecated-target APK. Legacy native APIs still have minimum 23;
the new default-route watcher requires API 24.

## Remaining Validation

Physical devices, OEM counter/accounting differences, VPNs, simultaneous Wi-Fi/
cellular routes, shared UIDs, background/Doze scheduling, long-running resource
usage, battery costs, and throughput-drop response under a controlled continuous
workload remain unvalidated. No idle-capacity measurement, latency/loss metric,
exact server attribution, or reliable distinction between reduced demand and
reduced capacity is claimed. See [the integration contract](../netq/DEVICE_WATCHER.md).
