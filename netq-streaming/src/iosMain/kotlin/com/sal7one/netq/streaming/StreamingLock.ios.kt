package com.sal7one.netq.streaming

import platform.Foundation.NSRecursiveLock

internal actual class StreamingLock actual constructor() {
    private val lock = NSRecursiveLock()
    actual fun <T> withLock(action: () -> T): T {
        lock.lock()
        try { return action() } finally { lock.unlock() }
    }
}
