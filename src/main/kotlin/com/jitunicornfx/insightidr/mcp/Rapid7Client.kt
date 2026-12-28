package com.jitunicornfx.insightidr.mcp

import io.ktor.client.*
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.JsonElement
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * Thin HTTP wrapper around the InsightIDR REST API.
 *
 * Responsibilities:
 *  - attaches the `X-Api-Key` authentication header to every request,
 *  - resolves relative paths against the configured regional base URL,
 *  - never throws on non-2xx responses (they are surfaced to the caller as [ApiResponse]),
 *    so tool handlers can report API errors back to the model instead of crashing.
 */
class Rapid7Client(
    private val config: Config,
    engine: HttpClientEngine? = null,
    /**
     * Most bytes of any one response that are read. The rest is abandoned, and the result says so.
     *
     * A response used to be buffered whole. `logsearch_download_log_data` with no `limit` asks for up
     * to 500,000,000 entries, it is a read-only tool that many clients approve without asking, and a
     * prompt injection can ask for it: hundreds of megabytes arrive inside the timeout, and the
     * OutOfMemoryError takes down every session of an `--http` server, not just the one that asked.
     * A tool result is cut to the response budget (200,000 characters by default) anyway, so nothing
     * a model could ever be shown is lost by stopping at 64 MiB. That bounds ONE response; several at
     * once are bounded together by [responseMemory].
     *
     * Considered for 0.4.7 (2026-12) and not done: a smaller cap for raw-text reads such as
     * `/download/logs`, which are cut to the result budget anyway. The failure that matters is many
     * such reads exhausting the heap for every session, and [responseMemory] bounds that. One read's
     * worst case, 64 MiB plus the String decoded from it to show 200,000 characters, is accepted: it
     * is wasteful, not dangerous, and the one limit applies the same way to every endpoint.
     */
    private val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    /**
     * Where the bytes of a response being read are counted against every other response being read
     * in this process. [maxResponseBytes] bounds ONE response; this bounds them together. See
     * [ResponseMemory].
     */
    private val responseMemory: ResponseMemory = ResponseMemory.PROCESS,
) : AutoCloseable {

    init {
        // Config.fromEnv already refuses this. Checked again here because a Config can be built
        // directly, and what happens otherwise is that Ktor or OkHttp rejects the header at the first
        // request with an exception that QUOTES the key. Fixed text; the key is never repeated.
        require(config.apiKey.isNotEmpty() && config.apiKey.all { it.code in 0x21..0x7E }) {
            "The configured InsightIDR API key cannot be sent as an HTTP header (it is empty, or contains a " +
                "space, a line break or a non-ASCII character)."
        }
    }

    // Production uses the OkHttp engine (build.gradle.kts says why not CIO: its NIO self-pipe fails on
    // locked-down Windows/EDR hosts); tests inject a MockEngine to avoid real network calls. What this
    // client relies on from OkHttp (Ktor 3.6.3, OkHttp 5.5.1; the replay and redirect behaviour below
    // was measured with a raw socket server on 2026-12-28, and is pinned by Rapid7ClientTest):
    //  - Ktor's OkHttpConfig default turns OkHttp's own redirects off (followRedirects(false),
    //    followSslRedirects(false)); a config { } block runs after that default rather than replacing
    //    it (read in the 3.6.1 bytecode). Ktor's followRedirects = false below is the other half.
    //  - It leaves retryOnConnectionFailure ON, so OkHttp replays a request whose reused connection
    //    failed after it was sent, and re-sends on a 408 and on a 503 with Retry-After: 0 (the last even
    //    with the flag off). Fine for a GET; for a POST it is a second investigation, comment or threat
    //    that nobody can see was made. [ReplayGuard] stops it for everything but GET and HEAD.
    private val http: HttpClient = if (engine != null) {
        HttpClient(engine) { configureClient() }
    } else {
        HttpClient(OkHttp) {
            engine { addInterceptor(ReplayGuard) }
            configureClient()
        }
    }

    /** The engine in use. Internal so a test can pin that production really is OkHttp. */
    internal val engineForTest: HttpClientEngine get() = http.engine

    private fun HttpClientConfig<*>.configureClient() {
        expectSuccess = false
        // Never auto-follow redirects: every request carries the secret X-Api-Key, and a 3xx from an
        // allow-listed host could otherwise bounce that credential to an arbitrary Location. The API
        // returns data directly; continuations are followed explicitly via the validated allow-list.
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = config.requestTimeoutMillis
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = config.requestTimeoutMillis
        }
    }

    /** Raw HTTP result. [ok] is true for 2xx status codes. */
    data class ApiResponse(
        val status: Int,
        val ok: Boolean,
        val body: String,
        val contentType: String?,
        /**
         * Something THIS SERVER wants to tell the model about the response: never API content. It is
         * rendered after the untrusted envelope, in the server's own voice, so a helper that knows
         * why a request failed can say so without touching [body].
         */
        val serverNote: String? = null,
        /**
         * Why [body] is only the beginning of the response, or null when it is all of it. [serverNote]
         * says the same thing in words; this is for a caller that has to act on it, such as the spool,
         * where one is transient and the other is not.
         */
        val bodyCut: BodyCut? = null,
    )

    /** Which limit cut a response's body off before it was read whole. */
    enum class BodyCut {
        /** Larger than maxResponseBytes. The same request would be cut off the same way. */
        SIZE,

        /** [ResponseMemory] was full with other responses. Transient: it passes when they finish. */
        MEMORY,
    }

    /**
     * Which API family a request targets; each resolves to its own base URL
     * ([IDR_V2] and [IDR_V1] -> `api.insight`, which serves both IDR APIs;
     * [LOG_SEARCH] -> the configured Log Search route, `rest.logs.insight` by default).
     */
    enum class ApiBase { IDR_V2, IDR_V1, LOG_SEARCH }

    private fun baseUrlFor(base: ApiBase): String = when (base) {
        ApiBase.IDR_V2 -> config.baseUrl
        ApiBase.IDR_V1 -> config.v1BaseUrl
        ApiBase.LOG_SEARCH -> config.logSearchBaseUrl
    }

    /** Normalize a URL to a `scheme://host:port` origin (lowercased), or null if it can't be parsed. */
    private fun originOf(url: String): String? =
        runCatching { Url(url) }.getOrNull()?.takeIf { it.host.isNotEmpty() }?.let {
            "${it.protocol.name}://${it.host.lowercase()}:${it.port}"
        }

    /** Origins (scheme+host+port) of the configured API bases; continuation links may target these exactly. */
    private val allowedFollowOrigins: Set<String> =
        listOfNotNull(originOf(config.baseUrl), originOf(config.v1BaseUrl), originOf(config.logSearchBaseUrl)).toSet()

    /**
     * The two hosts Rapid7 serves this tenant's region from, per the API specs' `servers` blocks:
     * `<region>.api.insight.rapid7.com` (IDR v1/v2) and `<region>.rest.logs.insight.rapid7.com`
     * (Log Search). Always HTTPS on 443.
     */
    private val canonicalRegionHosts: Set<String> = setOf(
        "${config.region.code}.api.insight.rapid7.com",
        "${config.region.code}.rest.logs.insight.rapid7.com",
    )

    /**
     * Whether an API-provided (or model-provided) URL may be followed with the API key attached.
     *
     * Validation is on the PARSED URL — never a string prefix — so tricks like
     * `https://us.api.insight.rapid7.com.evil.com/...` (prefix match) or
     * `https://us.api.insight.rapid7.com@evil.com/...` (userinfo) resolve to a foreign host and are
     * rejected. A URL is allowed only if:
     *
     *  - its scheme+host+port exactly matches a configured base (whatever scheme the operator chose,
     *    which is what supports a local `http://` test override), or
     *  - it is HTTPS, on port 443, on one of [canonicalRegionHosts].
     *
     * This used to accept any `*.rapid7.com` host on any port. `next_link` and `resume_from_next_link`
     * are model-supplied, so that made every name under rapid7.com — marketing sites, support
     * portals, a forgotten CNAME pointing at a deprovisioned cloud bucket — somewhere a prompt
     * injection could have the API key delivered to. Rapid7 returns continuation links on the host
     * that served the request, so nothing legitimate needs more than the hosts above.
     *
     * A cleartext `http://` link to a real Rapid7 host is refused, so the `X-Api-Key` is never sent
     * over an unencrypted or downgraded connection, and a URL carrying userinfo is refused outright.
     */
    internal fun isAllowedFollowUrl(url: String): Boolean {
        val parsed = runCatching { Url(url) }.getOrNull() ?: return false
        val host = parsed.host.lowercase()
        if (host.isEmpty()) return false
        if (parsed.user != null || parsed.password != null) return false
        if (originOf(url) in allowedFollowOrigins) return true
        return parsed.protocol == URLProtocol.HTTPS && parsed.port == HTTPS_PORT && host in canonicalRegionHosts
    }

    /**
     * Perform a request against the InsightIDR API.
     *
     * @param method HTTP method.
     * @param path path beginning with `/` (e.g. `/idr/v2/investigations`).
     * @param query query parameters; entries with an empty value list are omitted.
     * @param jsonBody optional JSON body (takes precedence over [rawBody]).
     * @param rawBody optional raw string body, sent with [rawContentType].
     * @param rawContentType content type for [rawBody]; defaults to `application/json`.
     * @param accept the `Accept` header. JSON for everything but an endpoint that serves something
     *   else and says so with a 406.
     */
    suspend fun request(
        method: HttpMethod,
        path: String,
        query: Map<String, List<String>> = emptyMap(),
        jsonBody: JsonElement? = null,
        rawBody: String? = null,
        rawContentType: ContentType = ContentType.Application.Json,
        base: ApiBase = ApiBase.IDR_V2,
        accept: String = ContentType.Application.Json.toString(),
    ): ApiResponse {
        return http.prepareRequest(baseUrlFor(base) + path) {
            this.method = method
            header("X-Api-Key", config.apiKey)
            header(HttpHeaders.Accept, accept)
            url {
                query.forEach { (key, values) ->
                    values.forEach { value -> parameters.append(key, value) }
                }
            }
            when {
                jsonBody != null -> {
                    contentType(ContentType.Application.Json)
                    setBody(JsonCodec.compact.encodeToString(JsonElement.serializer(), jsonBody))
                }

                rawBody != null -> {
                    contentType(rawContentType)
                    setBody(rawBody)
                }
            }
        }.execute { it.toApiResponse(logSearch = base == ApiBase.LOG_SEARCH) }
    }

    /** [request] against the v1 API base (`https://<region>.api.insight.rapid7.com`, same host as v2). */
    suspend fun requestV1(
        method: HttpMethod,
        path: String,
        query: Map<String, List<String>> = emptyMap(),
        jsonBody: JsonElement? = null,
        rawBody: String? = null,
        rawContentType: ContentType = ContentType.Application.Json,
    ): ApiResponse = request(method, path, query, jsonBody, rawBody, rawContentType, base = ApiBase.IDR_V1)

    /**
     * GET an absolute URL returned by the API itself — used to follow the `links[].href`
     * continuation / next-page URLs that Log Search queries return.
     *
     * The URL must be on a configured API base or one of this region's two canonical Rapid7 hosts
     * ([isAllowedFollowUrl]); otherwise the request is refused so the `X-Api-Key` credential
     * can never be sent to an attacker-controlled host embedded in a response body or argument.
     */
    suspend fun requestAbsolute(url: String): ApiResponse {
        // The URL is deliberately NOT in the message. It reaches the model as server-authored error
        // text, outside the untrusted envelope, and the URL is often API-provided.
        require(isAllowedFollowUrl(url)) { REFUSED_FOLLOW_URL }

        return http.prepareRequest(url) {
            method = HttpMethod.Get
            header("X-Api-Key", config.apiKey)
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }.execute {
            // Read as a Log Search response, because that is what every caller is following: a Self
            // or Next link out of one. The URL can be any on the allowed hosts, so this is the
            // caller's word and not a check; the most it costs is a bounded X-RateLimit-Reset from
            // some other API being read as seconds.
            it.toApiResponse(logSearch = true)
        }
    }

    /**
     * Upload one file as a multipart/form-data attachment (`filedata` part).
     * Used by the Attachments API, which expects file content rather than JSON.
     */
    suspend fun uploadFile(
        path: String,
        fileName: String,
        bytes: ByteArray,
        query: Map<String, List<String>> = emptyMap(),
        base: ApiBase = ApiBase.IDR_V2,
    ): ApiResponse {
        return http.prepareRequest(baseUrlFor(base) + path) {
            this.method = HttpMethod.Post
            header("X-Api-Key", config.apiKey)
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            url {
                query.forEach { (key, values) -> values.forEach { parameters.append(key, it) } }
            }
            // Ktor auto-adds `Content-Disposition: form-data; name="filedata"`; we append the filename,
            // with nothing in it that could end or bend the quoted string (see safeUploadFileName).
            val safeFileName = safeUploadFileName(fileName)
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append(
                            "filedata",
                            bytes,
                            Headers.build {
                                append(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString())
                                append(HttpHeaders.ContentDisposition, "filename=\"$safeFileName\"")
                            },
                        )
                    },
                ),
            )
        }.execute { it.toApiResponse(logSearch = base == ApiBase.LOG_SEARCH) }
    }

    /**
     * How long this 429 asks the caller to wait, from its headers, or null when they do not say.
     * Neither header's text leaves this function: each is parsed to a bounded number of seconds or
     * dropped. See RateLimit.kt for where the header names come from, and for the caveat that no 429
     * has yet been seen.
     *
     * [logSearch] gates `X-RateLimit-Reset`, which only the Log Search spec defines.
     */
    private fun HttpResponse.retryWait(logSearch: Boolean): Long? = retryWaitSeconds(
        retryAfter = headers[HttpHeaders.RetryAfter],
        rateLimitReset = if (logSearch) headers[RATE_LIMIT_RESET_HEADER] else null,
        now = Instant.now(),
    )

    /**
     * Read this response, up to [maxResponseBytes] of it. Called inside `execute { }`, so the body is
     * streamed from the socket rather than buffered first - which is what makes the limit a limit.
     *
     * Every byte kept is first reserved from [responseMemory], and released once the [ApiResponse]
     * is built. A response that finds the process already holding its share of other responses is
     * cut off where it stands, and says why, rather than taking the heap down for every session.
     */
    private suspend fun HttpResponse.toApiResponse(logSearch: Boolean): ApiResponse {
        val channel = bodyAsChannel()
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var cutOff = false
        var crowdedOut = false
        var reserved = 0L
        try {
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read == -1) break
                if (read == 0) continue
                val keep = minOf(read.toLong(), maxResponseBytes - collected.size()).toInt()
                if (!responseMemory.tryReserve(keep.toLong())) {
                    crowdedOut = true
                    break
                }
                reserved += keep
                collected.write(buffer, 0, keep)
                if (keep < read) {
                    cutOff = true
                    break
                }
            }
            if (cutOff || crowdedOut) channel.cancel()

            // Ktor throws on a Content-Type it cannot parse, quoting the header in the message. A
            // malformed header must not cost the caller the response - nor put API-chosen text into an
            // error message - so both uses of it are guarded, and the fallback is UTF-8.
            val charset = runCatching { charset() }.getOrNull() ?: Charsets.UTF_8
            // Nothing about the body's format: this is every response, and a download is shown as the
            // text it is and never read as JSON. In 0.4.2 the note called what was shown "not complete JSON".
            val notes = listOfNotNull(
                if (!cutOff) null else
                    "The API's response was larger than ${maxResponseBytes / (1024 * 1024)} MiB and was cut off " +
                        "there, before rendering; what is shown is only its beginning. Ask for less: a shorter " +
                        "time window, a smaller 'limit' or page size, or a filter.",
                if (!crowdedOut) null else crowdedOutNote(collected.size()),
                // A 429 only. The same headers on any other response are not an instruction to wait.
                if (status.value == HTTP_TOO_MANY_REQUESTS) rateLimitNote(retryWait(logSearch), logSearch) else null,
            )
            return ApiResponse(
                status = status.value,
                ok = status.value in 200..299,
                // Decoded from the stream's own buffer. toByteArray() first would hold a second copy of
                // up to maxResponseBytes alongside it, on top of the String being built.
                body = collected.toString(charset),
                contentType = runCatching { contentType()?.toString() }.getOrNull(),
                serverNote = notes.joinToString(" ").ifEmpty { null },
                bodyCut = when {
                    crowdedOut -> BodyCut.MEMORY
                    cutOff -> BodyCut.SIZE
                    else -> null
                },
            )
        } finally {
            // The String outlives this, until the result is rendered; it is not counted. What is
            // bounded is the reading, which is where the bytes of many responses pile up at once.
            responseMemory.release(reserved)
        }
    }

    /**
     * The note for a response [ResponseMemory] cut off after [kept] bytes. Since 0.4.7 that can happen
     * to any response, a small 201 from a write included, so the advice depends on the method. For GET
     * and HEAD, trying again later is safe. Anything else was already sent and answered: telling the
     * model to try again would make a second investigation, comment or collector, the duplicate
     * [ReplayGuard] exists to prevent. A search sent as POST (`_search`) changes nothing, but which
     * POSTs only read is not known here, so the note says how to tell.
     */
    private fun HttpResponse.crowdedOutNote(kept: Int): String {
        val method = call.request.method
        val held = "This server was already holding as much API response data in memory as it allows " +
            "(${responseMemory.limitBytes / (1024 * 1024)} MiB, across all requests in progress), so this " +
            "response was cut off after $kept bytes, before rendering; what is shown is only its beginning, if anything."
        return if (method == HttpMethod.Get || method == HttpMethod.Head) {
            "$held Try again once other requests have finished, and ask for less: a shorter time window, " +
                "a smaller 'limit' or page size, or a filter."
        } else {
            "$held The request itself was sent as ${method.value} and answered with status ${status.value}; " +
                "only its response was cut off. Do not send it again to see the result: if it changed " +
                "something, that would do it twice. Read the result back with the matching get or list tool " +
                "instead. Only a search, which changes nothing, is safe to repeat once other requests have finished."
        }
    }

    override fun close() = http.close()

    companion object {
        private const val HTTPS_PORT = 443
        private const val HTTP_TOO_MANY_REQUESTS = 429

        /** 64 MiB. See [maxResponseBytes]. */
        const val DEFAULT_MAX_RESPONSE_BYTES = 64L * 1024 * 1024

        /** Fixed text: see [requestAbsolute]. */
        const val REFUSED_FOLLOW_URL =
            "Refusing to follow a URL that is not on a configured Rapid7 API host. Links must come " +
                "unmodified from a previous InsightIDR response."
    }
}

/**
 * Keeps OkHttp from sending a request a second time on its own, for every method but GET and HEAD.
 *
 * Measured on 2026-12-28 against OkHttp 5.5.1 through Ktor 3.6.3, with a raw socket server (the
 * cases are pinned in Rapid7ClientTest): a POST whose body Ktor hands over as a byte array - which is
 * what setBody(String) produces - was sent twice, with one success reported, when
 *  - the server read it on a reused keep-alive connection and then dropped the connection,
 *  - the server answered 408, or
 *  - the server answered 503 with `Retry-After: 0`.
 * Turning retryOnConnectionFailure off stops the first two and not the third, and would also cost
 * the GETs their harmless retry over a stale pooled connection. What OkHttp checks before every one
 * of those replays is whether the body is one-shot, so a non-GET body is made one-shot here, and
 * OkHttp hands back the failure or the 408/503 instead. The multipart upload was already one-shot.
 *
 * The trade-off: a non-GET whose pooled connection fails while it is being written is not retried
 * either, even if the server never saw it, and the caller gets the error. OkHttp health-checks a pooled
 * connection more thoroughly before reusing it for a non-GET, so that is rare, and a reported failure
 * the model can retry beats a duplicate it cannot see.
 *
 * An application interceptor, so it runs before OkHttp's retry-and-follow-up step and that step sees
 * the one-shot body. A non-GET that somehow arrives without a body gets an empty one-shot body
 * (OkHttp then sends `Content-Length: 0`); Ktor already sends one for POST, PUT, PATCH and DELETE.
 */
internal object ReplayGuard : Interceptor {
    private val REPLAYABLE = setOf("GET", "HEAD")

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        if (request.method in REPLAYABLE) return chain.proceed(request)
        val body = request.body
        if (body != null && body.isOneShot()) return chain.proceed(request)
        val oneShot = OneShotBody(body ?: ByteArray(0).toRequestBody())
        return chain.proceed(request.newBuilder().method(request.method, oneShot).build())
    }

    private class OneShotBody(private val delegate: RequestBody) : RequestBody() {
        override fun contentType(): MediaType? = delegate.contentType()
        override fun contentLength(): Long = delegate.contentLength()
        override fun isDuplex(): Boolean = delegate.isDuplex()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
    }
}

/**
 * The name [Rapid7Client.uploadFile] puts inside `filename="..."`.
 *
 * Every character that could end or bend the quoted string is REPLACED with `_`, not escaped:
 * `"`, `\`, and the ISO control characters (U+0000-U+001F, U+007F-U+009F; CR and LF among them, so no
 * header can be injected). Receivers disagree on whether a backslash escapes the next character -
 * RFC 7578's quoted-string says it does, the WHATWG form encoding never writes one - so a name ending
 * in `\` could leave the parameter unterminated for one parser and not another, and `\\` is not a
 * portable fix. Up to 0.4.6 these were dropped, and only `"`, CR and LF; a backslash and NUL went
 * through. TAB is legal in a quoted string and replaced anyway, since no file name needs one. Other
 * text, non-ASCII included, is left alone: RFC 7578 section 4.2 lets the filename carry UTF-8. How
 * Rapid7 parses the name is unverified.
 */
internal fun safeUploadFileName(fileName: String): String =
    fileName.map { if (it.isISOControl() || it == '"' || it == '\\') '_' else it }
        .joinToString("")
        .ifBlank { "attachment" }

/**
 * Bytes of API responses being read right now, across every [Rapid7Client] in the process.
 *
 * [Rapid7Client]'s maxResponseBytes bounds one response at 64 MiB. It does not bound several at once,
 * and nothing else in the server limits concurrent tool calls: three sessions of an `--http` server,
 * or one prompt injection issuing parallel calls, each running logsearch_download_log_data with no
 * limit, would each hold a full buffer and the String decoded from it (up to 64 MiB plus 128 MiB, the
 * buffer's own growth aside), on a heap that by default is a quarter of the machine's memory. That is
 * the OutOfMemoryError for every session that the per-response cap was added to prevent. Estimated
 * from how the JDK allocates, not measured.
 *
 * A response reserves each chunk before keeping it and releases everything once its [ApiResponse] is
 * built; a chunk that does not fit ends that response there, with a note. The decoded String lives on
 * until the result is rendered and is not counted, so this bounds the reading, not the whole call.
 */
class ResponseMemory(val limitBytes: Long) {
    private val held = AtomicLong()

    /** Bytes reserved and not yet released. */
    val heldBytes: Long get() = held.get()

    /** Reserve [bytes], or reserve nothing and return false if that would go past [limitBytes]. */
    fun tryReserve(bytes: Long): Boolean {
        while (true) {
            val current = held.get()
            if (current + bytes > limitBytes) return false
            if (held.compareAndSet(current, current + bytes)) return true
        }
    }

    fun release(bytes: Long) {
        if (bytes > 0) held.addAndGet(-bytes)
    }

    companion object {
        /**
         * An eighth of the maximum heap, at most 512 MiB and never less than one full response, so a
         * single response is never cut short of the 64 MiB it was allowed before. With the defaults,
         * a 2 GiB heap holds four full responses at once.
         */
        val PROCESS = ResponseMemory(
            (Runtime.getRuntime().maxMemory() / 8)
                .coerceAtMost(512L * 1024 * 1024)
                .coerceAtLeast(Rapid7Client.DEFAULT_MAX_RESPONSE_BYTES),
        )
    }
}
