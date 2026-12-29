package com.sal7one.testingnetworkstuff

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.core.readBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

data class GithubRepo(
    val id: Long,
    val name: String,
    val fullName: String,
    val htmlUrl: String,
    val description: String?,
    val language: String?,
    val stars: Int,
    val forks: Int,
    val openIssues: Int,
    val archived: Boolean,
    val updatedAt: String,
)

data class GithubFetchResult(
    val repos: List<GithubRepo>,
    val bytes: Long,
    val durationMillis: Long,
    val source: GithubSampleSource = GithubSampleSource.API,
    val notice: String? = null,
)

enum class GithubSampleSource { API, PROFILE }

class GithubAuthenticationException : IllegalStateException(
    "GitHub rejected the token (401). Replace or remove it. Automatic fetching is paused."
)

class GithubApi(
    private val client: HttpClient = HttpClient { githubTimeouts() },
    private val nowMillisProvider: () -> Long = ::nowMillis,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val cachedRepos = mutableMapOf<Pair<String, Int>, List<GithubRepo>>()
    // API budgets belong to the credential, not to the selected NetQ implementation.
    private val cooldowns = mutableMapOf<String?, ApiCooldown>()

    suspend fun fetchUserRepos(
        username: String,
        perPage: Int = 50,
        accessToken: String? = null,
    ): GithubFetchResult = mutex.withLock {
        require(username.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}"))) { "Invalid GitHub username" }
        require(perPage in 1..100) { "perPage must be between 1 and 100" }
        val token = accessToken?.trim()?.takeIf { it.isNotEmpty() }
        require(token == null || token.all { it.code in 33..126 }) { "Invalid token characters" }
        val cacheKey = username.lowercase() to perPage
        val cooldown = cooldowns[token]
        if (cooldown != null && nowMillisProvider() < cooldown.retryAtMillis) {
            return@withLock measureFallbackPayload(username, cacheKey, cooldown)
        }

        val measured = requestPayload(
            "https://api.github.com/users/$username/repos?sort=updated&direction=desc&per_page=$perPage",
            token,
        )
        val response = measured.response
        val responseText = measured.payload.decodeToString()

        if (!response.status.isSuccess()) {
            if (response.status.value == 401 && token != null) throw GithubAuthenticationException()
            if (isRateLimited(response, responseText)) {
                val nextCooldown = apiCooldown(response, cooldown)
                cooldowns[token] = nextCooldown
                return@withLock measureFallbackPayload(username, cacheKey, nextCooldown)
            }
            throw IllegalStateException(buildApiError(response, responseText))
        }

        val repos = parseRepos(responseText)
        cachedRepos[cacheKey] = repos
        if (response.headers["X-RateLimit-Remaining"] == "0") {
            cooldowns[token] = apiCooldown(response, null)
        } else {
            cooldowns.remove(token)
        }
        GithubFetchResult(
            repos = repos,
            bytes = measured.payload.size.toLong(),
            durationMillis = measured.durationMillis,
        )
    }

    override fun close() {
        client.close()
    }

    private fun parseRepos(payload: String): List<GithubRepo> {
        val root = try {
            json.parseToJsonElement(payload)
        } catch (failure: SerializationException) {
            throw IllegalStateException("GitHub returned malformed JSON", failure)
        }
        val array = root.repoArrayOrNull()
            ?: throw IllegalStateException(
                extractGithubError(payload)
                    ?: "Unexpected GitHub payload: expected array of repositories"
            )
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            obj.toRepo()
        }.distinctBy { it.id }
    }

    private suspend fun measureFallbackPayload(
        username: String,
        cacheKey: Pair<String, Int>,
        cooldown: ApiCooldown,
    ): GithubFetchResult {
        val measured = try {
            requestPayload("https://github.com/$username?tab=repositories", profile = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw IllegalStateException("GitHub API is cooling down; profile sampling failed.", failure)
        }
        val response = measured.response
        if (!response.status.isSuccess()) {
            throw IllegalStateException(
                "GitHub API is cooling down; profile returned HTTP ${response.status.value}."
            )
        }
        val cached = cachedRepos[cacheKey]
        val waitSeconds = ((cooldown.retryAtMillis - nowMillisProvider()).coerceAtLeast(0L) / 1000) + 1
        return GithubFetchResult(
            repos = cached.orEmpty(),
            bytes = measured.payload.size.toLong(),
            durationMillis = measured.durationMillis,
            source = GithubSampleSource.PROFILE,
            notice = "GitHub API rate limited; retry in ${waitSeconds}s. Sampling the profile page. " +
                if (cached == null) "Repository data is unavailable until the API recovers."
                else "Showing cached repositories.",
        )
    }

    private suspend fun requestPayload(url: String, token: String? = null, profile: Boolean = false): MeasuredPayload {
        val started = TimeSource.Monotonic.markNow()
        return client.prepareGet(url) {
            header(HttpHeaders.UserAgent, "TestingNetworkStuff/1.0")
            header(HttpHeaders.CacheControl, "no-cache")
            if (!profile) header(HttpHeaders.Accept, "application/vnd.github+json")
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        }.execute { response ->
            // Scoped streaming avoids Ktor's eager, unbounded response cache.
            val channel = response.bodyAsChannel()
            val payload = try {
                val packet = channel.readRemaining(MAX_RESPONSE_BYTES + 1)
                try { packet.readBytes() } finally { packet.close() }
            } finally {
                // A capped read can leave a streaming producer suspended on a full channel.
                if (!channel.isClosedForRead) channel.cancel(null)
            }
            check(payload.size <= MAX_RESPONSE_BYTES) { "GitHub response exceeds the 2MB safety limit" }
            MeasuredPayload(response, payload, started.elapsedNow().inWholeMilliseconds.coerceAtLeast(1))
        }
    }

    private fun apiCooldown(response: HttpResponse, previous: ApiCooldown?): ApiCooldown {
        val now = nowMillisProvider()
        val retryAfterSeconds = response.headers["Retry-After"]?.toLongOrNull()
            ?.takeIf { it in 0..(Long.MAX_VALUE - now - 1000) / 1000 }
        val resetAt = if (response.headers["X-RateLimit-Remaining"] == "0") {
            response.headers["X-RateLimit-Reset"]?.toLongOrNull()
                ?.takeIf { it in 0..(Long.MAX_VALUE - 1000) / 1000 }?.times(1000)
        } else null
        val failures = ((previous?.failures ?: 0) + 1).coerceAtMost(5)
        val serverDeadline = maxOf(resetAt ?: 0L, retryAfterSeconds?.let { now + it * 1000 } ?: 0L)
        val retryAt = if (serverDeadline > now) serverDeadline + 1000
        else now + 60_000L * (1L shl (failures - 1))
        return ApiCooldown(retryAt, failures)
    }
}

private const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
private data class MeasuredPayload(val response: HttpResponse, val payload: ByteArray, val durationMillis: Long)
private data class ApiCooldown(val retryAtMillis: Long, val failures: Int)

private fun isRateLimited(response: HttpResponse, payload: String): Boolean {
    if (response.status.value == 429) return true
    if (response.status.value != 403) return false
    if (response.headers["X-RateLimit-Remaining"] == "0" || response.headers["Retry-After"] != null) return true
    val message = extractGithubError(payload)?.lowercase() ?: return false
    return "rate limit" in message
}

private fun buildApiError(response: HttpResponse, payload: String): String {
    val details = extractGithubError(payload)
    val rateLimitReset = response.headers["X-RateLimit-Reset"]
    return buildString {
        append("GitHub API ")
        append(response.status.value)
        append(" ")
        append(response.status.description)
        details?.let {
            append(": ")
            append(it)
        }
        rateLimitReset?.let {
            append(" (reset=")
            append(it)
            append(")")
        }
    }
}

private fun JsonElement.repoArrayOrNull(): JsonArray? = when (this) {
    is JsonArray -> this
    is JsonObject -> this["items"] as? JsonArray
    else -> null
}

private fun extractGithubError(payload: String): String? {
    val root = runCatching { Json.parseToJsonElement(payload) }.getOrNull() as? JsonObject ?: return null
    val message = root.string("message")
    val docs = root.string("documentation_url")
    return when {
        message != null && docs != null -> "$message ($docs)"
        message != null -> message
        docs != null -> docs
        else -> null
    }
}

private fun JsonObject.toRepo(): GithubRepo? {
    val id = longOrNull("id") ?: return null
    val name = string("name") ?: return null
    val fullName = string("full_name") ?: name
    val htmlUrl = string("html_url") ?: return null

    return GithubRepo(
        id = id,
        name = name,
        fullName = fullName,
        htmlUrl = htmlUrl,
        description = string("description"),
        language = string("language"),
        stars = int("stargazers_count") ?: 0,
        forks = int("forks_count") ?: 0,
        openIssues = int("open_issues_count") ?: 0,
        archived = bool("archived") ?: false,
        updatedAt = string("updated_at") ?: "",
    )
}

private fun JsonObject.value(key: String): JsonPrimitive? = this[key] as? JsonPrimitive
private fun JsonObject.string(key: String): String? = value(key)?.contentOrNull
private fun JsonObject.int(key: String): Int? = value(key)?.intOrNull
private fun JsonObject.longOrNull(key: String): Long? = value(key)?.longOrNull
private fun JsonObject.bool(key: String): Boolean? = value(key)?.booleanOrNull
