package com.yourorg.netq.nonnative

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

private const val RECENT_WINDOW_SIZE = 20
private const val MIN_STABILITY_SAMPLES = 4
private const val MIN_SAMPLES_FOR_CLASSIFICATION = 3
private const val MAX_ALLOWED_CLOCK_ROLLBACK_MS = 30_000L

class PureKotlinNetworkQualityMonitor(
  val config: NetqConfig = NetqConfig.defaults(),
  private val nowMillisProvider: () -> Long = ::platformCurrentTimeMillis,
) : NetworkQualityMonitor {
  init {
    validateConfig(config)
  }

  private val lock = NetqLock()

  private val ema = LogEma(config.estimator.decayConstant)
  private val hysteresis = Hysteresis(config.hysteresis.hysteresisPercent)
  private val classifier = Classifier(
    thresholds = config.thresholds,
    hysteresis = hysteresis,
    samplesToConfirm = config.classifier.samplesToConfirmChange,
  )

  private val recent = DoubleArray(RECENT_WINDOW_SIZE)
  private var recentHead = 0
  private var recentCount = 0
  private var linkHintKbps = 0
  private var linkHintAtMs = 0L
  private var lastObservedAtMs: Long? = null
  private var closed = false

  private val state = MutableStateFlow(emptyReport(nowMillisProvider()))

  override fun record(sample: ThroughputSample): Boolean = lock.withLock {
    if (closed) return@withLock false
    if (sample.atMillis < 0L) return@withLock false
    if (!acceptSample(config.sampling, sample)) return@withLock false

    val kbps = sampleToKbps(sample.bytes, sample.durationMillis)
    if (!kbps.isFinite() || kbps <= 0.0 || kbps < config.sampling.minKbps) return@withLock false
    val at = observeTime(sample.atMillis)
    pushRecent(ema.addSample(kbps))
    refreshReport(at, classifySample = true)
    true
  }

  override fun hint(hint: NetworkHint) = lock.withLock {
    if (closed) return@withLock
    when (hint) {
      is NetworkHint.LinkDownstreamKbps -> {
        if (hint.atMillis < 0L) return@withLock
        val at = observeTime(hint.atMillis)
        linkHintKbps = hint.kbps.coerceAtLeast(0)
        linkHintAtMs = hint.atMillis
        refreshReport(at)
      }

      is NetworkHint.DefaultRouteChanged -> {
        val at = if (hint.atMillis >= 0L) hint.atMillis else nowMillisProvider()
        resetLocked(nowMs = at)
      }
    }
  }

  override fun current(): QualityReport = state.value

  override fun updates(): Flow<QualityReport> = state.asStateFlow()

  override fun reset(reason: String?) = lock.withLock {
    if (closed) return@withLock
    resetLocked(nowMillisProvider())
  }

  override fun close() = lock.withLock {
    if (closed) return@withLock
    closed = true
    resetLocked(nowMillisProvider())
  }

  private fun resetLocked(nowMs: Long) {
    clearHistory()
    lastObservedAtMs = nowMs
    state.value = emptyReport(nowMs)
  }

  private fun clearHistory() {
    ema.reset()
    classifier.reset()
    recentHead = 0
    recentCount = 0
    linkHintKbps = 0
    linkHintAtMs = 0L
  }

  private fun observeTime(atMillis: Long): Long {
    val last = lastObservedAtMs
    if (last != null && atMillis < last) {
      if (last - atMillis <= MAX_ALLOWED_CLOCK_ROLLBACK_MS) return last
      // Publish only the completed event: a collector can close us synchronously.
      clearHistory()
    }
    lastObservedAtMs = atMillis
    return atMillis
  }

  private fun pushRecent(value: Double) {
    recent[recentHead] = value
    recentHead = (recentHead + 1) % RECENT_WINDOW_SIZE
    if (recentCount < RECENT_WINDOW_SIZE) recentCount++
  }

  private fun stability(): Double {
    if (recentCount < MIN_STABILITY_SAMPLES) return 0.0

    val start = ((recentHead - recentCount) % RECENT_WINDOW_SIZE + RECENT_WINDOW_SIZE) % RECENT_WINDOW_SIZE

    var sum = 0.0
    repeat(recentCount) { i ->
      val idx = (start + i) % RECENT_WINDOW_SIZE
      sum += recent[idx]
    }
    val mean = (sum / recentCount).coerceAtLeast(1e-6)

    var varSum = 0.0
    repeat(recentCount) { i ->
      val idx = (start + i) % RECENT_WINDOW_SIZE
      val delta = recent[idx] - mean
      varSum += delta * delta
    }
    val stdDev = sqrt(varSum / recentCount)
    val cv = (stdDev / mean).coerceAtMost(5.0)
    return (1.0 - cv).coerceIn(0.0, 1.0)
  }

  private fun confidence(sampleCount: Int, stability: Double, nowMs: Long): Double {
    if (sampleCount <= 0) return 0.0
    val nFactor = (sampleCount.toDouble() / 20.0).coerceAtMost(1.0)
    var score = 0.65 * nFactor + 0.35 * stability
    if (linkHintKbps > 0 && nowMs >= linkHintAtMs && nowMs - linkHintAtMs <= 15_000) {
      score += 0.05
    }
    return score.coerceIn(0.0, 1.0)
  }

  private fun refreshReport(nowMs: Long, classifySample: Boolean = false) {
    val estimate = ema.current()
    val sampleCount = ema.samplesSeen()
    val stability = stability()
    val quality = if (classifySample) classifier.classify(
      estimateKbps = estimate,
      minSamplesMet = sampleCount >= MIN_SAMPLES_FOR_CLASSIFICATION,
    ) else classifier.currentQuality()
    state.value = QualityReport(
      quality = quality,
      estimatedKbps = estimate,
      confidence = confidence(sampleCount, stability, nowMs),
      stability = stability,
      sampleCount = sampleCount,
      lastUpdatedAtMillis = nowMs,
    )
  }
}

private fun validateConfig(config: NetqConfig) {
  val t = config.thresholds
  require(t.poorMaxKbps > 0 && t.poorMaxKbps < t.moderateMaxKbps && t.moderateMaxKbps < t.goodMaxKbps) {
    "invalid thresholds: require 0 < poor < moderate < good"
  }
  val s = config.sampling
  require(s.minBytesPerSample >= 0 && s.minDurationMs > 0 && s.maxDurationMs > 0 && s.minDurationMs <= s.maxDurationMs) {
    "invalid sampling config"
  }
  require(s.minKbps.isFinite() && s.minKbps >= 0.0) {
    "invalid minKbps: require finite and >= 0"
  }
  require(config.estimator.decayConstant > 0.0 && config.estimator.decayConstant < 1.0) {
    "invalid decayConstant: require (0,1)"
  }
  require(config.hysteresis.hysteresisPercent >= 0.0 && config.hysteresis.hysteresisPercent < 99.0) {
    "invalid hysteresisPercent: require [0,99)"
  }
  require(config.classifier.samplesToConfirmChange >= 1) {
    "invalid samplesToConfirmChange: require >= 1"
  }
}

private fun acceptSample(config: NetqSamplingConfig, sample: ThroughputSample): Boolean {
  if (sample.bytes <= 0) return false
  if (sample.bytes < config.minBytesPerSample) return false
  if (sample.durationMillis < config.minDurationMs) return false
  if (sample.durationMillis > config.maxDurationMs) return false
  return true
}

private fun sampleToKbps(bytes: Long, durationMs: Long): Double {
  return (bytes.toDouble() * 8.0) / durationMs.toDouble()
}

private fun emptyReport(nowMs: Long): QualityReport {
  return QualityReport(
    quality = ConnectionQuality.UNKNOWN,
    estimatedKbps = null,
    confidence = 0.0,
    stability = 0.0,
    sampleCount = 0,
    lastUpdatedAtMillis = nowMs,
  )
}

private class LogEma(private val decayConstant: Double) {
  private val cutover = maxOf(1, ceil(1.0 / decayConstant).toInt())
  private var count = 0
  private var logAvg = 0.0
  private var estimate = 0.0

  fun addSample(sampleKbps: Double): Double {
    // Preserve exact constant rates at band boundaries instead of rounding through exp(ln(x)).
    if (count == 0) {
      logAvg = ln(sampleKbps)
      estimate = sampleKbps
    } else if (sampleKbps != estimate) {
      val alpha = if (count < cutover) 1.0 / (count + 1.0) else decayConstant
      logAvg = (1.0 - alpha) * logAvg + alpha * ln(sampleKbps)
      estimate = exp(logAvg)
    }

    if (count < Int.MAX_VALUE) count++
    return estimate
  }

  fun current(): Double? = if (count > 0) estimate else null

  fun samplesSeen(): Int = count

  fun reset() {
    count = 0
    logAvg = 0.0
    estimate = 0.0
  }
}

private class Hysteresis(hysteresisPercent: Double) {
  init {
    require(hysteresisPercent >= 0.0 && hysteresisPercent < 99.0) {
      "hysteresisPercent must be in [0,99)"
    }
  }

  private val topMultiplier = 100.0 / (100.0 - hysteresisPercent)
  private val bottomMultiplier = (100.0 - hysteresisPercent) / 100.0

  fun allowsUpgrade(estimateKbps: Double, boundaryKbps: Double): Boolean {
    return estimateKbps >= boundaryKbps * topMultiplier
  }

  fun allowsDowngrade(estimateKbps: Double, boundaryKbps: Double): Boolean {
    return estimateKbps <= boundaryKbps * bottomMultiplier
  }
}

private class Classifier(
  private val thresholds: NetqThresholds,
  private val hysteresis: Hysteresis,
  private val samplesToConfirm: Int,
) {
  private var current = ConnectionQuality.UNKNOWN
  private var pending = ConnectionQuality.UNKNOWN
  private var pendingCount = 0

  fun classify(estimateKbps: Double?, minSamplesMet: Boolean): ConnectionQuality {
    if (estimateKbps == null || !minSamplesMet) return ConnectionQuality.UNKNOWN

    val target = bucketFor(estimateKbps)

    if (current == ConnectionQuality.UNKNOWN) {
      current = target
      pending = ConnectionQuality.UNKNOWN
      pendingCount = 0
      return current
    }

    if (!hysteresisAllows(current, target, estimateKbps)) {
      pending = ConnectionQuality.UNKNOWN
      pendingCount = 0
      return current
    }

    if (target == current) {
      pending = ConnectionQuality.UNKNOWN
      pendingCount = 0
      return current
    }

    if (pending != target) {
      pending = target
      pendingCount = 1
    } else if (pendingCount < Int.MAX_VALUE) {
      pendingCount++
    }

    if (pendingCount >= samplesToConfirm) {
      current = target
      pending = ConnectionQuality.UNKNOWN
      pendingCount = 0
    }
    return current
  }

  fun reset() {
    current = ConnectionQuality.UNKNOWN
    pending = ConnectionQuality.UNKNOWN
    pendingCount = 0
  }

  fun currentQuality(): ConnectionQuality = current

  private fun bucketFor(kbps: Double): ConnectionQuality {
    if (kbps < thresholds.poorMaxKbps) return ConnectionQuality.POOR
    if (kbps < thresholds.moderateMaxKbps) return ConnectionQuality.MODERATE
    if (kbps < thresholds.goodMaxKbps) return ConnectionQuality.GOOD
    return ConnectionQuality.EXCELLENT
  }

  private fun hysteresisAllows(
    currentQuality: ConnectionQuality,
    targetQuality: ConnectionQuality,
    estimateKbps: Double,
  ): Boolean {
    if (currentQuality == targetQuality) return true

    val upgrading = rank(targetQuality) > rank(currentQuality)
    val boundary = boundaryFor(targetQuality, upgrading)
    if (boundary < 0.0) return true

    return if (upgrading) {
      hysteresis.allowsUpgrade(estimateKbps, boundary)
    } else {
      hysteresis.allowsDowngrade(estimateKbps, boundary)
    }
  }

  private fun boundaryFor(target: ConnectionQuality, upgrading: Boolean): Double =
    when (if (upgrading) rank(target) - 1 else rank(target)) {
      1 -> thresholds.poorMaxKbps.toDouble()
      2 -> thresholds.moderateMaxKbps.toDouble()
      3 -> thresholds.goodMaxKbps.toDouble()
      else -> -1.0
    }

  private fun rank(q: ConnectionQuality): Int {
    return when (q) {
      ConnectionQuality.UNKNOWN -> 0
      ConnectionQuality.POOR -> 1
      ConnectionQuality.MODERATE -> 2
      ConnectionQuality.GOOD -> 3
      ConnectionQuality.EXCELLENT -> 4
    }
  }
}
