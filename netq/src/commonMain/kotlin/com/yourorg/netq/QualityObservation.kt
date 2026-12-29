package com.yourorg.netq

import com.sal7one.netq.observer.BackendReport
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.ObserverConfig
import com.sal7one.netq.observer.QualityBackend
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Create once per session. Closing the observer releases the monitor and freshness worker. */
fun nativeQualityObserver(
    config: ObserverConfig = ObserverConfig(),
    monitorConfig: NativeMonitorConfig = NativeMonitorConfig(),
): NetworkQualityObserver = NetworkQualityObserver(NativeNetworkQualityMonitor(monitorConfig).asQualityBackend(), config)

fun NetworkQualityMonitor.currentQuality(): ConnectionQuality = current().quality
fun NetworkQualityMonitor.qualityChanges(): Flow<ConnectionQuality> = updates().map { it.quality }.distinctUntilChanged()

/** Ownership transfers to the observer. Feed through that observer, not directly to this monitor. */
fun NativeNetworkQualityMonitor.asQualityBackend(): QualityBackend = object : QualityBackend {
    override fun accepts(bytes: Long, durationMillis: Long): Boolean = bytes > 0 && bytes >= config.minBytesPerSample &&
        durationMillis in config.minDurationMillis..config.maxDurationMillis &&
        bytes.toDouble() * 8.0 / durationMillis >= config.minKbps
    override fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean =
        this@asQualityBackend.record(ThroughputSample(bytes, durationMillis, atMillis))
    override fun current(): BackendReport = this@asQualityBackend.current().let {
        BackendReport(when (it.quality) {
            ConnectionQuality.UNKNOWN -> NetworkQuality.UNKNOWN
            ConnectionQuality.POOR -> NetworkQuality.POOR
            ConnectionQuality.MODERATE -> NetworkQuality.MODERATE
            ConnectionQuality.GOOD -> NetworkQuality.GOOD
            ConnectionQuality.EXCELLENT -> NetworkQuality.EXCELLENT
        }, it.estimatedKbps, it.sampleCount)
    }
    override fun reset(atMillis: Long) = this@asQualityBackend.hint(NetworkHint.DefaultRouteChanged(atMillis))
    override fun close() = this@asQualityBackend.close()
}
