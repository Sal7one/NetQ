package com.sal7one.testingnetworkstuff

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform
expect fun nowMillis(): Long
