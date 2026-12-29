package com.yourorg.netq

/** C API policy exposed without JNI reflection. Defaults preserve the original Kotlin constructor. */
data class NativeMonitorConfig(
    val poorMaxKbps: Int = 150,
    val moderateMaxKbps: Int = 550,
    val goodMaxKbps: Int = 2000,
    val minBytesPerSample: Long = 8000,
    val minDurationMillis: Long = 50,
    val maxDurationMillis: Long = 30_000,
    val minKbps: Double = 10.0,
    val decayConstant: Double = 0.05,
    val hysteresisPercent: Double = 20.0,
    val samplesToConfirmChange: Int = 5,
) {
    init {
        require(poorMaxKbps > 0 && poorMaxKbps < moderateMaxKbps && moderateMaxKbps < goodMaxKbps)
        require(minBytesPerSample >= 0 && minDurationMillis > 0 && maxDurationMillis >= minDurationMillis)
        require(minKbps.isFinite() && minKbps >= 0)
        require(decayConstant.isFinite() && decayConstant > 0 && decayConstant < 1)
        require(hysteresisPercent.isFinite() && hysteresisPercent >= 0 && hysteresisPercent < 99)
        require(samplesToConfirmChange >= 1)
    }
}
