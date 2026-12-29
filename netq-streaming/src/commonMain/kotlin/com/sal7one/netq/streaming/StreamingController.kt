package com.sal7one.netq.streaming

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Synchronous, thread-safe ABR policy. It owns no player, worker, timer, or network request. */
class StreamingController(val config: StreamingConfig = StreamingConfig()) {
    private val status = MutableStateFlow<StreamingAssessment?>(null)
    private val lock = StreamingLock()
    private var fastLog: Double? = null
    private var slowLog: Double? = null
    private var lastAt: Long? = null
    private var count = 0
    private var failures = 0
    private var latencyMs: Double? = null
    private var pendingUpgrade: String? = null
    private var pendingSince = 0L
    private var epoch = 0L
    private var lastEventAt: Long? = null

    /** Emits when select/videoBudget evaluates real player state; null initially and on reset. Cancel collectors with the player. */
    fun assessments(): StateFlow<StreamingAssessment?> = status.asStateFlow()
    fun currentAssessment(): StreamingAssessment? = status.value

    fun generation(): Long = lock.withLock { epoch }

    /** Progress samples must cover disjoint byte/time windows; do not re-record their total on completion. */
    fun record(transfer: MediaTransfer, generation: Long? = null): Boolean = lock.withLock {
        if (generation != null && generation != epoch) return@withLock false
        if (transfer.atMs < 0 || transfer.fromCache || transfer.outcome == TransferOutcome.CANCELLED) return@withLock false
        val latency = transfer.timeToFirstByteMs
        if (transfer.durationMs < 0 || transfer.bytes < 0 || latency != null && (latency < 0 ||
            latency > transfer.durationMs) || lastEventAt?.let { transfer.atMs < it } == true) return@withLock false
        if (transfer.outcome == TransferOutcome.FAILED) {
            failures = (failures + 1).coerceAtMost(4)
            lastEventAt = transfer.atMs
            clearUpgrade()
        }
        if (transfer.outcome == TransferOutcome.SUCCESS && transfer.bytes == 0L) {
            failures = 0
            lastEventAt = transfer.atMs
            return@withLock false
        }
        val bodyMs = transfer.durationMs - (latency ?: 0)
        if (transfer.bytes == 0L || bodyMs <= 0) return@withLock false
        val kbps = transfer.bytes.toDouble() * 8 / bodyMs
        if (!kbps.isFinite() || kbps <= 0) return@withLock false
        // Selection may not run at all while a prefetched buffer drains.
        if (lastAt?.let { transfer.atMs - it > config.staleAfterMs } == true) {
            fastLog = null
            slowLog = null
            latencyMs = null
            clearUpgrade()
        }
        val value = ln(kbps)
        // Immediate downward response prevents a long historical average hiding a bandwidth collapse.
        fastLog = if (fastLog == null || value < fastLog!!) value else blend(fastLog!!, value, bodyMs, config.fastHalfLifeMs)
        slowLog = slowLog?.let { blend(it, value, bodyMs, config.slowHalfLifeMs) } ?: value
        if (latency != null) latencyMs = latencyMs?.let { it * 0.8 + latency * 0.2 } ?: latency.toDouble()
        lastAt = transfer.atMs
        lastEventAt = transfer.atMs
        if (count < Int.MAX_VALUE) count++
        if (transfer.outcome == TransferOutcome.SUCCESS) failures = 0
        true
    }

    fun onFailure(atMs: Long) { record(MediaTransfer(0, 0, atMs, outcome = TransferOutcome.FAILED)) }

    fun reset() = lock.withLock {
        fastLog = null
        slowLog = null
        lastAt = null
        count = 0
        failures = 0
        epoch++
        lastEventAt = null
        latencyMs = null
        clearUpgrade()
        status.value = null
    }

    fun estimate(nowMs: Long): BandwidthEstimate = lock.withLock { estimateLocked(nowMs) }

    /** Advisory budget for players (such as AVPlayer) which do not expose an exact track selector. */
    fun videoBudget(state: PlaybackState): Double = lock.withLock {
        val estimate = estimateLocked(state.nowMs)
        val value = budget(state, estimate)
        val reason = when {
            state.isRebuffering || state.bufferedMs < config.emergencyBufferMs -> DecisionReason.LOW_BUFFER
            estimate.consecutiveFailures > 0 -> DecisionReason.FAILURE
            estimate.freshness == EstimateFreshness.STALE -> DecisionReason.STALE
            estimate.freshness == EstimateFreshness.UNKNOWN -> DecisionReason.STARTUP
            else -> DecisionReason.HOLD
        }
        status.value = StreamingAssessment(state.nowMs, state.bufferedMs, value, reason, estimate)
        value
    }

    fun select(variants: List<VideoVariant>, state: PlaybackState): StreamingDecision = lock.withLock {
        require(variants.isNotEmpty() && variants.map { it.id }.distinct().size == variants.size)
        val eligible = variants.filter {
            (state.maxWidth == null || it.width <= state.maxWidth) &&
                (state.maxHeight == null || it.height <= state.maxHeight)
        }.sortedBy { it.bitrateKbps }
        require(eligible.isNotEmpty()) { "No decoder/viewport-compatible variants" }
        val estimate = estimateLocked(state.nowMs)
        val budget = budget(state, estimate)
        val lowest = eligible.first()
        var target = eligible.lastOrNull { it.bitrateKbps <= budget } ?: lowest
        val current = eligible.find { it.id == state.currentVariantId }
        if (current != null && target.bitrateKbps > current.bitrateKbps) {
            target = eligible.lastOrNull { it.bitrateKbps * config.upgradeHeadroom <= budget }
                ?.takeIf { it.bitrateKbps > current.bitrateKbps } ?: current
        }
        var chosen = target
        var reason = when {
            estimate.consecutiveFailures > 0 -> DecisionReason.FAILURE
            estimate.freshness == EstimateFreshness.STALE -> DecisionReason.STALE
            current == null -> DecisionReason.STARTUP
            else -> DecisionReason.HOLD
        }
        val emergency = state.isRebuffering || state.bufferedMs < config.emergencyBufferMs
        if (current != null) {
            when {
                emergency -> {
                    // Never upgrade with an empty buffer; force a lower rung if recovery is needed.
                    chosen = if (target.bitrateKbps < current.bitrateKbps) target else
                        eligible.lastOrNull { it.bitrateKbps < current.bitrateKbps } ?: current
                    reason = DecisionReason.LOW_BUFFER
                    clearUpgrade()
                }
                estimate.freshness == EstimateFreshness.STALE && failures == 0 && state.bufferedMs >= config.upgradeBufferMs -> {
                    // Prefetching may be idle with a full buffer. Expiry forbids upgrades, not safe buffered playback.
                    chosen = current
                    clearUpgrade()
                }
                target.bitrateKbps < current.bitrateKbps -> {
                    if (reason == DecisionReason.HOLD) reason = DecisionReason.BANDWIDTH_DROP
                    clearUpgrade()
                }
                target.bitrateKbps > current.bitrateKbps -> {
                    val requiredBuffer = state.liveAvailableMs?.let {
                        min(config.upgradeBufferMs, (it * 0.75).toLong()).coerceAtLeast(config.emergencyBufferMs + 1)
                    } ?: config.upgradeBufferMs
                    val canUpgrade = estimate.freshness == EstimateFreshness.FRESH && failures == 0 &&
                        state.bufferedMs >= requiredBuffer && target.bitrateKbps * config.upgradeHeadroom <= budget
                    if (!canUpgrade) {
                        clearUpgrade()
                        chosen = current
                    } else {
                        if (pendingUpgrade != target.id || state.nowMs < pendingSince) {
                            pendingUpgrade = target.id
                            pendingSince = state.nowMs
                        }
                        if (state.nowMs - pendingSince >= config.upgradeHoldMs) {
                            reason = DecisionReason.UPGRADE
                            clearUpgrade()
                        } else chosen = current
                    }
                }
                else -> clearUpgrade()
            }
        } else clearUpgrade()
        val decision = StreamingDecision(chosen, reason, budget, estimate)
        status.value = StreamingAssessment(state.nowMs, state.bufferedMs, budget, reason, estimate, chosen)
        decision
    }

    private fun budget(state: PlaybackState, estimate: BandwidthEstimate): Double {
        if (estimate.freshness != EstimateFreshness.FRESH || estimate.estimatedKbps == null)
            return config.startupVideoKbps * 0.5.pow(estimate.consecutiveFailures)
        val timeBudget = state.segmentDurationMs / state.playbackSpeed
        val latencyFraction = (1 - (estimate.timeToFirstByteMs ?: 0.0) / timeBudget).coerceIn(0.05, 1.0)
        val penalty = 0.5.pow(estimate.consecutiveFailures)
        return (estimate.estimatedKbps * config.bandwidthFraction * latencyFraction * penalty /
            state.playbackSpeed - state.audioKbps).coerceAtLeast(0.0)
    }

    private fun estimateLocked(nowMs: Long): BandwidthEstimate {
        require(nowMs >= 0)
        val last = lastAt
        val freshness = when {
            last == null -> EstimateFreshness.UNKNOWN
            nowMs < last || nowMs - last > config.staleAfterMs -> EstimateFreshness.STALE
            else -> EstimateFreshness.FRESH
        }
        return BandwidthEstimate(
            if (freshness == EstimateFreshness.FRESH) min(exp(fastLog!!), exp(slowLog!!)) else null,
            freshness, last, count, failures, latencyMs,
        )
    }

    private fun clearUpgrade() { pendingUpgrade = null; pendingSince = 0 }
    private fun blend(old: Double, next: Double, durationMs: Long, halfLifeMs: Long): Double {
        val alpha = 1 - exp(-ln(2.0) * durationMs.coerceAtMost(10_000) / halfLifeMs)
        return old + alpha * (next - old)
    }
}
