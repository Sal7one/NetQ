package com.sal7one.testingnetworkstuff

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GithubApiTest {
    private val repositories = """[{"id":9007199254740993,"name":"netq","html_url":"https://github.com/sal7one/netq","description":null}]"""

    @Test fun rejectsOversizedPayload() = runBlocking {
        val engine = MockEngine { respond("x".repeat(3 * 1024 * 1024)) }
        GithubApi(HttpClient(engine)).use { api ->
            val failure = withTimeout(5_000) {
                assertFailsWith<IllegalStateException> { api.fetchUserRepos("sal7one") }
            }
            assertTrue(failure.message!!.contains("safety limit"))
        }
    }

    @Test fun reportsMalformedJsonClearly() = runBlocking {
        val engine = MockEngine { respond("<html>not JSON</html>") }
        GithubApi(HttpClient(engine)).use { api ->
            val failure = assertFailsWith<IllegalStateException> { api.fetchUserRepos("sal7one") }
            assertEquals("GitHub returned malformed JSON", failure.message)
        }
    }

    @Test fun duplicateIdsDoNotCreateDuplicateUiKeys() = runBlocking {
        val payload = "[${repositories.removeSurrounding("[", "]")},${repositories.removeSurrounding("[", "]")}]"
        val engine = MockEngine { respond(payload) }
        GithubApi(HttpClient(engine)).use { api ->
            val result = api.fetchUserRepos("sal7one")
            assertEquals(1, result.repos.size)
            assertEquals(payload.encodeToByteArray().size.toLong(), result.bytes)
        }
    }

    @Test fun timedOutRequestFailsInsteadOfLeavingFetchStuck() = runBlocking<Unit> {
        val engine = MockEngine { delay(10_000); respond(repositories) }
        val client = HttpClient(engine) { install(HttpTimeout) { requestTimeoutMillis = 100 } }
        GithubApi(client).use { api ->
            assertFailsWith<HttpRequestTimeoutException> { api.fetchUserRepos("sal7one") }
        }
    }

    @Test
    fun tokenIsSentOnlyToApiAndCooldownPreservesCachedRepositories() = runBlocking {
        var now = 100_000L
        var apiCalls = 0
        var profileCalls = 0
        val engine = MockEngine { request ->
            if (request.url.host == "api.github.com") {
                assertEquals("Bearer test-token", request.headers[HttpHeaders.Authorization])
                apiCalls++
                if (apiCalls == 2) {
                    respond(
                        """{"message":"API rate limit exceeded"}""",
                        HttpStatusCode.Forbidden,
                        headersOf("X-RateLimit-Remaining" to listOf("0"), "X-RateLimit-Reset" to listOf("200")),
                    )
                } else respond(repositories)
            } else {
                assertEquals("github.com", request.url.host)
                assertNull(request.headers[HttpHeaders.Authorization])
                profileCalls++
                respond("<html>Profile</html>")
            }
        }
        GithubApi(HttpClient(engine), nowMillisProvider = { now }).use { api ->
            val fresh = api.fetchUserRepos("sal7one", accessToken = "test-token")
            assertEquals(9007199254740993L, fresh.repos.single().id)
            val fallback = api.fetchUserRepos("sal7one", accessToken = "test-token")
            assertEquals(GithubSampleSource.PROFILE, fallback.source)
            assertEquals(fresh.repos, fallback.repos)
            assertEquals("<html>Profile</html>".encodeToByteArray().size.toLong(), fallback.bytes)
            assertTrue(fallback.notice!!.contains("cached"))
            now = 200_000L
            api.fetchUserRepos("sal7one", accessToken = "test-token")
            assertEquals(2, apiCalls)
            assertEquals(2, profileCalls)
            now = 201_001L
            assertEquals(GithubSampleSource.API, api.fetchUserRepos("sal7one", accessToken = "test-token").source)
            assertEquals(3, apiCalls)
        }
    }

    @Test
    fun authenticatedRequestHasSeparateBudgetFromAnonymousRequest() = runBlocking {
        var guestCalls = 0
        var tokenCalls = 0
        val engine = MockEngine { request ->
            when {
                request.url.host == "github.com" -> respond("Profile")
                request.headers[HttpHeaders.Authorization] == null -> {
                    guestCalls++
                    respond("""{"message":"rate limit exceeded"}""", HttpStatusCode.Forbidden,
                        headersOf("X-RateLimit-Remaining" to listOf("0"), "X-RateLimit-Reset" to listOf("1000")))
                }
                else -> {
                    tokenCalls++
                    respond(repositories)
                }
            }
        }
        GithubApi(HttpClient(engine), nowMillisProvider = { 100_000L }).use { api ->
            assertEquals(GithubSampleSource.PROFILE, api.fetchUserRepos("sal7one").source)
            assertEquals(GithubSampleSource.API, api.fetchUserRepos("sal7one", accessToken = "new-token").source)
            assertEquals(GithubSampleSource.PROFILE, api.fetchUserRepos("sal7one").source)
            assertEquals(1, guestCalls)
            assertEquals(1, tokenCalls)
        }
    }

    @Test
    fun secondaryLimitHonorsRetryAfterAndIncreasesBackoffWhenNoDeadlineIsProvided() = runBlocking {
        var now = 100_000L
        var apiCalls = 0
        val engine = MockEngine { request ->
            if (request.url.host == "github.com") respond("Profile")
            else {
                apiCalls++
                respond("{}", HttpStatusCode.TooManyRequests,
                    if (apiCalls == 1) headersOf("Retry-After", "90") else headersOf())
            }
        }
        GithubApi(HttpClient(engine), nowMillisProvider = { now }).use { api ->
            api.fetchUserRepos("sal7one")
            now = 190_000L
            api.fetchUserRepos("sal7one")
            assertEquals(1, apiCalls)
            now = 191_001L
            api.fetchUserRepos("sal7one")
            assertEquals(2, apiCalls)
            now += 60_000L
            api.fetchUserRepos("sal7one")
            assertEquals(2, apiCalls)
            now += 60_001L
            api.fetchUserRepos("sal7one")
            assertEquals(3, apiCalls)
        }
    }

    @Test
    fun lastSuccessfulApiResponseStartsCooldownWhenBudgetIsExhausted() = runBlocking {
        var apiCalls = 0
        val engine = MockEngine { request ->
            if (request.url.host == "github.com") respond("Profile")
            else {
                apiCalls++
                respond(repositories, headers = headersOf(
                    "X-RateLimit-Remaining" to listOf("0"), "X-RateLimit-Reset" to listOf("1000")))
            }
        }
        GithubApi(HttpClient(engine), nowMillisProvider = { 100_000L }).use { api ->
            assertEquals(GithubSampleSource.API, api.fetchUserRepos("sal7one").source)
            assertEquals(GithubSampleSource.PROFILE, api.fetchUserRepos("sal7one").source)
            assertEquals(1, apiCalls)
        }
    }

    @Test
    fun invalidTokenProducesActionableErrorWithoutEchoingCredential() = runBlocking {
        val engine = MockEngine {
            respond("""{"message":"Bad credentials"}""", HttpStatusCode.Unauthorized)
        }
        GithubApi(HttpClient(engine)).use { api ->
            val failure = assertFailsWith<GithubAuthenticationException> {
                api.fetchUserRepos("sal7one", accessToken = "private-test-token")
            }
            assertTrue(failure.message!!.contains("Replace or remove"))
            assertTrue(!failure.message!!.contains("private-test-token"))
        }
    }

    @Test
    fun failedProfileResponseIsNeverReportedAsSuccessfulSample() = runBlocking {
        val engine = MockEngine { request ->
            if (request.url.host == "api.github.com") respond("{}", HttpStatusCode.TooManyRequests)
            else respond("Unavailable", HttpStatusCode.ServiceUnavailable)
        }
        GithubApi(HttpClient(engine)).use { api ->
            val failure = assertFailsWith<IllegalStateException> { api.fetchUserRepos("sal7one") }
            assertTrue(failure.message!!.contains("503"))
        }
    }

    @Test
    fun unexpectedJsonObjectProducesApiMessageInsteadOfArrayCastError() = runBlocking {
        val engine = MockEngine { respond("""{"message":"Unexpected response","items":{}}""") }
        GithubApi(HttpClient(engine)).use { api ->
            val failure = assertFailsWith<IllegalStateException> { api.fetchUserRepos("sal7one") }
            assertEquals("Unexpected response", failure.message)
        }
    }

    @Test
    fun cancellationDuringFallbackPropagates() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            if (request.url.host == "api.github.com") respond("{}", HttpStatusCode.TooManyRequests)
            else throw CancellationException("Fetch cancelled")
        }
        GithubApi(HttpClient(engine)).use { api ->
            assertFailsWith<CancellationException> { api.fetchUserRepos("sal7one") }
        }
    }
}
