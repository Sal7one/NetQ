package com.yourorg.netq.nonnative

import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

internal actual fun platformCurrentTimeMillis(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()
