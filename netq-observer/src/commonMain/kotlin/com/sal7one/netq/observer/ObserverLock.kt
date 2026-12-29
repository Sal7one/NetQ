package com.sal7one.netq.observer

internal expect class ObserverLock() {
    fun <T> withLock(action: () -> T): T
}
