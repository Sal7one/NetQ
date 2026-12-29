package com.yourorg.netq.device

import com.sal7one.netq.observer.NetworkAssessment
import com.yourorg.netq.NativeMonitorConfig

enum class DeviceTrafficScope { WHOLE_DEVICE, THIS_APP }
enum class DeviceTrafficStatus {
    STOPPED, STARTING, BASELINE, ACTIVE, IDLE, UNSUPPORTED,
    COUNTER_RESET, CLOCK_RESET, SAMPLING_GAP, WAITING, ERROR, CLOSED,
}

data class DeviceWatcherConfig(
    val scope: DeviceTrafficScope = DeviceTrafficScope.WHOLE_DEVICE,
    val pollIntervalMillis: Long = 1_000,
    val staleAfterMillis: Long = 15_000,
    val monitorConfig: NativeMonitorConfig = NativeMonitorConfig(),
) {
    init {
        require(pollIntervalMillis in 250..monitorConfig.maxDurationMillis)
        require(pollIntervalMillis >= monitorConfig.minDurationMillis)
        require(staleAfterMillis >= pollIntervalMillis)
    }
}

/**
 * Rates describe aggregate network-layer traffic, NOT spare capacity or a particular server.
 * The assessment's connectivity and transport describe the app's default network, not the
 * interfaces contributing to these counters. Without a default route the watcher reports
 * BASELINE with no sample timestamp or rates until callbacks signal a new route.
 * An unvalidated, captive or suspended route can show raw traffic but no throughput estimate.
 * VPNs, local traffic, multiple interfaces, and unrelated apps affect whole-device observations.
 */
data class DeviceTrafficReport(
    val scope: DeviceTrafficScope,
    val status: DeviceTrafficStatus = DeviceTrafficStatus.STOPPED,
    val assessment: NetworkAssessment = NetworkAssessment(),
    val sampledAtElapsedRealtimeMillis: Long? = null,
    val windowMillis: Long? = null,
    val receivedBytes: Long? = null,
    val sentBytes: Long? = null,
    val observedDownloadKbps: Double? = null,
    val observedUploadKbps: Double? = null,
    val linkDownstreamHintKbps: Int? = null,
    val linkUpstreamHintKbps: Int? = null,
    val isMetered: Boolean? = null,
    val isVpn: Boolean? = null,
)
