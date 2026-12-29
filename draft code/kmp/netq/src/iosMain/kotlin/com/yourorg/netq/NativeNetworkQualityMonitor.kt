package com.yourorg.netq

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.cinterop.*
import netq.* // cinterop bindings

actual class NativeNetworkQualityMonitor actual constructor() : NetworkQualityMonitor {
  private val handle: CPointer<NetqMonitor>?
  private val state = MutableStateFlow(
    QualityReport(ConnectionQuality.UNKNOWN, null, 0.0, 0.0, 0, 0L)
  )

  init {
    val cfg = netq_config_defaults()
    handle = memScoped {
      val c = alloc<NetqConfig>()
      c.thresholds = cfg.thresholds
      c.sampling = cfg.sampling
      c.estimator = cfg.estimator
      c.hysteresis = cfg.hysteresis
      c.classifier = cfg.classifier
      netq_monitor_create(c.ptr)
    }
    if (handle == null) {
      throw IllegalStateException("netq_monitor_create failed: " + netq_last_error()?.toKString())
    }
    refresh()
  }

  override fun record(sample: ThroughputSample): Boolean {
    val m = handle ?: return false
    val ok = memScoped {
      val s = alloc<NetqSample>()
      s.bytes = sample.bytes
      s.duration_ms = sample.durationMillis
      s.at_ms = sample.atMillis
      netq_monitor_record(m, s.ptr) != 0
    }
    refresh()
    return ok
  }

  override fun hint(hint: NetworkHint) {
    val m = handle ?: return
    when (hint) {
      is NetworkHint.LinkDownstreamKbps -> netq_monitor_hint_link_kbps(m, hint.kbps, hint.atMillis)
      is NetworkHint.DefaultRouteChanged -> netq_monitor_route_changed(m)
    }
    refresh()
  }

  override fun current(): QualityReport = state.value
  override fun updates(): Flow<QualityReport> = state.asStateFlow()

  override fun reset(reason: String?) {
    val m = handle ?: return
    netq_monitor_reset(m)
    refresh()
  }

  override fun close() {
    val m = handle
    if (m != null) netq_monitor_destroy(m)
  }

  private fun refresh() {
    val m = handle ?: return
    val r = netq_monitor_current(m)
    state.value = r.toKotlin()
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
