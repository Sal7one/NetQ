package com.sal7one.netq.observer

internal actual class ObserverLock {
    private val lock = Any()
    actual fun <T> withLock(action: () -> T): T = synchronized(lock, action)
}
