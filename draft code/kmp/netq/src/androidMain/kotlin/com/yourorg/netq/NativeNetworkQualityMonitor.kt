package com.yourorg.netq

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

actual class NativeNetworkQualityMonitor actual constructor() : NetworkQualityMonitor {
  private var handle: Long = 0L
  private val state = MutableStateFlow(
    QualityReport(ConnectionQuality.UNKNOWN, null, 0.0, 0.0, 0, 0L)
  )

  init {
    System.loadLibrary("netq_jni")
    handle = nativeCreate()
    if (handle == 0L) {
      throw IllegalStateException("nativeCreate failed: " + nativeLastError())
    }
    refresh()
  }

  override fun record(sample: ThroughputSample): Boolean {
    val ok = nativeRecord(handle, sample.bytes, sample.durationMillis, sample.atMillis)
    refresh()
    return ok
  }

  override fun hint(hint: NetworkHint) {
    when (hint) {
      is NetworkHint.LinkDownstreamKbps -> nativeHintLinkKbps(handle, hint.kbps, hint.atMillis)
      is NetworkHint.DefaultRouteChanged -> nativeRouteChanged(handle)
    }
    refresh()
  }

  override fun current(): QualityReport = state.value
  override fun updates(): Flow<QualityReport> = state.asStateFlow()

  override fun reset(reason: String?) {
    nativeReset(handle)
    refresh()
  }

  override fun close() {
    val h = handle
    handle = 0L
    if (h != 0L) nativeDestroy(h)
  }

  private fun refresh() {
    if (handle == 0L) return
    val r = nativeCurrent(handle)
    state.value = r
  }

  private external fun nativeCreate(): Long
  private external fun nativeDestroy(handle: Long)
  private external fun nativeRecord(handle: Long, bytes: Long, durationMs: Long, atMs: Long): Boolean
  private external fun nativeHintLinkKbps(handle: Long, kbps: Int, atMs: Long)
  private external fun nativeRouteChanged(handle: Long)
  private external fun nativeReset(handle: Long)
  private external fun nativeCurrent(handle: Long): QualityReport
  private external fun nativeLastError(): String
}
