package com.yourorg.netq

import kotlinx.coroutines.flow.Flow

enum class ConnectionQuality { UNKNOWN, POOR, MODERATE, GOOD, EXCELLENT }

data class ThroughputSample(
  val bytes: Long,
  val durationMillis: Long,
  val atMillis: Long,
)

sealed interface NetworkHint {
  data class LinkDownstreamKbps(val kbps: Int, val atMillis: Long) : NetworkHint
  data class DefaultRouteChanged(val atMillis: Long) : NetworkHint
}

data class QualityReport(
  val quality: ConnectionQuality,
  val estimatedKbps: Double?, // null until the first accepted sample
  val confidence: Double,
  val stability: Double,
  val sampleCount: Int,
  val lastUpdatedAtMillis: Long
)

/**
 * Thread-safe synchronous estimator. Only accepted records advance classification.
 * After close, writes are ignored and current/updates expose an empty snapshot.
 * updates is a StateFlow: it retains the final snapshot and does not complete.
 * Timestamps are non-negative milliseconds in one consistent clock domain.
 */
interface NetworkQualityMonitor : AutoCloseable {
  fun record(sample: ThroughputSample): Boolean
  fun hint(hint: NetworkHint)
  fun current(): QualityReport
  fun updates(): Flow<QualityReport>
  fun reset(reason: String? = null)
  override fun close()
}

/** Platform-native monitor powered by the C/C++ core. */
expect class NativeNetworkQualityMonitor : NetworkQualityMonitor {
  constructor()
  constructor(config: NativeMonitorConfig)
  val config: NativeMonitorConfig
  override fun record(sample: ThroughputSample): Boolean
  override fun hint(hint: NetworkHint)
  override fun current(): QualityReport
  override fun updates(): Flow<QualityReport>
  override fun reset(reason: String?)
  override fun close()
}
