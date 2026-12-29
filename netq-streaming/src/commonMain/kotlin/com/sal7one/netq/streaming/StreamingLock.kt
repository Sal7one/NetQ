package com.sal7one.netq.streaming

internal expect class StreamingLock() { fun <T> withLock(action: () -> T): T }
