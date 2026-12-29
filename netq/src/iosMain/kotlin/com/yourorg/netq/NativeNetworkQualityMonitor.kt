package com.yourorg.netq

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.cinterop.*
import netq.*
import cnames.structs.NetqMonitor
import platform.Foundation.NSRecursiveLock

@OptIn(ExperimentalForeignApi::class)
actual class NativeNetworkQualityMonitor : NetworkQualityMonitor {
  actual val config: NativeMonitorConfig
  private val lock = NSRecursiveLock()
  private var handle: CPointer<NetqMonitor>? = null
  private val state = MutableStateFlow(emptyReport(platformCurrentTimeMillis()))

  actual constructor() : this(NativeMonitorConfig())

  actual constructor(config: NativeMonitorConfig) {
    this.config = config
    handle = memScoped {
      val c = alloc<netq.NetqConfig>()
      c.thresholds.poor_max_kbps = config.poorMaxKbps
      c.thresholds.moderate_max_kbps = config.moderateMaxKbps
      c.thresholds.good_max_kbps = config.goodMaxKbps
      c.sampling.min_bytes_per_sample = config.minBytesPerSample
      c.sampling.min_duration_ms = config.minDurationMillis
      c.sampling.max_duration_ms = config.maxDurationMillis
      c.sampling.min_bits_per_ms = config.minKbps
      c.estimator.decay_constant = config.decayConstant
      c.hysteresis.hysteresis_percent = config.hysteresisPercent
      c.classifier.samples_to_confirm_change = config.samplesToConfirmChange
      netq_monitor_create(c.ptr)
    }
    if (handle == null) {
      throw IllegalStateException("netq_monitor_create failed: " + netq_last_error()?.toKString())
    }
    refresh()
  }

  actual override fun record(sample: ThroughputSample): Boolean = locked {
    val m = handle ?: return@locked false
    val ok = memScoped {
      val s = alloc<NetqSample>()
      s.bytes = sample.bytes
      s.duration_ms = sample.durationMillis
      s.at_ms = sample.atMillis
      netq_monitor_record(m, s.ptr) != 0
    }
    refresh()
    ok
  }

  actual override fun hint(hint: NetworkHint): Unit = locked {
    val m = handle ?: return@locked
    when (hint) {
      is NetworkHint.LinkDownstreamKbps -> netq_monitor_hint_link_kbps(m, hint.kbps, hint.atMillis)
      is NetworkHint.DefaultRouteChanged -> netq_monitor_reset_at(m, hint.atMillis)
    }
    refresh()
  }

  actual override fun current(): QualityReport = state.value
  actual override fun updates(): Flow<QualityReport> = state.asStateFlow()

  actual override fun reset(reason: String?): Unit = locked {
    val m = handle ?: return@locked
    netq_monitor_reset_at(m, platformCurrentTimeMillis())
    refresh()
  }

  actual override fun close(): Unit = locked {
    val m = handle ?: return@locked
    handle = null
    netq_monitor_destroy(m)
    state.value = emptyReport(platformCurrentTimeMillis())
  }

  private fun refresh() {
    val m = handle ?: return
    val r = netq_monitor_current(m)
    state.value = r.useContents { toKotlin() }
  }

  private inline fun <T> locked(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }

  private fun NetqReport.toKotlin(): QualityReport {
    val q = when (this.quality) {
      NETQ_QUALITY_POOR -> ConnectionQuality.POOR
      NETQ_QUALITY_MODERATE -> ConnectionQuality.MODERATE
      NETQ_QUALITY_GOOD -> ConnectionQuality.GOOD
      NETQ_QUALITY_EXCELLENT -> ConnectionQuality.EXCELLENT
      else -> ConnectionQuality.UNKNOWN
    }
    val est = if (this.estimated_kbps.isNaN()) null else this.estimated_kbps
    return QualityReport(
      quality = q,
      estimatedKbps = est,
      confidence = this.confidence,
      stability = this.stability,
      sampleCount = this.sample_count,
      lastUpdatedAtMillis = this.last_updated_ms
    )
  }
}
