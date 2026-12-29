package com.yourorg.netq

internal expect fun platformCurrentTimeMillis(): Long

internal fun emptyReport(atMillis: Long): QualityReport =
  QualityReport(ConnectionQuality.UNKNOWN, null, 0.0, 0.0, 0, atMillis)
