package com.yourorg.netq.nonnative

internal actual class NetqLock actual constructor() {
  private val lock = Any()

  actual fun <T> withLock(block: () -> T): T = synchronized(lock) {
    block()
  }
}
