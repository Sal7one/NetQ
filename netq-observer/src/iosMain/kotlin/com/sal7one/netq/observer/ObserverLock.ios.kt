package com.sal7one.netq.observer

import platform.Foundation.NSRecursiveLock

internal actual class ObserverLock {
    private val lock = NSRecursiveLock()
    actual fun <T> withLock(action: () -> T): T {
        lock.lock()
        try { return action() } finally { lock.unlock() }
    }
}
