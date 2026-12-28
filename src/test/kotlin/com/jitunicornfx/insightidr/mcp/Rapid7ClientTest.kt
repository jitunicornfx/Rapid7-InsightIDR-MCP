package com.jitunicornfx.insightidr.mcp

import com.jitunicornfx.insightidr.mcp.testutil.parseEnvelope
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.engine.okhttp.OkHttpEngine
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Rapid7ClientTest {

    private val config = Config(
        apiKey = "secret-key",
        region = Region.US,
        baseUrl = "https://us.api.insight.rapid7.com",
        requestTimeoutMillis = 60_000,
    )

    private fun jsonEngine(status: HttpStatusCode, body: String, contentType: String = "application/json") =
        MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, contentType)) }

    @Test
    fun `get attaches auth header and expands query, parsing a 2xx response`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, """{"ok":true}""")
        val client = Rapid7Client(config, engine)

        val resp = client.request(
            HttpMethod.Get,
            "/idr/v2/investigations",
            query = mapOf("a" to listOf("1"), "b" to listOf("2", "3")),
        )

        val req = engine.requestHistory.last()
        assertEquals("GET", req.method.value)
        assertEquals("/idr/v2/investigations", req.url.encodedPath)
        assertEquals("https://us.api.insight.rapid7.com", "${req.url.protocol.name}://${req.url.host}")
        assertEquals("secret-key", req.headers["X-Api-Key"])
        assertEquals("1", req.url.parameters["a"])
        assertEquals(listOf("2", "3"), req.url.parameters.getAll("b"))

        assertEquals(200, resp.status)
        assertTrue(resp.ok)
        assertEquals("""{"ok":true}""", resp.body)
        assertTrue(resp.contentType?.contains("application/json") == true)
        client.close()
    }

    @Test
    fun `post sends a compact json body with json content type`() = runBlocking {
        var sentBody: String? = null
        var sentType: String? = null
        val engine = MockEngine { request ->
            sentBody = (request.body as? TextContent)?.text
            sentType = request.body.contentType?.toString()
            respond("{}", HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = Rapid7Client(config, engine)

        val resp = client.request(HttpMethod.Post, "/x", jsonBody = buildJsonObject { put("k", "v") })

        assertEquals(201, resp.status)
        assertTrue(resp.ok)
        assertEquals("""{"k":"v"}""", sentBody)
        assertTrue(sentType?.contains("application/json") == true)
        client.close()
    }

    @Test
    fun `raw body is sent with the provided content type`() = runBlocking {
        var sentBody: String? = null
        var sentType: String? = null
        val engine = MockEngine { request ->
            sentBody = (request.body as? TextContent)?.text
            sentType = request.body.contentType?.toString()
            respond("ok", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/plain"))
        }
        val client = Rapid7Client(config, engine)

        client.request(HttpMethod.Post, "/z", rawBody = "1.2.3.4\n5.6.7.8", rawContentType = ContentType.Text.CSV)

        assertEquals("1.2.3.4\n5.6.7.8", sentBody)
        assertTrue(sentType?.contains("text/csv") == true)
        client.close()
    }

    @Test
    fun `non-2xx responses are surfaced with ok=false`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.InternalServerError, "boom", contentType = "text/plain")
        val client = Rapid7Client(config, engine)

        val resp = client.request(HttpMethod.Get, "/e")

        assertEquals(500, resp.status)
        assertFalse(resp.ok)
        assertEquals("boom", resp.body)
        client.close()
    }

    @Test
    fun `client constructs with the default OkHttp engine`() {
        // Exercises the production (engine == null) branch without making a network call. OkHttp on
        // purpose: build.gradle.kts records CIO's NIO self-pipe failing on locked-down Windows/EDR
        // hosts, and the replay and redirect tests below are about OkHttp's behaviour specifically.
        val client = Rapid7Client(config)
        assertTrue(client.engineForTest is OkHttpEngine, "production engine: ${client.engineForTest::class}")
        client.close()
    }

    // ---------------------------------------------------------------------
    // Redirects. Every request carries X-Api-Key, and Ktor's HttpRedirect strips only Authorization
    // on a cross-host hop, so a followed 3xx would hand the key to whatever host Location names.
    // ---------------------------------------------------------------------

    @Test
    fun `a redirect is returned to the caller, never followed, on every api base`() = runBlocking {
        val engine = MockEngine { request ->
            check(request.url.host != "attacker.example") { "the X-Api-Key was sent to the Location host" }
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://attacker.example/x"))
        }
        val client = Rapid7Client(config, engine)
        val hosts = mapOf(
            Rapid7Client.ApiBase.IDR_V2 to "us.api.insight.rapid7.com",
            Rapid7Client.ApiBase.IDR_V1 to "us.api.insight.rapid7.com",
            Rapid7Client.ApiBase.LOG_SEARCH to "us.rest.logs.insight.rapid7.com",
        )
        for ((base, host) in hosts) {
            val before = engine.requestHistory.size
            val response = client.request(HttpMethod.Get, "/x", base = base)
            assertEquals(302, response.status, "$base")
            assertFalse(response.ok)
            assertEquals(before + 1, engine.requestHistory.size, "exactly one request for $base")
            assertEquals(host, engine.requestHistory.last().url.host)
        }
        val followed = client.requestAbsolute("https://us.rest.logs.insight.rapid7.com/query/cont-1")
        assertEquals(302, followed.status)
        assertEquals(hosts.size + 1, engine.requestHistory.size)
        client.close()
    }

    @Test
    fun `the real OkHttp engine does not follow a redirect either`() = runBlocking {
        // MockEngine sits below Ktor's redirect plugin and above OkHttp's own redirect handling, so
        // only a real socket shows the OkHttp half: Ktor's OkHttpConfig default turns it off.
        RawServer { _, seen -> if (seen.path == "/leak") ok() else raw("302 Found", "Location: /leak\r\n") }.use { server ->
            Rapid7Client(config.copy(baseUrl = server.baseUrl)).use { client ->
                val response = client.request(HttpMethod.Get, "/idr/v2/x")
                assertEquals(302, response.status)
                assertEquals(listOf("/idr/v2/x"), server.seen.map { it.path })
            }
        }
    }

    // ---------------------------------------------------------------------
    // Replays. OkHttp retries on its own, and a retried POST is a second investigation, comment or
    // threat while the tool reports one. Against the real engine, because MockEngine never retries.
    // Each case sent the request twice before ReplayGuard (measured 2026-12-28, OkHttp 5.5.1).
    // ---------------------------------------------------------------------

    @Test
    fun `a write dropped after it reached the server on a reused connection is not sent again`() = runBlocking {
        // A GET first, so the POST goes out on a pooled keep-alive connection; the server reads the
        // whole POST and then drops the connection without answering.
        RawServer { _, seen ->
            when {
                seen.method == "GET" -> ok()
                seen.ordinal == 0 -> null
                else -> raw("201 Created")
            }
        }.use { server ->
            Rapid7Client(config.copy(baseUrl = server.baseUrl)).use { client ->
                assertTrue(client.request(HttpMethod.Get, "/idr/v2/x").ok)
                assertFails { client.request(HttpMethod.Post, "/idr/v2/investigations", jsonBody = buildJsonObject { put("title", "t") }) }
                assertEquals(1, server.seen.count { it.method == "POST" }, "sent once, and the caller told it failed")
            }
        }
    }

    @Test
    fun `a GET on a dropped reused connection is still retried, which is harmless`() = runBlocking {
        RawServer { index, _ -> if (index == 1) null else ok() }.use { server ->
            Rapid7Client(config.copy(baseUrl = server.baseUrl)).use { client ->
                assertTrue(client.request(HttpMethod.Get, "/idr/v2/a").ok)
                assertTrue(client.request(HttpMethod.Get, "/idr/v2/b").ok, "the stale-connection retry is kept for reads")
                assertEquals(3, server.seen.size)
            }
        }
    }

    @Test
    fun `a 408 is handed back rather than re-sent, for every writing method`() = runBlocking {
        RawServer { _, seen -> if (seen.ordinal == 0) raw("408 Request Timeout") else raw("201 Created") }.use { server ->
            Rapid7Client(config.copy(baseUrl = server.baseUrl)).use { client ->
                for (method in listOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch, HttpMethod.Delete)) {
                    val body = if (method == HttpMethod.Delete) null else buildJsonObject { put("k", "v") }
                    val response = client.request(method, "/idr/v2/x", jsonBody = body)
                    assertEquals(408, response.status, method.value)
                    assertEquals(1, server.seen.count { it.method == method.value }, "${method.value} sent once")
                }
            }
        }
    }

    @Test
    fun `a 503 asking for an immediate retry is handed back rather than re-sent`() = runBlocking {
        // OkHttp re-sends on 503 + Retry-After: 0 even with retryOnConnectionFailure off.
        RawServer { _, seen -> if (seen.ordinal == 0) raw("503 Service Unavailable", "Retry-After: 0\r\n") else raw("201 Created") }.use { server ->
            Rapid7Client(config.copy(baseUrl = server.baseUrl)).use { client ->
                val response = client.request(HttpMethod.Post, "/idr/v2/comments", rawBody = "note", rawContentType = ContentType.Text.Plain)
                assertEquals(503, response.status)
                assertEquals(1, server.seen.size)
            }
        }
    }

    @Test
    fun `v1 base routes requests to the api insight host, not the log search host`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, "{}")
        val client = Rapid7Client(config, engine)
        client.requestV1(HttpMethod.Get, "/idr/v1/investigations")
        val req = engine.requestHistory.last()
        assertEquals("us.api.insight.rapid7.com", req.url.host)
        assertEquals("/idr/v1/investigations", req.url.encodedPath)
        assertEquals("secret-key", req.headers["X-Api-Key"])
        client.close()
    }

    @Test
    fun `log search base routes requests to the rest logs host per the spec`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, "{}")
        val client = Rapid7Client(config, engine)
        client.request(HttpMethod.Get, "/query/logs/abc", base = Rapid7Client.ApiBase.LOG_SEARCH)
        val req = engine.requestHistory.last()
        assertEquals("us.rest.logs.insight.rapid7.com", req.url.host)
        assertEquals("/query/logs/abc", req.url.encodedPath)
        assertEquals("secret-key", req.headers["X-Api-Key"])
        client.close()
    }

    @Test
    fun `requestAbsolute follows rapid7 URLs and attaches auth`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, """{"events":[]}""")
        val client = Rapid7Client(config, engine)
        val resp = client.requestAbsolute("https://us.rest.logs.insight.rapid7.com/query/cont-1")
        assertTrue(resp.ok)
        assertEquals("secret-key", engine.requestHistory.last().headers["X-Api-Key"])
        client.close()
    }

    @Test
    fun `a response larger than the limit is cut off while it streams, and says so`() = runBlocking {
        // No Content-Length: nothing announces the size, as with a chunked log download.
        val endless = ByteArray(5_000_000) { 'x'.code.toByte() }
        val engine = MockEngine { respond(io.ktor.utils.io.ByteReadChannel(endless), HttpStatusCode.OK) }
        val client = Rapid7Client(config, engine, maxResponseBytes = 100_000)

        val response = client.request(HttpMethod.Get, "/download/logs/lk1", base = Rapid7Client.ApiBase.LOG_SEARCH)

        assertTrue(response.ok)
        assertEquals(100_000, response.body.length, "exactly the limit, not the 5 MB that was on offer")
        assertTrue("cut off" in response.serverNote.orEmpty(), "and the model is told: ${response.serverNote}")
        client.close()
    }

    @Test
    fun `a download cut off at the read limit is not called JSON, which nobody read it as`() = runBlocking {
        // logsearch_download_log_data and download_attachment are shown as text and never read as JSON.
        // In 0.4.2 the note said what was shown "is not complete JSON" of both.
        val entries = "2026-10-13T00:00:00Z entry\n".repeat(10_000).toByteArray()
        val engine = MockEngine {
            respond(io.ktor.utils.io.ByteReadChannel(entries), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/octet-stream"))
        }
        val client = Rapid7Client(config, engine, maxResponseBytes = 100_000)

        val response = client.request(HttpMethod.Get, "/download/logs/lk1", base = Rapid7Client.ApiBase.LOG_SEARCH, accept = "*/*")
        val after = parseEnvelope(response.toToolText(ResultBudget(), rawText = true)).after

        assertTrue("cut off" in after, "precondition: cut off, and said to be: $after")
        assertFalse("JSON" in after, after)
        client.close()
    }

    @Test
    fun `a response within the limit is returned whole, with nothing to say about it`() = runBlocking {
        val client = Rapid7Client(config, jsonEngine(HttpStatusCode.OK, """{"ok":true}"""), maxResponseBytes = 100_000)
        val response = client.request(HttpMethod.Get, "/idr/v2/investigations")
        assertEquals("""{"ok":true}""", response.body)
        assertEquals(null, response.serverNote)

        // Exactly at the limit is not over it.
        val exact = Rapid7Client(config, jsonEngine(HttpStatusCode.OK, "y".repeat(100_000)), maxResponseBytes = 100_000)
        val atLimit = exact.request(HttpMethod.Get, "/x")
        assertEquals(100_000, atLimit.body.length)
        assertEquals(null, atLimit.serverNote)
        client.close()
        exact.close()
    }

    @Test
    fun `a client cannot be built around an api key that would be quoted in an error`() {
        // Ktor and OkHttp both reject such a header with an exception that repeats its value.
        for (bad in listOf("s3cr3t-0123456789\n", "s3cr3t 0123456789", "s3cr3t-0123456789\u00E9", "")) {
            val refusal = kotlin.test.assertFailsWith<IllegalArgumentException> { Rapid7Client(config.copy(apiKey = bad)) }
            assertFalse("s3cr3t" in refusal.message.orEmpty() || "0123456789" in refusal.message.orEmpty(), "the key must not be repeated")
        }
    }

    @Test
    fun `a malformed Content-Type header does not cost the caller the response`() = runBlocking {
        // Ktor throws BadContentTypeFormatException for this, quoting the header in its message.
        val client = Rapid7Client(config, jsonEngine(HttpStatusCode.OK, """{"ok":true}""", contentType = "not a media type"))

        val response = client.request(HttpMethod.Get, "/idr/v2/investigations")

        assertTrue(response.ok)
        assertEquals("""{"ok":true}""", response.body)
        assertEquals(null, response.contentType, "unparseable, so unknown — never the raw header")
        client.close()
    }

    @Test
    fun `requestAbsolute refuses non-rapid7 URLs`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, "{}")
        val client = Rapid7Client(config, engine)
        val refusal = kotlin.test.assertFailsWith<IllegalArgumentException> {
            client.requestAbsolute("https://evil.example.com/steal")
        }
        // This message reaches the model as server-authored error text; the URL is often API-provided.
        assertFalse("evil.example.com" in refusal.message.orEmpty(), "the refused URL must not be repeated")
        assertEquals(0, engine.requestHistory.size, "no request must be sent to a disallowed host")
        client.close()
    }

    @Test
    fun `follow-url allow-list validates the origin, not a URL prefix`() {
        val client = Rapid7Client(config)
        try {
            // Legitimate hosts over HTTPS.
            assertTrue(client.isAllowedFollowUrl("https://us.api.insight.rapid7.com/x"))
            assertTrue(client.isAllowedFollowUrl("https://us.rest.logs.insight.rapid7.com/query/1"))
            assertTrue(client.isAllowedFollowUrl("https://US.API.Insight.Rapid7.com:443/x"), "case and an explicit 443")

            // Being under rapid7.com is not enough. next_link is model-supplied, so every name under
            // that domain would otherwise be somewhere a prompt injection could send the API key.
            assertFalse(client.isAllowedFollowUrl("https://anything.rapid7.com/x"))
            assertFalse(client.isAllowedFollowUrl("https://rapid7.com/x"))
            assertFalse(client.isAllowedFollowUrl("https://forgotten-cname.api.insight.rapid7.com/x"))
            assertFalse(client.isAllowedFollowUrl("https://us.evil.insight.rapid7.com/x"))
            // Ends with a canonical host name, but is a different label: a suffix match would pass it.
            assertFalse(client.isAllowedFollowUrl("https://evilus.api.insight.rapid7.com/x"))
            assertFalse(client.isAllowedFollowUrl("https://us.api.insight.rapid7.com.rapid7.com/x"))
            // Another region's hosts are real, but nothing this tenant is served from.
            assertFalse(client.isAllowedFollowUrl("https://eu.api.insight.rapid7.com/x"))
            // The right host on the wrong port is a different service.
            assertFalse(client.isAllowedFollowUrl("https://us.api.insight.rapid7.com:8443/x"))
            // Userinfo on the right host: refused rather than reasoned about.
            assertFalse(client.isAllowedFollowUrl("https://user:pw@us.api.insight.rapid7.com/x"))

            // Prefix-confusion: a foreign host that merely starts with a base URL string.
            assertFalse(client.isAllowedFollowUrl("https://us.api.insight.rapid7.com.evil.com/steal"))
            // Userinfo trick: real host is evil.com.
            assertFalse(client.isAllowedFollowUrl("https://us.api.insight.rapid7.com@evil.com/steal"))
            // Look-alikes.
            assertFalse(client.isAllowedFollowUrl("https://rapid7.com.evil.com/x"))
            assertFalse(client.isAllowedFollowUrl("https://notrapid7.com/x"))
            // Scheme downgrade to a real Rapid7 host must be refused (no cleartext key egress).
            assertFalse(client.isAllowedFollowUrl("http://us.api.insight.rapid7.com/x"))
            assertFalse(client.isAllowedFollowUrl("http://evil.com/x"))
            // Non-HTTP(S) schemes and unparseable input.
            assertFalse(client.isAllowedFollowUrl("file:///etc/passwd"))
            assertFalse(client.isAllowedFollowUrl("not a url"))
        } finally {
            client.close()
        }
    }

    @Test
    fun `a configured base is followed exactly, whatever it is`() {
        // The override exists for local testing, so http and an odd port have to keep working —
        // but only for the origin the operator actually configured.
        val local = Rapid7Client(config.copy(baseUrl = "http://localhost:8080", logSearchBaseUrl = "https://eu.rest.logs.insight.rapid7.com"))
        try {
            assertTrue(local.isAllowedFollowUrl("http://localhost:8080/idr/v2/x"))
            assertFalse(local.isAllowedFollowUrl("http://localhost:9090/x"), "same host, different port")
            assertFalse(local.isAllowedFollowUrl("https://localhost:8080/x"), "same host and port, different scheme")
            assertTrue(local.isAllowedFollowUrl("https://eu.rest.logs.insight.rapid7.com/query/1"), "a configured base in another region")
            assertFalse(local.isAllowedFollowUrl("https://eu.api.insight.rapid7.com/x"), "but not that region's other host")
            // Not a configured base here, so only the canonical-host rule can admit it — in any case.
            assertTrue(local.isAllowedFollowUrl("https://us.rest.logs.insight.rapid7.com/query/1"))
            assertTrue(local.isAllowedFollowUrl("https://US.Rest.Logs.Insight.Rapid7.COM/query/1"))
        } finally {
            local.close()
        }
    }

    @Test
    fun `requestAbsolute does not leak the api key to a prefix-confusion host`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, "{}")
        val client = Rapid7Client(config, engine)
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            client.requestAbsolute("https://us.api.insight.rapid7.com.attacker.example/exfil")
        }
        assertEquals(0, engine.requestHistory.size, "the X-Api-Key must never reach the attacker host")
        client.close()
    }

    @Test
    fun `uploadFile posts multipart and sanitizes the filename`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, """{"rrn":"att1"}""")
        val client = Rapid7Client(config, engine)

        // Filename contains characters that must not reach the quoted Content-Disposition filename.
        val resp = client.uploadFile(
            "/idr/v1/attachments",
            fileName = "e\"vi\r\nl.txt",
            bytes = "evidence".toByteArray(),
        )

        val req = engine.requestHistory.last()
        assertEquals("POST", req.method.value)
        assertEquals("/idr/v1/attachments", req.url.encodedPath)
        assertEquals("secret-key", req.headers["X-Api-Key"])
        assertTrue(resp.ok)
        assertEquals("""filename="e_vi__l.txt"""", sentFilename(req.body.toByteArray()))
        client.close()
    }

    @Test
    fun `an upload name cannot end or bend the quoted filename`() = runBlocking {
        val engine = jsonEngine(HttpStatusCode.OK, """{"rrn":"att1"}""")
        val client = Rapid7Client(config, engine)
        val cases = mapOf(
            // A trailing backslash would escape the closing quote for a parser that reads quoted-pairs.
            "report\\" to "report_",
            "a\\\"b" to "a__b",
            "nul\u0000del\u007Fnel\u0085tab\t.txt" to "nul_del_nel_tab_.txt",
            // Nothing else is touched: RFC 7578 lets the filename carry UTF-8.
            "évidence ü.txt" to "évidence ü.txt",
            "   " to "attachment",
        )
        for ((given, expected) in cases) {
            client.uploadFile("/idr/v1/attachments", fileName = given, bytes = byteArrayOf(1))
            assertEquals("""filename="$expected"""", sentFilename(engine.requestHistory.last().body.toByteArray()), given)
        }
        client.close()
    }

    // ---------------------------------------------------------------------
    // Responses read at once, across the process.
    // ---------------------------------------------------------------------

    @Test
    fun `a response is cut off when other responses already hold the process's share, and says why`() = runBlocking {
        val memory = ResponseMemory(limitBytes = 1_000)
        val client = Rapid7Client(config, jsonEngine(HttpStatusCode.OK, "z".repeat(500)), responseMemory = memory)

        // Another response, still being read, holds 900 of the 1,000 bytes.
        assertTrue(memory.tryReserve(900))
        val crowded = client.request(HttpMethod.Get, "/download/logs/lk1", base = Rapid7Client.ApiBase.LOG_SEARCH)
        assertTrue(crowded.body.length < 500, "cut off, not read whole: ${crowded.body.length}")
        assertTrue("already holding" in crowded.serverNote.orEmpty(), "${crowded.serverNote}")
        assertEquals(900, memory.heldBytes, "what this response reserved is given back")

        // Once the other one is done, the same response is read whole, with nothing to say.
        memory.release(900)
        val alone = client.request(HttpMethod.Get, "/download/logs/lk1", base = Rapid7Client.ApiBase.LOG_SEARCH)
        assertEquals(500, alone.body.length)
        assertEquals(null, alone.serverNote)
        assertEquals(0, memory.heldBytes)
        client.close()
    }

    @Test
    fun `a write cut off by the process share is never advised to be sent again`() = runBlocking {
        // A POST that has already been answered 201: trying it again would make a second investigation.
        val memory = ResponseMemory(limitBytes = 100)
        val client = Rapid7Client(config, jsonEngine(HttpStatusCode.Created, """{"rrn":"rrn:x"}"""), responseMemory = memory)
        assertTrue(memory.tryReserve(100), "another response holds all of it")
        val write = client.request(HttpMethod.Post, "/idr/v2/investigations", jsonBody = buildJsonObject { put("title", "t") })
        assertEquals(201, write.status)
        val note = write.serverNote.orEmpty()
        assertTrue("already holding" in note, note)
        assertTrue("sent as POST and answered with status 201" in note, note)
        assertTrue("Do not send it again" in note, note)
        assertFalse("Try again once other requests have finished" in note, note)
        memory.release(100)
        client.close()
    }

    @Test
    fun `the process share never cuts a single response short of its own limit`() {
        assertTrue(ResponseMemory.PROCESS.limitBytes >= Rapid7Client.DEFAULT_MAX_RESPONSE_BYTES)
        val memory = ResponseMemory(limitBytes = 10)
        assertTrue(memory.tryReserve(10))
        assertFalse(memory.tryReserve(1), "past the limit is refused")
        assertEquals(10, memory.heldBytes, "and a refusal reserves nothing")
    }

    /** The `filename=...` parameter of the multipart body's Content-Disposition line. */
    private fun sentFilename(body: ByteArray): String {
        val disposition = String(body, Charsets.UTF_8).lineSequence()
            .first { it.startsWith("Content-Disposition", ignoreCase = true) }
        return disposition.substringAfter("; filename=").let { "filename=$it" }.trimEnd('\r')
    }

    private fun ok() = raw("200 OK")

    /** A raw HTTP/1.1 response: [status] line, any [headers] (each ending CRLF), a JSON body, keep-alive. */
    private fun raw(status: String, headers: String = "", body: String = "{}") =
        "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n$headers\r\n$body"
}

/** One request as [RawServer] read it. [ordinal] counts earlier requests with the same method. */
private data class Seen(val method: String, val path: String, val ordinal: Int)

/**
 * A raw HTTP/1.1 server on loopback, so the REAL OkHttp engine can be watched doing what MockEngine
 * never does: reuse a keep-alive connection, and retry on its own. [answer] is given each request
 * (its index among all requests, and what was read, body included) and returns the raw response to
 * write, or null to drop the connection once the request has been read in full.
 */
private class RawServer(private val answer: (Int, Seen) -> String?) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())
    val baseUrl = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val connection = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { connection.use { serve(it) } }
            }
        }
    }

    private fun serve(connection: Socket) {
        val input = BufferedInputStream(connection.getInputStream())
        val output = connection.getOutputStream()
        while (true) {
            val requestLine = readLine(input) ?: return
            var length = 0
            while (true) {
                val header = readLine(input) ?: return
                if (header.isEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
            }
            input.readNBytes(length)
            val (method, path) = requestLine.split(' ')
            val (index, request) = synchronized(seen) {
                val request = Seen(method, path, seen.count { it.method == method })
                seen.add(request)
                seen.size - 1 to request
            }
            val response = answer(index, request) ?: return
            output.write(response.toByteArray())
            output.flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return null
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            line.append(c.toChar())
        }
    }

    override fun close() = socket.close()
}
