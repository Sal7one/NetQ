package com.sal7one.netq.ktor

import com.sal7one.netq.observer.BackendReport
import com.sal7one.netq.observer.NetworkQuality
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.ObservationResult
import com.sal7one.netq.observer.ObserverConfig
import com.sal7one.netq.observer.QualityBackend
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NetqHttpClientEngineTest {
    private class Backend : QualityBackend {
        var bytes = 0L
        var samples = 0
        override fun accepts(bytes: Long, durationMillis: Long) = bytes > 0 && durationMillis > 0
        override fun record(bytes: Long, durationMillis: Long, atMillis: Long): Boolean {
            if (bytes <= 0 || durationMillis <= 0) return false
            this.bytes += bytes
            samples++
            return true
        }
        override fun current() = BackendReport(NetworkQuality.GOOD, 1000.0, samples)
        override fun reset(atMillis: Long) { bytes = 0; samples = 0 }
        override fun close() {}
    }

    @Test fun preservesResponseAndHeadersAndCountsRealBytesNotContentLength() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine {
                    addHandler { request ->
                        assertEquals("Bearer test-only", request.headers[HttpHeaders.Authorization])
                        delay(20)
                        respond("x".repeat(12_500), headers = headersOf(HttpHeaders.ContentLength, "25000"))
                    }
                }
            }
            try {
                assertEquals(12_500, client.get("https://example.test/data") {
                    header(HttpHeaders.Authorization, "Bearer test-only")
                }.bodyAsText().length)
                assertEquals(12_500L, backend.bytes)
                assertEquals(1, backend.samples)
            } finally { client.close() }
        }
    }

    @Test fun cacheReplayDoesNotBecomeAnotherNetworkSample() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            var requests = 0
            val client = HttpClient(MockEngine.observedBy(observer)) {
                install(HttpCache)
                engine { addHandler {
                    requests++
                    delay(20)
                    respond("x".repeat(12_500), headers = headersOf(HttpHeaders.CacheControl, "max-age=3600"))
                } }
            }
            try {
                repeat(2) { assertEquals(12_500, client.get("https://example.test/cache").bodyAsText().length) }
                assertEquals(1, requests)
                assertEquals(12_500L, backend.bytes)
                assertEquals(1, backend.samples)
            } finally { client.close() }
        }
    }

    @Test fun httpErrorsAreVisibleButAreNotThroughputSamples() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer)) {
                expectSuccess = false
                engine { addHandler { respond("unauthorized", HttpStatusCode.Unauthorized) } }
            }
            try {
                assertEquals("unauthorized", client.get("https://example.test/error").bodyAsText())
                assertEquals(0, backend.samples)
                assertEquals(ObservationResult.FAILED, observer.current().lastTransferResult)
            } finally { client.close() }
        }
    }

    @Test fun optOutAndHeadBypassEvenTheObserverProvider() = runBlocking {
        var lookups = 0
        val client = HttpClient(MockEngine.observedBy({ lookups++; null })) {
            engine { addHandler { respond("") } }
        }
        try {
            client.get("https://example.test/optout") { excludeFromNetq() }
            client.head("https://example.test/headers")
            assertEquals(0, lookups)
        } finally { client.close() }
    }

    @Test fun oldRouteCompletionsAreNotRecorded() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine { addHandler {
                    delay(20)
                    observer.routeChanged()
                    respond("x".repeat(12_500))
                } }
            }
            try {
                client.get("https://example.test/old-route").bodyAsText()
                assertEquals(0, backend.samples)
            } finally { client.close() }
        }
    }

    @Test fun bodyFailureIsPreservedAndDoesNotRefreshEvidence() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val body = ByteChannel(autoFlush = true)
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine { addHandler { respond(body) } }
            }
            try {
                val error = assertFailsWith<IllegalStateException> {
                    client.prepareGet("https://example.test/failure").execute { response ->
                        body.close(IllegalStateException("broken body"))
                        response.bodyAsText()
                    }
                }
                assertEquals("broken body", error.message)
                assertEquals(ObservationResult.FAILED, observer.current().lastTransferResult)
                assertEquals(1, observer.current().consecutiveFailures)
                assertEquals(0, backend.samples)
            } finally { client.close() }
        }
    }

    @Test fun observationErrorsCannotBreakResponsesOrReplaceTransportErrors() = runBlocking {
        val broken = object : QualityBackend by Backend() {
            override fun current(): BackendReport = error("backend unavailable")
        }
        NetworkQualityObserver(broken, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine {
                    addHandler { respond("payload") }
                    addHandler { throw IllegalArgumentException("transport error") }
                }
            }
            try {
                assertEquals("payload", client.get("https://example.test/success").bodyAsText())
                val failure = assertFailsWith<IllegalArgumentException> { client.get("https://example.test/error") }
                assertEquals("transport error", failure.message)
            } finally { client.close() }
        }
    }

    @Test fun cancellingWhileWaitingForMoreBytesClosesTheTransport() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val body = ByteChannel(autoFlush = true)
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine { addHandler { respond(body) } }
            }
            try {
                withTimeout(5000) {
                    client.prepareGet("https://example.test/stream").execute { response ->
                        val stream = response.bodyAsChannel()
                        body.writeFully(byteArrayOf(42))
                        assertEquals(42.toByte(), stream.readByte())
                        stream.cancel()
                    }
                }
                assertTrue(body.isClosedForRead)
                assertEquals(ObservationResult.CANCELLED, observer.current().lastTransferResult)
                assertEquals(0, observer.current().consecutiveFailures)
                assertEquals(0, backend.samples)
            } finally { client.close() }
        }
    }

    @Test fun cancellingDoesNotDrainABackpressuredBody() = runBlocking {
        val body = ByteReadChannel(ByteArray(256 * 1024))
        NetworkQualityObserver(Backend(), ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer, windowMillis = Long.MAX_VALUE)) {
                engine { addHandler { respond(body) } }
            }
            try {
                withTimeout(5000) {
                    client.prepareGet("https://example.test/large").execute { response ->
                        val stream = response.bodyAsChannel()
                        try {
                            stream.readByte()
                            assertTrue(body.availableForRead > 0)
                        } finally { stream.cancel() }
                    }
                }
                assertEquals(ObservationResult.CANCELLED, observer.current().lastTransferResult)
                assertEquals(0, observer.current().sampleCount)
            } finally { client.close() }
        }
    }

    @Test fun cancellationIsPreservedInsteadOfReportedAsOffline() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer)) {
                engine { addHandler { throw CancellationException("cancelled by test") } }
            }
            try {
                assertFailsWith<CancellationException> { client.get("https://example.test/cancel") }
                assertEquals(0, backend.samples)
                assertEquals(ObservationResult.CANCELLED, observer.current().lastTransferResult)
                assertEquals(0, observer.current().consecutiveFailures)
            } finally { client.close() }
        }
    }

    @Test fun progressWindowsAndFinalRemainderNeverCountTheTotalAgain() = runBlocking {
        val backend = Backend()
        NetworkQualityObserver(backend, ObserverConfig(refreshIntervalMillis = 0)).use { observer ->
            val client = HttpClient(MockEngine.observedBy(observer, windowMillis = 30)) {
                engine { addHandler {
                    delay(20)
                    val body = writer(autoFlush = true) {
                        repeat(4) {
                            channel.writeFully(ByteArray(6250) { 'x'.code.toByte() })
                            delay(40)
                        }
                    }
                    respond(body.channel)
                } }
            }
            try {
                assertEquals(25_000, client.get("https://example.test/progress").bodyAsText().length)
                assertEquals(25_000L, backend.bytes)
                kotlin.test.assertTrue(backend.samples >= 2)
                // Scheduling can leave a nonempty final window; either result is valid, never extra bytes.
                kotlin.test.assertTrue(observer.current().lastTransferResult in
                    listOf(ObservationResult.ACCEPTED, ObservationResult.COMPLETED))
            } finally { client.close() }
        }
    }
}
