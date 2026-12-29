package com.sal7one.netq.streaming

internal actual class StreamingLock actual constructor() {
    private val lock = Any()
    actual fun <T> withLock(action: () -> T): T = synchronized(lock) { action() }
}
