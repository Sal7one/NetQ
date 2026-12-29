package com.sal7one.testingnetworkstuff

import android.os.Build

class AndroidPlatform : Platform {
    override val name: String = "Android ${Build.VERSION.SDK_INT}"
}

actual fun getPlatform(): Platform = AndroidPlatform()
actual fun nowMillis(): Long = System.currentTimeMillis()
