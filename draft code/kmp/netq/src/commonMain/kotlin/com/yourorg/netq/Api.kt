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
  val estimatedKbps: Double?, // null if unknown
  val confidence: Double,
  val stability: Double,
  val sampleCount: Int,
  val lastUpdatedAtMillis: Long
)

interface NetworkQualityMonitor : AutoCloseable {
  fun record(sample: ThroughputSample): Boolean
  fun hint(hint: NetworkHint)
  fun current(): QualityReport
  fun updates(): Flow<QualityReport>
  fun reset(reason: String? = null)
  override fun close()
}

/** Platform-native monitor powered by the C/C++ core. */
expect class NativeNetworkQualityMonitor() : NetworkQualityMonitor
