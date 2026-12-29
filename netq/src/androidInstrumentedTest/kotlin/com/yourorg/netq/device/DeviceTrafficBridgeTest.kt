package com.yourorg.netq.device

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sal7one.netq.observer.NetworkConnectivity
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkTransport
import com.sal7one.netq.observer.currentNetworkRoute
import com.sal7one.netq.observer.observeRoutes
import com.yourorg.netq.nativeQualityObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real framework/JNI smoke tests. No probes, downloads, or accuracy benchmark. */
@RunWith(AndroidJUnit4::class)
class DeviceTrafficBridgeTest {
    @Test fun snapshotAndManagedObserverReportTheRouteWithoutARequest() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val observer = nativeQualityObserver().observeRoutes(context)
        observer.use {
            val expected = currentNetworkRoute(context)
            assertEquals(expected.connectivity, observer.currentConnectivity())
            assertEquals(expected.transport, observer.current().transport)
            assertEquals(NetworkQuality.UNKNOWN, observer.currentQuality())
            assertEquals(0, observer.current().sampleCount)
            assertNull(observer.current().estimatedKbps)
        }
        assertEquals(NetworkConnectivity.UNKNOWN, observer.currentConnectivity())
    }

    @Test fun jniReadsWholeDeviceAndOwnUidAndExcludesPreviousSessions() {
        listOf(-1, Process.myUid()).forEach { uid ->
            NativeTrafficCounters(uid, 30_000).use { counters ->
                val raw = if (uid < 0) TrafficStats.getTotalRxBytes() else TrafficStats.getUidRxBytes(uid)
                val first = counters.read()
                if (raw == TrafficStats.UNSUPPORTED.toLong()) {
                    assertEquals(DeviceTrafficStatus.UNSUPPORTED, first.status)
                } else {
                    assertEquals(DeviceTrafficStatus.BASELINE, first.status)
                    SystemClock.sleep(100)
                    val next = counters.read()
                    assertTrue(next.status in listOf(DeviceTrafficStatus.ACTIVE, DeviceTrafficStatus.IDLE))
                    assertTrue(next.durationMillis >= 100)
                    assertTrue(next.receivedBytes >= 0 && next.sentBytes >= 0)
                    counters.reset()
                    assertEquals(DeviceTrafficStatus.BASELINE, counters.read().status)
                }
            }
        }
    }

    @Test fun watcherRunsAgainstAndroidAndClosesWithoutFurtherUpdates() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val watcher = AndroidDeviceNetworkWatcher(context, DeviceWatcherConfig(pollIntervalMillis = 250))
        try {
            assertEquals(DeviceTrafficStatus.STOPPED, watcher.current().status)
            assertTrue(watcher.start())
            assertTrue(watcher.start())
            SystemClock.sleep(1250)
            val report = watcher.current()
            assertTrue(report.status in listOf(DeviceTrafficStatus.ACTIVE, DeviceTrafficStatus.IDLE,
                DeviceTrafficStatus.BASELINE, DeviceTrafficStatus.UNSUPPORTED))
            if (report.assessment.connectivity == NetworkConnectivity.OFFLINE) {
                assertEquals(DeviceTrafficStatus.BASELINE, report.status)
                assertEquals(NetworkTransport.UNKNOWN, report.assessment.transport)
                assertNull(report.sampledAtElapsedRealtimeMillis)
                assertNull(report.observedDownloadKbps)
                assertNull(report.observedUploadKbps)
            } else {
                assertTrue(report.sampledAtElapsedRealtimeMillis != null)
            }
            watcher.stop()
            assertEquals(DeviceTrafficStatus.STOPPED, watcher.current().status)
            assertTrue(watcher.start())
        } finally { watcher.close() }
        SystemClock.sleep(300)
        assertEquals(DeviceTrafficStatus.CLOSED, watcher.current().status)
        assertFalse(watcher.start())
    }
}
