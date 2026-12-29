package com.yourorg.netq.nonnative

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
  val estimatedKbps: Double?,
  val confidence: Double,
  val stability: Double,
  val sampleCount: Int,
  val lastUpdatedAtMillis: Long
)

data class NetqThresholds(
  val poorMaxKbps: Int = 150,
  val moderateMaxKbps: Int = 550,
  val goodMaxKbps: Int = 2000,
)

data class NetqSamplingConfig(
  val minBytesPerSample: Long = 8000,
  val minDurationMs: Long = 50,
  val maxDurationMs: Long = 30_000,
  val minKbps: Double = 10.0,
)

data class NetqEstimatorConfig(
  val decayConstant: Double = 0.05,
)

data class NetqHysteresisConfig(
  val hysteresisPercent: Double = 20.0,
)

data class NetqClassifierConfig(
  val samplesToConfirmChange: Int = 5,
)

data class NetqConfig(
  val thresholds: NetqThresholds = NetqThresholds(),
  val sampling: NetqSamplingConfig = NetqSamplingConfig(),
  val estimator: NetqEstimatorConfig = NetqEstimatorConfig(),
  val hysteresis: NetqHysteresisConfig = NetqHysteresisConfig(),
  val classifier: NetqClassifierConfig = NetqClassifierConfig(),
) {
  companion object {
    fun defaults(): NetqConfig = NetqConfig()
  }
}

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
