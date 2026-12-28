package com.jitunicornfx.insightidr.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP transport as it really runs: a bound socket, the real guard, the real MCP routes. The
 * guard has its own unit tests; what these prove is that it is actually IN FRONT of the routes, which
 * no test of the guard alone can show.
 */
class HttpRuntimeTest {

    private val token = "0123456789abcdef-token"

    // The update check would otherwise call GitHub from a unit test.
    private val config = Config(
        apiKey = "test-key",
        region = Region.US,
        baseUrl = "https://us.api.insight.rapid7.com",
        requestTimeoutMillis = 60_000,
        updateCheckDisabled = true,
    )

    private var runtime: HttpRuntime? = null
    private val http = HttpClient(OkHttp) { expectSuccess = false }
    private var startupLog = ""

    @AfterTest
    fun stop() {
        runtime?.let { it.engine.stop(100, 500); it.shutdown() }
        http.close()
        UpdateStatus.reset()
    }

    /** Start on an ephemeral loopback port and return its base URL. */
    private fun start(
        config: Config,
        notifyGraceMillis: Long = 0,
        update: UpdateChecker.Result? = null,
        sessionIdleTimeout: Duration = HTTP_SESSION_IDLE_TIMEOUT,
        maxSessions: Int = HTTP_MAX_SESSIONS,
        host: String = "127.0.0.1",
    ): String = runBlocking {
        val realErr = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true, "UTF-8"))
        val built = try {
            buildHttpRuntime(
                Rapid7Client(config, MockEngine { respond("{}", HttpStatusCode.OK) }),
                config,
                host,
                0,
                notifyGraceMillis = notifyGraceMillis,
                sessionIdleTimeout = sessionIdleTimeout,
                maxSessions = maxSessions,
                startCheck = { update?.let { CompletableDeferred(it) } },
            )
        } finally {
            System.setErr(realErr)
        }
        startupLog = captured.toString("UTF-8")
        runtime = built
        built.engine.start(wait = false)
        val port = withTimeout(10_000) { built.engine.engine.resolvedConnectors().first().port }
        "http://127.0.0.1:$port"
    }

    /** The status of a GET, without reading the body: a successful one is an endless event stream. */
    private suspend fun status(url: String, vararg headers: Pair<String, String>): HttpStatusCode =
        http.prepareGet(url) { headers.forEach { (name, value) -> header(name, value) } }.execute { it.status }

    @Test
    fun `with a token configured, the MCP endpoint is unreachable without it`() = runBlocking {
        val base = start(config.copy(httpAuthToken = token))

        assertEquals(HttpStatusCode.Unauthorized, status(base))
        assertEquals(HttpStatusCode.Unauthorized, status(base, HttpHeaders.Authorization to "Bearer not-the-token"))
        assertEquals(HttpStatusCode.OK, status(base, HttpHeaders.Authorization to "Bearer $token"))
        assertFalse(token in startupLog, "the token must never be logged")
        assertFalse("WARNING" in startupLog, "nothing to warn about when a token is set")
    }

    @Test
    fun `the guard sits in front of the MCP routes, not beside them`() = runBlocking {
        val base = start(config.copy(httpAuthToken = token, httpAllowedOrigins = listOf("https://ui.example")))
        val auth = HttpHeaders.Authorization to "Bearer $token"

        // DNS rebinding: a page on attacker.example that resolves its own name to 127.0.0.1.
        assertEquals(421, status(base, auth, HttpHeaders.Host to "attacker.example").value)
        // A browser page on another origin, even holding a valid token.
        assertEquals(HttpStatusCode.Forbidden, status(base, auth, HttpHeaders.Origin to "https://evil.example"))
        assertEquals(HttpStatusCode.OK, status(base, auth, HttpHeaders.Origin to "https://ui.example"))
    }

    @Test
    fun `loopback without a token still serves, and says loudly that it is open`() = runBlocking {
        val base = start(config)

        assertEquals(HttpStatusCode.OK, status(base))
        assertTrue("WARNING" in startupLog && Config.ENV_HTTP_TOKEN in startupLog, startupLog)
        // Even with no token the rebinding and cross-origin defences are on.
        assertEquals(421, status(base, HttpHeaders.Host to "attacker.example").value)
        assertEquals(HttpStatusCode.Forbidden, status(base, HttpHeaders.Origin to "https://evil.example"))
    }

    @Test
    fun `the runtime itself refuses a network bind without a token`() {
        // The command refuses first. This is the second lock, on the code that actually opens the port.
        val client = Rapid7Client(config, MockEngine { respond("{}", HttpStatusCode.OK) })
        try {
            for (exposed in listOf("0.0.0.0", "10.0.0.5", "::")) {
                assertFailsWith<IllegalArgumentException>(exposed) { buildHttpRuntime(client, config, exposed, 0) }
            }
        } finally {
            client.close()
        }
    }

    // ---------------------------------------------------------------------
    // The transports themselves, driven by the SDK's own clients over a real socket.
    // ---------------------------------------------------------------------

    private val tokenConfig get() = config.copy(httpAuthToken = token)

    private fun authenticatedClient() = HttpClient(OkHttp) {
        install(SSE)
        defaultRequest { header(HttpHeaders.Authorization, "Bearer $token") }
    }

    private val initialize =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}"""

    @Test
    fun `streamable http serves the full tool set on the mcp path`() = runBlocking {
        val base = start(tokenConfig)
        val client = authenticatedClient()
        try {
            val mcp = Client(Implementation("streamable-test", "0"))
            withTimeout(20_000) { mcp.connect(StreamableHttpClientTransport(client, "$base$STREAMABLE_HTTP_PATH")) }
            assertEquals(146, withTimeout(20_000) { mcp.listTools() }.tools.size)
            mcp.close()
        } finally {
            client.close()
        }
    }

    @Test
    @Suppress("DEPRECATION") // SseClientTransport, deprecated since SDK 0.16.0 (still in 0.17.0); the server still serves SSE
    fun `legacy sse still works where 0_3 clients expect it, and on its new path`() = runBlocking {
        // This server updates itself. A client configured against the root URL must keep working after
        // an unattended upgrade, or the upgrade is an outage nobody chose.
        val base = start(tokenConfig)
        for (path in listOf(DEPRECATED_ROOT_SSE_PATH, LEGACY_SSE_PATH)) {
            val client = authenticatedClient()
            try {
                val mcp = Client(Implementation("sse-test", "0"))
                withTimeout(20_000) { mcp.connect(SseClientTransport(client, "$base$path")) }
                assertEquals(146, withTimeout(20_000) { mcp.listTools() }.tools.size, "over $path")
                mcp.close()
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `every path is behind the guard, and an unauthenticated initialize builds nothing`() = runBlocking {
        val base = start(tokenConfig)
        for (path in listOf(STREAMABLE_HTTP_PATH, LEGACY_SSE_PATH, DEPRECATED_ROOT_SSE_PATH)) {
            assertEquals(HttpStatusCode.Unauthorized, status("$base$path"), path)
        }
        // Streamable HTTP builds a whole 146-tool server for a sessionless POST. Without the guard in
        // front, that is a free way for anyone to make this process allocate.
        val refused = http.post("$base$STREAMABLE_HTTP_PATH") {
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.Unauthorized, refused.status)

        val accepted = http.post("$base$STREAMABLE_HTTP_PATH") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        assertTrue(accepted.headers["Mcp-Session-Id"] != null, "streamable http assigns a session id")
        assertTrue(SERVER_NAME in accepted.bodyAsText())
    }

    @Test
    fun `streamable http sessions are capped, and one left idle expires and makes room`() = runBlocking {
        // The SDK has expired idle sessions and capped open ones since 0.16.0; this checks that the
        // limits given to buildHttpRuntime are the ones it applies. The SDK looks for idle sessions
        // every min(timeout, 5 s), so one second idle is gone within about two.
        val base = start(tokenConfig, sessionIdleTimeout = 1.seconds, maxSessions = 1)
        suspend fun post(body: String, session: String? = null) = http.post("$base$STREAMABLE_HTTP_PATH") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            session?.let { header("Mcp-Session-Id", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val first = post(initialize)
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val session = first.headers["Mcp-Session-Id"]!!
        post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""", session).bodyAsText()

        assertEquals(HttpStatusCode.ServiceUnavailable, post(initialize).status, "a second session is over the cap")

        delay(3_500)
        val ping = """{"jsonrpc":"2.0","id":2,"method":"ping"}"""
        assertEquals(HttpStatusCode.NotFound, post(ping, session).status, "the idle session has expired")
        assertEquals(HttpStatusCode.OK, post(initialize).status, "and its place is free again")
    }

    @Test
    fun `a legacy session ends when its client disconnects`() = runBlocking {
        // On CIO a handler that only waits is not told its client has gone, unless the call is set to
        // be cancelled on close. Without that, the session below stayed open, a whole server with every
        // tool, until the server restarted: even failed writes to its dead stream did not end it. A
        // notification is the probe because it
        // writes nothing to the stream: the session answers 202 while it exists and 404 once removed.
        val base = start(tokenConfig)
        val notification = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        suspend fun notify(path: String, session: String) = http.post("$base$path?sessionId=$session") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(notification)
        }.status
        for (path in listOf(LEGACY_SSE_PATH, DEPRECATED_ROOT_SSE_PATH)) {
            val stream = HttpClient(OkHttp) { expectSuccess = false }
            val session = try {
                withTimeout(10_000) {
                    stream.prepareGet("$base$path") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                        header(HttpHeaders.Accept, "text/event-stream")
                    }.execute { response ->
                        val channel = response.bodyAsChannel()
                        var id: String? = null
                        while (id == null) {
                            val line = channel.readLine() ?: break
                            id = Regex("sessionId=([0-9a-fA-F-]+)").find(line)?.groupValues?.get(1)
                        }
                        assertNotNull(id, "the endpoint event names the session")
                        assertEquals(HttpStatusCode.Accepted, notify(path, id), "the session is open over $path")
                        id
                    } // leaving execute, and closing the client below, drops the connection
                }
            } finally {
                stream.close()
            }
            val gone = withTimeoutOrNull(10_000) {
                while (notify(path, session) != HttpStatusCode.NotFound) delay(100)
                true
            }
            assertEquals(true, gone, "the session over $path ended with its connection")
        }
    }

    @Test
    fun `a legacy message with no session, or someone else's guess at one, goes nowhere`() = runBlocking {
        // The legacy transport addresses a session by an id in the query string. A message for a
        // session that does not exist must not reach any server, and says nothing about the others.
        val base = start(tokenConfig)
        for (path in listOf(LEGACY_SSE_PATH, DEPRECATED_ROOT_SSE_PATH)) {
            val noSession = http.post("$base$path") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(initialize)
            }
            assertEquals(HttpStatusCode.BadRequest, noSession.status, path)

            val guessed = http.post("$base$path?sessionId=00000000-0000-0000-0000-000000000000") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(initialize)
            }
            assertEquals(HttpStatusCode.NotFound, guessed.status, path)
        }
    }

    @Test
    fun `the startup log names the paths`() {
        start(tokenConfig)
        for (path in listOf(STREAMABLE_HTTP_PATH, LEGACY_SSE_PATH)) assertTrue(path in startupLog, startupLog)
        assertTrue("deprecated" in startupLog)
    }

    @Test
    fun `the update notice reaches a streamable http client`() = runBlocking {
        // A server-initiated message travels on a stream the CLIENT opens, just after `initialized`.
        // Sent the instant `initialized` arrives it has nowhere to go; hence the grace period.
        val available = UpdateChecker.Result(updateAvailable = true, currentVersion = "0.3.1", latestVersion = "9.9.9")
        val base = start(tokenConfig.copy(autoUpdateDisabled = true), notifyGraceMillis = 1_500, update = available)
        val client = authenticatedClient()
        try {
            val received = CompletableDeferred<LoggingMessageNotification>()
            val mcp = Client(Implementation("notice-test", "0"))
            mcp.setNotificationHandler<LoggingMessageNotification>(Method.Defined.NotificationsMessage) { n ->
                received.complete(n)
                CompletableDeferred(Unit)
            }
            withTimeout(20_000) { mcp.connect(StreamableHttpClientTransport(client, "$base$STREAMABLE_HTTP_PATH")) }

            val notice = withTimeoutOrNull(15_000) { received.await() }
            assertTrue(notice != null, "the update notice never arrived over streamable http")
            assertEquals("9.9.9", notice.params.data.jsonObject.getValue("latest_version").jsonPrimitive.content)
            mcp.close()
        } finally {
            client.close()
        }
    }

    /**
     * Drive Streamable HTTP by hand so the moment the client opens its event stream is under the
     * test's control: initialize, say `initialized`, wait [openStreamAfterMillis], THEN open the GET
     * stream and report whether the update notice turns up on it.
     */
    private suspend fun noticeArrives(base: String, openStreamAfterMillis: Long, waitMillis: Long = 4_000): Boolean {
        fun io.ktor.client.request.HttpRequestBuilder.mcpHeaders(session: String? = null) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            session?.let { header("Mcp-Session-Id", it) }
        }
        val init = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders()
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        val session = init.headers["Mcp-Session-Id"]!!
        init.bodyAsText()
        http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(session)
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        }.bodyAsText()

        delay(openStreamAfterMillis)

        return withTimeoutOrNull(waitMillis) {
            http.prepareGet("$base$STREAMABLE_HTTP_PATH") { mcpHeaders(session) }.execute { response ->
                val channel = response.bodyAsChannel()
                var found = false
                while (!found) {
                    val line = channel.readLine() ?: break
                    if ("latest_version" in line) found = true
                }
                found
            }
        } ?: false
    }

    private val available = UpdateChecker.Result(updateAvailable = true, currentVersion = "0.3.1", latestVersion = "9.9.9")

    @Test
    fun `a notice sent before the client opens its stream is lost, which is what the grace period is for`() = runBlocking {
        // Measured against SDK 0.15.0 and again on 0.16.0, not assumed: a server-initiated message with no open stream to
        // travel on is DROPPED, not queued. The SDK's own Kotlin client happens to open its stream
        // fast enough to win that race; a client that takes 700 ms does not.
        //
        // If this starts failing because the notice ARRIVES, the SDK has begun queueing, and
        // HTTP_NOTIFY_GRACE_MILLIS can be deleted.
        val base = start(tokenConfig.copy(autoUpdateDisabled = true), notifyGraceMillis = 0, update = available)
        assertFalse(noticeArrives(base, openStreamAfterMillis = 700))
    }

    @Test
    fun `within the grace period a client that opens its stream late still gets the notice`() = runBlocking {
        // 3 s of grace against a client that takes 500 ms: 2.5 s of slack for a loaded machine.
        val base = start(tokenConfig.copy(autoUpdateDisabled = true), notifyGraceMillis = 3_000, update = available)
        assertTrue(noticeArrives(base, openStreamAfterMillis = 500, waitMillis = 8_000))
    }

    @Test
    fun `the production grace period is long enough to matter and short enough not to be noticed`() {
        assertTrue(HTTP_NOTIFY_GRACE_MILLIS in 1_000L..5_000L, "was $HTTP_NOTIFY_GRACE_MILLIS")
    }

    @Test
    fun `a runtime built without naming a grace period uses the production one`() {
        // Every other test here passes its own value, so a default of 0 - the very bug the grace
        // period fixes - would go unnoticed without this.
        val client = Rapid7Client(config, MockEngine { respond("{}", HttpStatusCode.OK) })
        val realErr = System.err
        System.setErr(PrintStream(ByteArrayOutputStream(), true, "UTF-8"))
        val built = try {
            buildHttpRuntime(client, config, "127.0.0.1", 0, startCheck = { null })
        } finally {
            System.setErr(realErr)
        }
        try {
            assertEquals(HTTP_NOTIFY_GRACE_MILLIS, built.notifyGraceMillis)
        } finally {
            built.shutdown()
        }
    }

    @Test
    fun `behind a trusted proxy, one client's wrong tokens do not lock out the others`() = runBlocking {
        // Every request arrives from the proxy. Keyed on the peer alone, about 20 wrong tokens a minute
        // from anyone who can reach the proxy kept every client, valid token and all, on 429.
        val base = start(tokenConfig.copy(httpTrustedProxies = listOf("127.0.0.1")))
        val guesser = HttpHeaders.XForwardedFor to "203.0.113.1"
        repeat(HttpSecurity.DEFAULT_MAX_AUTH_FAILURES) {
            assertEquals(HttpStatusCode.Unauthorized, status(base, guesser, HttpHeaders.Authorization to "Bearer guess-$it"))
        }
        val auth = HttpHeaders.Authorization to "Bearer $token"
        assertEquals(HttpStatusCode.TooManyRequests, status(base, guesser, auth), "the guesser is locked out")
        assertEquals(HttpStatusCode.OK, status(base, HttpHeaders.XForwardedFor to "203.0.113.2", auth), "and nobody else is")
    }

    @Test
    fun `behind a proxy nobody listed, the lockout is the proxy's, as documented`() = runBlocking {
        // Forwarding headers are anyone's to write, so without the setting they are never believed: a
        // guesser could otherwise give itself a fresh budget with every request.
        val base = start(tokenConfig)
        repeat(HttpSecurity.DEFAULT_MAX_AUTH_FAILURES) {
            status(base, HttpHeaders.XForwardedFor to "203.0.113.$it", HttpHeaders.Authorization to "Bearer guess-$it")
        }
        assertEquals(
            HttpStatusCode.TooManyRequests,
            status(base, HttpHeaders.XForwardedFor to "203.0.113.200", HttpHeaders.Authorization to "Bearer $token"),
        )
    }

    @Test
    fun `with no token, a request relayed by a proxy is refused on every path`() = runBlocking {
        val base = start(config)
        for (path in listOf(STREAMABLE_HTTP_PATH, LEGACY_SSE_PATH, DEPRECATED_ROOT_SSE_PATH)) {
            assertEquals(HttpStatusCode.Forbidden, status("$base$path", HttpHeaders.XForwardedFor to "203.0.113.7"), path)
        }
        assertTrue("proxy" in startupLog, "the warning says so: $startupLog")
    }

    @Test
    fun `legacy sse streams are capped, across both paths, and a closed one makes room`() = runBlocking {
        // Each stream holds a whole server with every tool. The cap given for Streamable HTTP used to
        // stop at Streamable HTTP; these streams had no limit at all.
        val base = start(tokenConfig, maxSessions = 1)
        val auth = HttpHeaders.Authorization to "Bearer $token"
        val stream = HttpClient(OkHttp) { expectSuccess = false }
        try {
            withTimeout(10_000) {
                stream.prepareGet("$base$LEGACY_SSE_PATH") {
                    header(auth.first, auth.second)
                    header(HttpHeaders.Accept, "text/event-stream")
                }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    val channel = response.bodyAsChannel()
                    var line: String? = ""
                    while (line != null && "sessionId=" !in line) line = channel.readLine()
                    assertNotNull(line, "the endpoint event names the session, so the session exists now")
                    assertEquals(HttpStatusCode.ServiceUnavailable, status("$base$LEGACY_SSE_PATH", auth))
                    assertEquals(HttpStatusCode.ServiceUnavailable, status("$base$DEPRECATED_ROOT_SSE_PATH", auth), "one budget for both paths")
                    // Streamable HTTP has its own budget, and the legacy one does not spend it.
                    val streamable = http.post("$base$STREAMABLE_HTTP_PATH") {
                        header(auth.first, auth.second)
                        header(HttpHeaders.Accept, "application/json, text/event-stream")
                        contentType(ContentType.Application.Json)
                        setBody(initialize)
                    }
                    assertEquals(HttpStatusCode.OK, streamable.status, streamable.bodyAsText())
                }
            }
        } finally {
            stream.close()
        }
        val admitted = withTimeoutOrNull(10_000) {
            while (status("$base$DEPRECATED_ROOT_SSE_PATH", auth) != HttpStatusCode.OK) delay(100)
            true
        }
        assertEquals(true, admitted, "the closed stream's place is free again")
    }

    @Test
    fun `localhost is bound as 127_0_0_1, never resolved`() = runBlocking {
        val base = start(tokenConfig, host = "localhost")
        assertEquals("127.0.0.1", runtime!!.bindHost)
        assertEquals("127.0.0.1", runtime!!.engine.engine.resolvedConnectors().first().host)
        assertEquals(HttpStatusCode.OK, status(base, HttpHeaders.Authorization to "Bearer $token"))
    }

    @Test
    fun `the paths are a public contract`() {
        // Client configurations, the README and other people's scripts name these literally. A test
        // that only ever uses the constants would follow a rename without a murmur.
        assertEquals("/mcp", STREAMABLE_HTTP_PATH)
        assertEquals("/sse", LEGACY_SSE_PATH)
        assertEquals("/", DEPRECATED_ROOT_SSE_PATH)
    }

    @Test
    fun `an allow-listed browser origin works on every path, not just past the guard`() = runBlocking {
        // The SDK's transports carry their own Host/Origin check, localhost-only and on by default.
        // Left on, it answers 403 to an origin the operator explicitly allowed — after the guard and
        // CORS have both said yes. That is how INSIGHTIDR_HTTP_ALLOWED_ORIGINS came never to work.
        val base = start(tokenConfig.copy(httpAllowedOrigins = listOf("https://ui.example")))
        val viaBrowser = http.post("$base$STREAMABLE_HTTP_PATH") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Origin, "https://ui.example")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.OK, viaBrowser.status, viaBrowser.bodyAsText())
        assertEquals("https://ui.example", viaBrowser.headers[HttpHeaders.AccessControlAllowOrigin])

        for (path in listOf(LEGACY_SSE_PATH, DEPRECATED_ROOT_SSE_PATH)) {
            val auth = HttpHeaders.Authorization to "Bearer $token"
            assertEquals(HttpStatusCode.OK, status("$base$path", auth, HttpHeaders.Origin to "https://ui.example"), path)
            assertEquals(HttpStatusCode.Forbidden, status("$base$path", auth, HttpHeaders.Origin to "https://evil.example"), path)
        }
    }
}
