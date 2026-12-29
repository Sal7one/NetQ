package com.yourorg.netq

import kotlin.test.Test
import kotlin.test.assertFailsWith

class NativeMonitorConfigTest {
    @Test fun rejectsInvalidAndNonFinitePolicies() {
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(poorMaxKbps = 0) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(moderateMaxKbps = 100) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(minDurationMillis = 0) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(maxDurationMillis = 1) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(minKbps = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(decayConstant = Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(hysteresisPercent = 99.0) }
        assertFailsWith<IllegalArgumentException> { NativeMonitorConfig(samplesToConfirmChange = 0) }
    }
}
