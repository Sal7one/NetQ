package com.sal7one.testingnetworkstuff

import androidx.compose.runtime.Composable

// Android's TrafficStats has no corresponding whole-device API in this SDK on iOS.
@Composable
internal actual fun DeviceTrafficPanel() = Unit

internal actual val supportsDeviceTraffic = false
