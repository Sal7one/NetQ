# Observe an existing Ktor client

Wrap the **engine factory** at client construction. Keep your client owner,
plugins, authentication, cache, timeout and engine configuration. This isn't a
plugin you install on an already running `HttpClient`.

## Setup

Use the [source module quick start](../README.md#quick-start-prefetch-images-with-ktor)
with `:netq-ktor`, `:netq-observer` and one backend. This checkout pins Ktor
**2.3.12**; verify other versions before adopting. The module exposes Ktor core,
not a platform engine. Keep your existing Android `ktor-client-okhttp` or iOS
`ktor-client-darwin` dependency when using these examples.

Create [one observer](../netq-observer/README.md#own-one-observer) alongside
your client. On Android (`androidMain`, with `INTERNET` permission), change
`HttpClient(OkHttp)` to `HttpClient(OkHttp.observedBy(observer))`:

```kotlin
import com.sal7one.netq.ktor.observedBy
import com.sal7one.netq.observer.NetworkQualityObserver
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

fun createClient(observer: NetworkQualityObserver) =
    HttpClient(OkHttp.observedBy(observer)) {
        // Retain the original HttpClient block, including engine { ... }.
    }
```

On iOS (`iosMain`), use `import io.ktor.client.engine.darwin.Darwin` and
`HttpClient(Darwin.observedBy(observer))`. See the demo's
[Android](../composeApp/src/androidMain/kotlin/com/sal7one/testingnetworkstuff/NetworkObservation.android.kt)
and [iOS](../composeApp/src/iosMain/kotlin/com/sal7one/testingnetworkstuff/NetworkObservation.ios.kt)
factories. No second client or response listener is needed.

For a request that shouldn't influence estimates, such as a health check, add
`excludeFromNetq()` to its request block:

```kotlin
import com.sal7one.netq.ktor.excludeFromNetq
import io.ktor.client.HttpClient
import io.ktor.client.request.get

suspend fun healthCheck(client: HttpClient, url: String) =
    client.get(url) { excludeFromNetq() }
```

## What gets counted

- The [wrapper](src/commonMain/kotlin/com/sal7one/netq/ktor/NetqHttpClientEngine.kt)
  relays 2xx `ByteReadChannel` bodies in 8 KiB chunks. It measures elapsed
  monotonic time from engine execution, including header/server wait in the
  first window. It reports progress after reads (default target 1 second)
  and only the remaining bytes on completion. Don't also record `onDownload`
  or response totals.
- A Ktor `HttpCache` replay that skips the engine isn't sampled. A cache
  **inside** the engine can return an indistinguishable 2xx body. Check that
  boundary in your app; opt out where network attribution is unreliable.
- HEAD and excluded requests bypass observation. Non-2xx responses aren't
  throughput samples; 4xx/5xx responses count as failures. A later
  failure or cancellation doesn't roll back already accepted progress.
- Bytes may be decompressed. Server pacing, client backpressure and engine
  buffering affect the result. A stalled read isn't a zero-speed sample;
  evidence expires while idle. This doesn't measure uploads, WebSockets or
  wire-level traffic.

## Check the integration

Inspect `observer.current()` after a normal body read. `REJECTED` in
`lastTransferResult` can mean a tiny or very fast response, or a restricted
route with route observation enabled. It doesn't mean the request failed.
Check `sampleCount`, `freshness` and `reason` before expecting a band. Replay a
known Ktor cache hit and confirm it doesn't add a sample. On a route switch,
invalidate old requests via the [route and lifecycle hooks](../netq-observer/README.md#route-and-lifecycle).

For selectable backends, `OkHttp.observedBy({ selected.value })` accepts a
provider, for example a host-owned `MutableStateFlow<NetworkQualityObserver?>`
named `selected`. Each engine execution captures its observer once; replacing
the value doesn't cancel old requests or close the old observer. Switch route
bindings and collectors too, then close the previous observer. A null selection
bypasses measurement.

Close the factory-created client with its owner. If you supplied an engine
instance directly, its lifetime remains yours. Stop observation separately;
closing the observer isn't a way to cancel requests.
