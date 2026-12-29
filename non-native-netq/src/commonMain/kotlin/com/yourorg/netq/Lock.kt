package com.yourorg.netq.nonnative

internal expect class NetqLock() {
  fun <T> withLock(block: () -> T): T
}
