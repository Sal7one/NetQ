package com.sal7one.netq.ktor

import com.sal7one.netq.observer.AssessmentReason
import com.sal7one.netq.observer.NetworkQualityObserver
import com.sal7one.netq.observer.TransferOutcome
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpMethod
import io.ktor.util.AttributeKey
import io.ktor.util.InternalAPI
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlin.time.TimeSource

private val Excluded = AttributeKey<Boolean>("NetqExcluded")

/** Opt out of observing a particular request (for example a probe or non-capacity request). */
fun HttpRequestBuilder.excludeFromNetq() { attributes.put(Excluded, true) }

/** Wrap the transport, not the response/cache plugins. Cache replays never execute this engine. */
fun <T : HttpClientEngineConfig> HttpClientEngineFactory<T>.observedBy(
    observer: NetworkQualityObserver,
    windowMillis: Long = 1000,
): HttpClientEngineFactory<T> {
    return observedBy({ observer }, windowMillis)
}

/** A provider supports switching backends without replacing a host client's authentication/cache state. */
fun <T : HttpClientEngineConfig> HttpClientEngineFactory<T>.observedBy(
    observerProvider: () -> NetworkQualityObserver?,
    windowMillis: Long = 1000,
): HttpClientEngineFactory<T> {
    require(windowMillis > 0)
    val delegate = this
    return object : HttpClientEngineFactory<T> {
        override fun create(block: T.() -> Unit): HttpClientEngine =
            NetqHttpClientEngine(delegate.create(block), observerProvider, windowMillis)
    }
}

/** Bounded streaming relay. Does not alter URLs, headers, authentication, decoding, or cache policy. */
@OptIn(InternalAPI::class)
class NetqHttpClientEngine(
    private val delegate: HttpClientEngine,
    private val observerProvider: () -> NetworkQualityObserver?,
    private val windowMillis: Long = 1000,
) : HttpClientEngine {
    constructor(delegate: HttpClientEngine, observer: NetworkQualityObserver, windowMillis: Long = 1000) :
        this(delegate, { observer }, windowMillis)
    init { require(windowMillis > 0) }
    override val dispatcher get() = delegate.dispatcher
    override val config get() = delegate.config
    override val supportedCapabilities get() = delegate.supportedCapabilities
    override val coroutineContext get() = delegate.coroutineContext

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        if (data.attributes.getOrNull(Excluded) == true || data.method == HttpMethod.Head) return delegate.execute(data)
        val observer = observe(observerProvider) ?: return delegate.execute(data)
        if (observer.current().reason == AssessmentReason.CLOSED) return delegate.execute(data)
        val token = observe { observer.beginTransfer() } ?: return delegate.execute(data)
        var windowStart = TimeSource.Monotonic.markNow()
        val response = try { delegate.execute(data) } catch (failure: Throwable) {
            val outcome = if (failure is CancellationException) TransferOutcome.CANCELLED else TransferOutcome.FAILED
            observe { observer.endTransfer(token, 0, outcome) }
            throw failure
        }
        if (response.statusCode.value !in 200..299) {
            if (response.statusCode.value >= 400) observe { observer.endTransfer(token, 0, TransferOutcome.FAILED) }
            return response
        }
        val input = response.body as? ByteReadChannel ?: return response
        val relay = CoroutineScope(response.callContext).writer(autoFlush = true) {
            val buffer = ByteArray(8192)
            var windowBytes = 0L
            try {
                while (true) {
                    ensureActive()
                    val count = input.readAvailable(buffer, 0, buffer.size)
                    if (count == -1) break
                    if (count == 0) continue
                    windowBytes += count
                    channel.writeFully(buffer, 0, count)
                    val elapsed = windowStart.elapsedNow().inWholeMilliseconds
                    if (elapsed >= windowMillis) {
                        observe { observer.recordTransfer(token, windowBytes, elapsed, TransferOutcome.PROGRESS) }
                        windowBytes = 0
                        windowStart = TimeSource.Monotonic.markNow()
                    }
                }
                // Only the remainder is recorded: completed progress windows are never counted twice.
                observe { observer.recordTransfer(token, windowBytes, windowStart.elapsedNow().inWholeMilliseconds) }
            } catch (failure: Throwable) {
                val cancelled = failure is CancellationException || channel.isClosedForWrite
                val outcome = if (cancelled) TransferOutcome.CANCELLED else TransferOutcome.FAILED
                observe { observer.recordTransfer(token, 0, 0, outcome) }
                throw failure
            }
        }
        // The call can be cancelled before the writer coroutine even enters its body.
        relay.invokeOnCompletion { cause -> if (cause != null) input.cancel(cause) }
        return HttpResponseData(response.statusCode, response.requestTime, response.headers,
            response.version, relay.channel, response.callContext)
    }

    override fun close() = delegate.close()
}

// Optional telemetry must not fail a host request or replace its transport exception.
private inline fun <T> observe(block: () -> T): T? = try {
    block()
} catch (_: Exception) {
    null
}
