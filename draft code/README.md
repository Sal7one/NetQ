# netq Draft 1 (native C++ core + KMP glue)

This zip contains:
- `native/` : the C++ core library (thread-safe monitor, fixed ring buffer stability, safer boundary logic, clamped samples, config validation + last-error API).
- `kmp/`    : a Kotlin Multiplatform library module that uses:
  - Android: JNI bridge (`System.loadLibrary("netq_jni")`) calling the C API
  - iOS: Kotlin/Native cinterop calling the C API

## Android build (Gradle)

Open `kmp/` in Android Studio and build the `:netq` module.
It builds `libnetq_jni.so` from `src/androidMain/cpp` using CMake.

## iOS build note (linking)

The `:netq` module includes a cinterop definition (`src/nativeInterop/cinterop/netq.def`) and iOS Kotlin wrapper code.

You still need to link the native C++ library into the iOS binary. Easiest workflow:
1) Build a static library from `native/` for iOS (toolchain / Xcode).
2) Add `linkerOpts` to the iOS targets in `kmp/netq/build.gradle.kts`, e.g.
   ```
   binaries.all {
     linkerOpts("-L${projectDir}/../native/prebuilt/ios", "-lnetq-core")
   }
   ```
3) Ensure headers are found via the `.def` file (already configured).

## Security / correctness fixes included

- Thread-safety: `NetqMonitor` is protected by a mutex.
- Stability: ring-buffer iteration fixed (no stale zeros after wrap).
- Classification: non-adjacent transitions require crossing the FINAL boundary (prevents spike-promotions).
- Input hardening: sample kbps clamped to `[1, 200000]`.
- Config validation: create fails fast and sets `netq_last_error()`.
