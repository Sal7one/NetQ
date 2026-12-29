package com.yourorg.netq.device

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test

class JniTrafficConcurrencyTest {
    @Test fun readsResetsAndCloseCanRunOnDifferentThreads() {
        val pool = Executors.newFixedThreadPool(3)
        try {
            repeat(10) {
                NativeTrafficCounters(-1, 30_000).use { counters ->
                    val firstRead = CountDownLatch(1)
                    val reader = pool.submit {
                        val first = counters.read()
                        firstRead.countDown()
                        assertTrue(first.status == DeviceTrafficStatus.BASELINE ||
                            first.status == DeviceTrafficStatus.UNSUPPORTED)
                        repeat(20) {
                            try {
                                counters.read()
                            } catch (closed: IllegalStateException) {
                                if (closed.message != "Traffic sampler is closed") throw closed
                                return@submit
                            }
                        }
                    }
                    val reset = pool.submit { firstRead.await(); repeat(20) { counters.reset() } }
                    val close = pool.submit { firstRead.await(); counters.close() }
                    listOf(reader, reset, close).forEach { it.get(10, TimeUnit.SECONDS) }
                    counters.reset()
                    assertTrue(runCatching { counters.read() }.exceptionOrNull() is IllegalStateException)
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
