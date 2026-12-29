package com.yourorg.netq.device

internal data class CounterWindow(
    val status: DeviceTrafficStatus,
    val atMillis: Long,
    val durationMillis: Long = 0,
    val receivedBytes: Long = 0,
    val sentBytes: Long = 0,
)

internal interface TrafficCounters : AutoCloseable {
    fun read(): CounterWindow
    fun reset()
}

/** Owns its pointer and reusable JNI buffer, independently of the watcher's lifecycle lock. */
internal class NativeTrafficCounters(private val uid: Int, maxGapMillis: Long) : TrafficCounters {
    private var handle: Long
    init {
        require(uid >= -1) { "Invalid traffic scope" }
        require(maxGapMillis > 0) { "Invalid traffic sampling gap" }
        System.loadLibrary("netq_jni")
        handle = nativeCreate(maxGapMillis)
        check(handle != 0L) { "Cannot create traffic sampler" }
    }

    @Synchronized
    override fun read(): CounterWindow {
        check(handle != 0L) { "Traffic sampler is closed" }
        // Snapshot the reusable array before another read or close can run.
        val values = checkNotNull(nativeRead(handle, uid)) { "Missing native traffic report" }
        check(values.size == 5) { "Invalid native traffic report" }
        return CounterWindow(when (values[0]) {
            0L -> DeviceTrafficStatus.BASELINE
            1L -> DeviceTrafficStatus.ACTIVE
            2L -> DeviceTrafficStatus.IDLE
            3L -> DeviceTrafficStatus.COUNTER_RESET
            4L -> DeviceTrafficStatus.UNSUPPORTED
            5L -> DeviceTrafficStatus.CLOCK_RESET
            6L -> DeviceTrafficStatus.SAMPLING_GAP
            7L -> DeviceTrafficStatus.WAITING
            else -> error("Unknown native counter status")
        }, values[1], values[2], values[3], values[4])
    }

    @Synchronized
    override fun reset() { if (handle != 0L) nativeReset(handle) }

    @Synchronized
    override fun close() {
        val previous = handle
        handle = 0L
        if (previous != 0L) nativeDestroy(previous)
    }

    private external fun nativeCreate(maxGapMillis: Long): Long
    private external fun nativeRead(handle: Long, uid: Int): LongArray?
    private external fun nativeReset(handle: Long)
    private external fun nativeDestroy(handle: Long)
}
