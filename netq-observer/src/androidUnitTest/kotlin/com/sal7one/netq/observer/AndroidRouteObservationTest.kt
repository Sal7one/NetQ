package com.sal7one.netq.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AndroidRouteObservationTest {
    private val wifi = AndroidRoute(1, InternetValidation.VALIDATED, NetworkTransport.WIFI)
    private val mobile = AndroidRoute(2, InternetValidation.VALIDATED, NetworkTransport.CELLULAR)

    private class Fixture(var route: AndroidRoute = AndroidRoute()) : AutoCloseable {
        private val backend = object : QualityBackend {
            override fun accepts(bytes: Long, durationMillis: Long) = true
            override fun record(bytes: Long, durationMillis: Long, atMillis: Long) = true
            override fun current() = BackendReport(NetworkQuality.UNKNOWN, null, 0)
            override fun reset(atMillis: Long) = Unit
            override fun close() = Unit
        }
        var clockReads = 0L
        val observer = NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)) { ++clockReads }
        val tasks = ArrayDeque<Runnable>()
        var reads = 0
        var unregisters = 0
        lateinit var listener: AndroidRouteTracker
        var duringRead: () -> Unit = {}
        var duringUnregister: () -> Unit = {}

        fun start(sdk: Int = 36) = AndroidRouteTracker(observer, sdk, readRoute = {
            check(::listener.isInitialized)
            reads++
            route.also { duringRead() }
        }, executor = Executor { tasks.addLast(it) }) {
            listener = it
            AutoCloseable {
                unregisters++
                duringUnregister()
            }
        }

        override fun close() {
            if (::listener.isInitialized) listener.close()
            observer.close()
        }
    }

    @Test fun immediateSnapshotIsNotDowngradedOrRepublishedByStartupCallbacks() = Fixture(wifi).use { f ->
        val listener = f.start()
        assertEquals(NetworkConnectivity.VALIDATED, f.observer.current().connectivity)
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        val reads = f.clockReads
        listener.available(1)
        listener.capabilities(wifi)
        listener.blocked(1, false)
        assertEquals(reads, f.clockReads)
        assertEquals(1, f.reads)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun defaultEventsHandleValidationAndIgnoreLateCallbacksWithoutQueries() = Fixture().use { f ->
        val listener = f.start()
        assertEquals(AssessmentReason.NO_ROUTE, f.observer.current().reason)
        listener.available(1)
        assertEquals(NetworkConnectivity.CONNECTED, f.observer.current().connectivity)
        listener.capabilities(wifi.copy(validation = InternetValidation.NOT_VALIDATED))
        assertEquals(NetworkConnectivity.UNVALIDATED, f.observer.current().connectivity)
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        listener.capabilities(wifi.copy(validation = InternetValidation.CAPTIVE_PORTAL))
        assertEquals(NetworkConnectivity.CAPTIVE_PORTAL, f.observer.current().connectivity)
        listener.capabilities(wifi)
        val token = f.observer.beginTransfer()
        listener.capabilities(wifi.copy(validation = InternetValidation.SUSPENDED))
        assertEquals(NetworkConnectivity.SUSPENDED, f.observer.current().connectivity)
        assertEquals(ObservationResult.OLD_SESSION, f.observer.recordTransfer(token, 12_500, 1000))
        listener.available(2)
        listener.capabilities(mobile)
        listener.lost(1)
        listener.capabilities(wifi)
        listener.blocked(1, true)
        assertEquals(NetworkTransport.CELLULAR, f.observer.current().transport)
        listener.lost(2)
        listener.capabilities(mobile)
        assertEquals(NetworkConnectivity.OFFLINE, f.observer.current().connectivity)
        assertEquals(NetworkTransport.UNKNOWN, f.observer.current().transport)
        assertEquals(1, f.reads)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun blockedRouteKeepsOnlyTheLatestCapabilitiesUntilUnblocked() = Fixture(mobile).use { f ->
        val listener = f.start()
        listener.blocked(2, true)
        listener.capabilities(mobile.copy(validation = InternetValidation.NOT_VALIDATED))
        assertEquals(NetworkConnectivity.OFFLINE, f.observer.current().connectivity)
        listener.blocked(2, false)
        assertEquals(NetworkConnectivity.UNVALIDATED, f.observer.current().connectivity)
        listener.blocked(2, true)
        listener.available(1)
        listener.capabilities(wifi)
        assertEquals(NetworkConnectivity.VALIDATED, f.observer.current().connectivity)
    }

    @Test fun startupReadCannotOverwriteNewerCallback() = Fixture(wifi).use { f ->
        f.duringRead = {
            f.listener.available(2)
            f.listener.capabilities(mobile)
        }
        f.start()
        assertEquals(NetworkTransport.CELLULAR, f.observer.current().transport)
    }

    @Test fun nougatOnlyReadsMissingCapabilitiesAndDropsStaleResult() = Fixture().use { f ->
        val listener = f.start(24)
        f.route = wifi
        listener.available(1)
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        f.route = mobile
        listener.available(2)
        f.duringRead = { listener.capabilities(mobile.copy(validation = InternetValidation.NOT_VALIDATED)) }
        f.tasks.removeFirst().run()
        assertEquals(NetworkConnectivity.UNVALIDATED, f.observer.current().connectivity)
        listener.available(1)
        listener.capabilities(wifi)
        f.tasks.removeFirst().run()
        assertEquals(3, f.reads)
    }

    @Test fun marshmallowInvalidationsCoalesceAndRecheckTheActualDefault() = Fixture(wifi).use { f ->
        val listener = f.start(23)
        repeat(10) { listener.requestRefresh() }
        assertEquals(1, f.tasks.size)
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        f.route = AndroidRoute()
        f.duringRead = {
            f.route = mobile
            listener.requestRefresh()
        }
        listener.requestRefresh()
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        f.duringRead = {}
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.CELLULAR, f.observer.current().transport)
        assertEquals(4, f.reads)
    }

    @Test fun closeIsIdempotentAndRejectsQueuedAndLateWorkWithoutClosingObserver() = Fixture(wifi).use { f ->
        val listener = f.start(23)
        listener.requestRefresh()
        f.duringUnregister = { listener.lost(1) }
        listener.close()
        listener.close()
        f.tasks.removeFirst().run()
        listener.available(2)
        listener.capabilities(mobile)
        listener.blocked(1, true)
        listener.requestRefresh()
        assertEquals(1, f.unregisters)
        assertEquals(1, f.reads)
        assertTrue(f.tasks.isEmpty())
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
    }

    @Test fun failedLegacyRefreshDoesNotInventLossOrPreventRecovery() = Fixture(wifi).use { f ->
        val listener = f.start(23)
        f.duringRead = { throw IllegalStateException("binder") }
        listener.requestRefresh()
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.WIFI, f.observer.current().transport)
        f.duringRead = {}
        f.route = mobile
        listener.requestRefresh()
        f.tasks.removeFirst().run()
        assertEquals(NetworkTransport.CELLULAR, f.observer.current().transport)
    }

    @Test fun closeDoesNotWaitForALockedSynchronousCollector() = runBlocking {
        Fixture(wifi).use { f ->
            val listener = f.start()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val collector = launch(Dispatchers.Unconfined) {
                f.observer.assessments().first { it.routeAvailability == RouteAvailability.NO_DEFAULT_ROUTE }
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val publisher = thread { listener.lost(1) }
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val closer = thread { listener.close() }
                closer.join(2000)
                assertFalse(closer.isAlive, "close must not need the callback's lock")
                assertEquals(1, f.unregisters)
            } finally {
                release.countDown()
                publisher.join()
                collector.join()
            }
        }
    }

    @Test fun closeDuringRegistrationReleasesTheReturnedSubscriptionOnce() = Fixture().use { f ->
        val tracker = AndroidRouteTracker(f.observer, 36, { error("closed before snapshot") }) {
            it.close()
            AutoCloseable { f.unregisters++ }
        }
        tracker.close()
        assertEquals(1, f.unregisters)
        assertEquals(NetworkConnectivity.UNKNOWN, f.observer.current().connectivity)
    }

    @Test fun failedStartupUnregistersAndPreservesTheOriginalFailure() = Fixture().use { f ->
        f.duringRead = { throw SecurityException("read") }
        f.duringUnregister = { error("cleanup") }
        val failure = assertFailsWith<SecurityException> { f.start() }
        assertEquals("cleanup", failure.suppressed.single().message)
        f.listener.available(1)
        assertEquals(NetworkConnectivity.UNKNOWN, f.observer.current().connectivity)
        assertEquals(1, f.unregisters)
    }
}
