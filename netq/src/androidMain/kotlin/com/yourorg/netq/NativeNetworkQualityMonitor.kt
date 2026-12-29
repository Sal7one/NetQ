package com.yourorg.netq

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

actual class NativeNetworkQualityMonitor : NetworkQualityMonitor {
  actual val config: NativeMonitorConfig
  private val lock = Any()
  // The pointer never escapes. All use after construction, including destruction, holds lock.
  private var handle: Long = 0L
  private val state = MutableStateFlow(emptyReport(platformCurrentTimeMillis()))
  private val reports = state.asStateFlow()

  actual constructor() : this(NativeMonitorConfig())

  actual constructor(config: NativeMonitorConfig) {
    this.config = config
    System.loadLibrary("netq_jni")
    handle = if (config == NativeMonitorConfig()) nativeCreate() else nativeCreateConfigured(
      config.poorMaxKbps, config.moderateMaxKbps, config.goodMaxKbps,
      config.minBytesPerSample, config.minDurationMillis, config.maxDurationMillis,
      config.minKbps, config.decayConstant, config.hysteresisPercent, config.samplesToConfirmChange,
    )
    if (handle == 0L) {
      throw IllegalStateException("nativeCreate failed: " + nativeLastError())
    }
    try {
      refresh()
    } catch (failure: Throwable) {
      // The caller cannot close a monitor whose initial JNI report failed.
      destroyHandle()
      throw failure
    }
  }

  actual override fun record(sample: ThroughputSample): Boolean = synchronized(lock) {
    if (handle == 0L) return@synchronized false
    val ok = nativeRecord(handle, sample.bytes, sample.durationMillis, sample.atMillis)
    if (ok) refresh()
    ok
  }

  actual override fun hint(hint: NetworkHint): Unit = synchronized(lock) {
    if (handle == 0L) return@synchronized
    when (hint) {
      is NetworkHint.LinkDownstreamKbps -> nativeHintLinkKbps(handle, hint.kbps, hint.atMillis)
      is NetworkHint.DefaultRouteChanged -> nativeReset(handle, hint.atMillis)
    }
    refresh()
  }

  actual override fun current(): QualityReport = state.value
  actual override fun updates(): Flow<QualityReport> = reports

  actual override fun reset(reason: String?): Unit = synchronized(lock) {
    if (handle == 0L) return@synchronized
    nativeReset(handle, platformCurrentTimeMillis())
    refresh()
  }

  actual override fun close(): Unit = synchronized(lock) {
    if (handle == 0L) return@synchronized
    destroyHandle()
    state.value = emptyReport(platformCurrentTimeMillis())
  }

  private fun destroyHandle() {
    val previous = handle
    handle = 0L
    nativeDestroy(previous)
  }

  private fun refresh() {
    state.value = checkNotNull(nativeCurrent(handle)) { "Missing native quality report" }
  }

  // Called by JNI with NetqConnectionQuality codes, not Kotlin enum ordinals.
  @Suppress("unused")
  private fun makeReport(quality: Int, estimate: Double, confidence: Double, stability: Double,
                         count: Int, updatedAt: Long): QualityReport =
    QualityReport(
      when (quality) {
        1 -> ConnectionQuality.POOR
        2 -> ConnectionQuality.MODERATE
        3 -> ConnectionQuality.GOOD
        4 -> ConnectionQuality.EXCELLENT
        else -> ConnectionQuality.UNKNOWN
      },
      if (estimate.isNaN()) null else estimate, confidence, stability, count, updatedAt,
    )

  private external fun nativeCreate(): Long
  private external fun nativeCreateConfigured(poor: Int, moderate: Int, good: Int, minBytes: Long,
    minDuration: Long, maxDuration: Long, minKbps: Double, decay: Double, hysteresis: Double, confirm: Int): Long
  private external fun nativeDestroy(handle: Long)
  private external fun nativeRecord(handle: Long, bytes: Long, durationMs: Long, atMs: Long): Boolean
  private external fun nativeHintLinkKbps(handle: Long, kbps: Int, atMs: Long)
  private external fun nativeReset(handle: Long, atMs: Long)
  private external fun nativeCurrent(handle: Long): QualityReport?
  private external fun nativeLastError(): String
}
