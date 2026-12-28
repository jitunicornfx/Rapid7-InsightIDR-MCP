package com.jitunicornfx.insightidr.mcp

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpTransportSecurityTest {

    private fun app(security: HttpSecurity, block: suspend (io.ktor.client.HttpClient) -> Unit) = testApplication {
        application {
            installTransportSecurity(security)
            routing {
                get("/mcp") { call.respondText("ok") }
                post("/mcp") { call.respondText("posted") }
            }
        }
        block(client)
    }

    private val loopbackNoToken = HttpSecurity("127.0.0.1", 3072, token = null, allowedOrigins = emptyList())
    private val loopbackToken = loopbackNoToken.copy(token = "s3cret-token")

    @Test
    fun `loopback without token allows plain local requests`() = app(loopbackNoToken) { c ->
        val r = c.get("/mcp") { header(HttpHeaders.Host, "localhost:3072") }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("ok", r.bodyAsText())
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "127.0.0.1") }.status)
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "[::1]:3072") }.status)
    }

    @Test
    fun `foreign Host header is rejected on loopback binds (DNS rebinding)`() = app(loopbackNoToken) { c ->
        val r = c.get("/mcp") { header(HttpHeaders.Host, "attacker.example:3072") }
        assertEquals(421, r.status.value)
    }

    @Test
    fun `Host header is not enforced on non-loopback binds`() = app(HttpSecurity("0.0.0.0", 3072, token = "t", allowedOrigins = emptyList())) { c ->
        val r = c.get("/mcp") {
            header(HttpHeaders.Host, "idr-mcp.corp.example:3072")
            header(HttpHeaders.Authorization, "Bearer t")
        }
        assertEquals(HttpStatusCode.OK, r.status)
    }

    @Test
    fun `browser origins are refused unless allow-listed`() = app(loopbackNoToken.copy(allowedOrigins = listOf("https://app.example:443", "*"))) { c ->
        assertEquals(HttpStatusCode.Forbidden, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "https://evil.example") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "null") }.status)
        assertEquals(HttpStatusCode.Forbidden, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "ftp://app.example") }.status)
        val ok = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "https://app.example") }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertEquals("https://app.example", ok.headers[HttpHeaders.AccessControlAllowOrigin])
        val exposed = ok.headers[HttpHeaders.AccessControlExposeHeaders].orEmpty().lowercase()
        assertTrue("mcp-session-id" in exposed && "www-authenticate" in exposed && "retry-after" in exposed, exposed)
        // An allow-listed origin's host is also an acceptable Host header value.
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "app.example") }.status)
    }

    @Test
    fun `cors preflight works for allowed origins and skips the bearer check`() = app(loopbackToken.copy(allowedOrigins = listOf("http://localhost:5173"))) { c ->
        val r = c.options("/mcp") {
            header(HttpHeaders.Host, "localhost:3072")
            header(HttpHeaders.Origin, "http://localhost:5173")
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            header(HttpHeaders.AccessControlRequestHeaders, "Authorization, Mcp-Session-Id")
        }
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("http://localhost:5173", r.headers[HttpHeaders.AccessControlAllowOrigin])
        assertTrue(r.headers[HttpHeaders.AccessControlAllowHeaders]!!.contains("Mcp-Session-Id", ignoreCase = true))
        // Without an Origin, OPTIONS is an ordinary request and still needs the token.
        assertEquals(HttpStatusCode.Unauthorized, c.options("/mcp") { header(HttpHeaders.Host, "localhost") }.status)
    }

    /**
     * Pins what a preflight may advertise, as a property rather than an exact string.
     *
     * Ktor 3.6.0 (KTOR-2912) began adding the CORS-safelisted methods GET/POST/HEAD to
     * Access-Control-Allow-Methods by default. That is benign here — browsers never preflight those —
     * but it showed that a dependency bump can change this header with no test noticing. This fails
     * if any future version advertises a method the transport does not serve, and it checks the half
     * that matters most: an origin that is NOT allow-listed gets no CORS grant at all.
     */
    @Test
    fun `cors advertises only the methods the transport serves, and nothing to unlisted origins`() =
        app(loopbackToken.copy(allowedOrigins = listOf("http://localhost:5173"))) { c ->
            val allowed = c.options("/mcp") {
                header(HttpHeaders.Host, "localhost:3072")
                header(HttpHeaders.Origin, "http://localhost:5173")
                header(HttpHeaders.AccessControlRequestMethod, "DELETE")
            }
            val methods = allowed.headers[HttpHeaders.AccessControlAllowMethods].orEmpty()
                .split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
            assertTrue("DELETE" in methods, "session teardown must stay reachable: $methods")
            val served = setOf("GET", "POST", "DELETE", "OPTIONS", "HEAD")
            assertTrue(methods.all { it in served }, "preflight advertised methods the transport does not serve: ${methods - served}")
            for (verb in listOf("PUT", "PATCH", "TRACE", "CONNECT")) assertFalse(verb in methods, "$verb must never be advertised")
            assertNull(allowed.headers[HttpHeaders.AccessControlAllowCredentials], "credentialed CORS is never granted")

            val unlisted = c.options("/mcp") {
                header(HttpHeaders.Host, "localhost:3072")
                header(HttpHeaders.Origin, "https://evil.example")
                header(HttpHeaders.AccessControlRequestMethod, "POST")
            }
            assertNull(unlisted.headers[HttpHeaders.AccessControlAllowOrigin], "an unlisted origin must get no CORS grant")
            assertNull(unlisted.headers[HttpHeaders.AccessControlAllowMethods])
        }

    @Test
    fun `bearer token is required and compared exactly`() = app(loopbackToken) { c ->
        val missing = c.get("/mcp") { header(HttpHeaders.Host, "localhost") }
        assertEquals(HttpStatusCode.Unauthorized, missing.status)
        assertTrue(missing.headers[HttpHeaders.WWWAuthenticate]!!.startsWith("Bearer"))
        assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer wrong") }.status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer s3cret-token-longer") }.status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Basic czNjcmV0LXRva2Vu") }.status)
        assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer") }.status)
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "bearer s3cret-token") }.status)
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer   s3cret-token") }.status)
    }

    @Test
    fun `repeated bad tokens are throttled per client`() = app(loopbackToken.copy(maxAuthFailures = 3)) { c ->
        repeat(3) {
            assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer nope") }.status)
        }
        // Even the correct token is refused once the budget is spent — the limiter runs before the compare.
        val blocked = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer s3cret-token") }
        assertEquals(HttpStatusCode.TooManyRequests, blocked.status)
        assertEquals("60", blocked.headers[HttpHeaders.RetryAfter])
    }

    @Test
    fun `auth failure limiter windows, resets on success and bounds memory`() {
        var now = 1_000L
        val l = AuthFailureLimiter(maxFailures = 2, windowMillis = 100, clock = { now }, maxTrackedClients = 2)
        assertFalse(l.isBlocked("a"))
        l.recordFailure("a"); assertFalse(l.isBlocked("a"))
        l.recordFailure("a"); assertTrue(l.isBlocked("a"))
        now += 100
        assertFalse(l.isBlocked("a")) // window expired
        l.recordFailure("a"); l.recordFailure("a"); assertTrue(l.isBlocked("a"))
        l.recordSuccess("a"); assertFalse(l.isBlocked("a"))
        // Capacity: the oldest tracked client is evicted when a new one arrives.
        l.recordFailure("a"); l.recordFailure("a"); l.recordFailure("b"); l.recordFailure("b"); l.recordFailure("c")
        assertFalse(l.isBlocked("a"))
        assertTrue(l.isBlocked("b"))
        // A stale entry is replaced rather than incremented.
        now += 100
        l.recordFailure("b"); assertFalse(l.isBlocked("b"))
    }

    @Test
    fun `oversized declared bodies are refused`() = app(loopbackNoToken.copy(maxBodyBytes = 10)) { c ->
        val r = c.post("/mcp") {
            header(HttpHeaders.Host, "localhost")
            contentType(ContentType.Application.Json)
            setBody("{\"a\":\"0123456789abcdef\"}")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, r.status)
        val small = c.post("/mcp") { header(HttpHeaders.Host, "localhost"); contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.OK, small.status)
        assertTrue(c.delete("/mcp") { header(HttpHeaders.Host, "localhost") }.status.value in setOf(404, 405))
    }

    @Test
    fun `origin normalisation`() {
        assertEquals("https://app.example", normalizeOrigin("HTTPS://App.Example:443/"))
        assertEquals("http://app.example", normalizeOrigin("http://app.example:80"))
        assertEquals("http://app.example:8080", normalizeOrigin("http://app.example:8080"))
        assertNull(normalizeOrigin("*"))
        assertNull(normalizeOrigin("null"))
        assertNull(normalizeOrigin(""))
        assertNull(normalizeOrigin("app.example"))
        assertNull(normalizeOrigin("https://app.example/path"))
        assertNull(normalizeOrigin("https://user@app.example"))
        assertNull(normalizeOrigin("https://app.example?x"))
        assertNull(normalizeOrigin("https://"))
    }

    @Test
    fun `helpers`() {
        assertEquals("localhost", hostPart("localhost:3072"))
        assertEquals("[::1]", hostPart("[::1]:3072"))
        assertEquals("abc", bearerToken("Bearer abc"))
        assertNull(bearerToken("Token abc"))
        assertNull(bearerToken("Bearer"))
        assertNull(bearerToken("Bearer "))
        assertTrue(constantTimeEquals("a", "a"))
        assertFalse(constantTimeEquals("a", "b"))
        assertFalse(constantTimeEquals("a", "ab"))
    }

    @Test
    fun `an allow-listed Origin does not excuse a missing token`() =
        app(loopbackToken.copy(allowedOrigins = listOf("https://ui.example"))) { c ->
            // Only a PREFLIGHT goes unauthenticated, because a browser cannot attach credentials to
            // one. If any request carrying an Origin were exempt, the header — which any non-browser
            // client can simply type — would be a skeleton key for the whole server.
            val forged = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "https://ui.example") }
            assertEquals(HttpStatusCode.Unauthorized, forged.status)
            val forgedPost = c.post("/mcp") {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "https://ui.example")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Unauthorized, forgedPost.status)

            val genuine = c.get("/mcp") {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "https://ui.example")
                header(HttpHeaders.Authorization, "Bearer s3cret-token")
            }
            assertEquals(HttpStatusCode.OK, genuine.status)
        }

    @Test
    fun `the guard refuses an unlisted origin itself, before credentials are even looked at`() =
        app(loopbackToken.copy(allowedOrigins = listOf("https://ui.example"))) { c ->
            // Ktor's CORS plugin also answers 403 to an unlisted origin, which would hide the loss of
            // this check. The body and the ordering are what only the guard produces: it answers
            // before the bearer check, so an unlisted origin with NO token is 403, not 401.
            val refused = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "https://evil.example") }
            assertEquals(HttpStatusCode.Forbidden, refused.status)
            assertEquals("Origin not allowed.", refused.bodyAsText())
        }

    @Test
    fun `requests that present no credential do not spend the lockout budget`() = app(loopbackToken.copy(maxAuthFailures = 3)) { c ->
        // A web page cannot attach an Authorization header to a cross-site request, but it can fire
        // as many credential-less ones as it likes: `new Image().src = "http://127.0.0.1:3001/"` sends
        // no Origin (so the origin check does not apply) and the right Host. If those counted, any
        // page the analyst opened could lock them out of their own server, a minute at a time.
        repeat(25) {
            assertEquals(HttpStatusCode.Unauthorized, c.get("/mcp") { header(HttpHeaders.Host, "127.0.0.1:3072") }.status)
        }
        val owner = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer s3cret-token") }
        assertEquals(HttpStatusCode.OK, owner.status, "the real user must not have been locked out")

        // Guessing still costs: a PRESENTED token that is wrong is what the budget is for.
        repeat(3) {
            c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer guess-$it") }
        }
        val afterGuessing = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Authorization, "Bearer s3cret-token") }
        assertEquals(HttpStatusCode.TooManyRequests, afterGuessing.status)
    }

    @Test
    fun `only a real preflight is excused the token, not any OPTIONS that names an origin`() =
        app(loopbackToken.copy(allowedOrigins = listOf("http://localhost:5173"))) { c ->
            // A preflight always carries Access-Control-Request-Method; that header is what makes the
            // CORS plugin answer it. Without it CORS steps aside, and the request would go on to the
            // MCP routes having skipped authentication.
            val notAPreflight = c.options("/mcp") {
                header(HttpHeaders.Host, "localhost:5173")
                header(HttpHeaders.Origin, "http://localhost:5173")
            }
            assertEquals(HttpStatusCode.Unauthorized, notAPreflight.status)

            val preflight = c.options("/mcp") {
                header(HttpHeaders.Host, "localhost:3072")
                header(HttpHeaders.Origin, "http://localhost:5173")
                header(HttpHeaders.AccessControlRequestMethod, "POST")
            }
            assertEquals(HttpStatusCode.OK, preflight.status)
        }

    @Test
    fun `loopback is decided from the literal address, never from DNS`() {
        for (local in listOf("127.0.0.1", "127.5.5.5", "localhost", "LOCALHOST", "::1", "[::1]", " 127.0.0.1 ")) {
            assertTrue(isLoopback(local), local)
        }
        for (notLocal in listOf("0.0.0.0", "10.0.0.5", "::", "192.168.1.10", "127.0.0.256", "127.0.0", "1127.0.0.1")) {
            assertFalse(isLoopback(notLocal), notLocal)
        }
        // This decides whether the server may run with NO authentication. A name that merely resolves
        // to loopback proves nothing: a hosts-file entry, or a resolver someone else controls, would
        // otherwise switch the bearer token off for a server bound to a public name.
        for (name in listOf("localhost.example.com", "127.0.0.1.evil.example", "my-laptop", "loopback")) {
            assertFalse(isLoopback(name), "$name must not be resolved")
        }
    }

    @Test
    fun `the guard's own refusals reach an allow-listed browser, with the header that explains them`() =
        app(loopbackToken.copy(allowedOrigins = listOf("https://ui.example"), maxAuthFailures = 1, maxBodyBytes = 10)) { c ->
            // The CORS plugin runs after the guard, so it never sees a request the guard has finished.
            // Without CORS headers of its own, a refusal is an opaque network error to the page: it
            // cannot tell an expired token, or a throttle, from a server that is down.
            fun io.ktor.client.statement.HttpResponse.exposed() =
                headers[HttpHeaders.AccessControlExposeHeaders].orEmpty().split(',').map { it.trim().lowercase() }
            val ui = HttpHeaders.Origin to "https://ui.example"

            val unauthorized = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(ui.first, ui.second); header(HttpHeaders.Authorization, "Bearer wrong") }
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
            // Exactly one value, from the guard: a later Ktor that also ran CORS after a finished call
            // would add a second, which browsers reject. A single-value read would not see it.
            assertEquals(listOf("https://ui.example"), unauthorized.headers.getAll(HttpHeaders.AccessControlAllowOrigin))
            assertTrue("www-authenticate" in unauthorized.exposed(), unauthorized.headers.toString())
            assertTrue(unauthorized.headers.getAll(HttpHeaders.Vary).orEmpty().any { "origin" in it.lowercase() })

            val throttled = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(ui.first, ui.second); header(HttpHeaders.Authorization, "Bearer s3cret-token") }
            assertEquals(HttpStatusCode.TooManyRequests, throttled.status)
            assertEquals(listOf("https://ui.example"), throttled.headers.getAll(HttpHeaders.AccessControlAllowOrigin))
            assertTrue("retry-after" in throttled.exposed(), throttled.headers.toString())

            // An origin that is not allow-listed still gets nothing at all.
            val evil = c.get("/mcp") { header(HttpHeaders.Host, "localhost"); header(HttpHeaders.Origin, "https://evil.example") }
            assertEquals(HttpStatusCode.Forbidden, evil.status)
            assertNull(evil.headers[HttpHeaders.AccessControlAllowOrigin])
            // Nor does a request with no Origin, which no browser made.
            assertNull(c.get("/mcp") { header(HttpHeaders.Host, "localhost") }.headers[HttpHeaders.AccessControlAllowOrigin])
        }

    @Test
    fun `an oversized body refused to an allow-listed browser carries CORS headers too`() =
        app(loopbackNoToken.copy(allowedOrigins = listOf("https://ui.example"), maxBodyBytes = 10)) { c ->
            val r = c.post("/mcp") {
                header(HttpHeaders.Host, "localhost")
                header(HttpHeaders.Origin, "https://ui.example")
                contentType(ContentType.Application.Json)
                setBody("{\"a\":\"0123456789abcdef\"}")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, r.status)
            assertEquals(listOf("https://ui.example"), r.headers.getAll(HttpHeaders.AccessControlAllowOrigin))
        }

    @Test
    fun `with no token, a request a proxy relayed is refused`() = app(loopbackNoToken) { c ->
        // The README's remote setup is a proxy in front of a 127.0.0.1 bind, the proxy sending Host
        // 127.0.0.1. With the token forgotten, everything that can reach the proxy would get every tool.
        for (relayed in listOf(HttpHeaders.XForwardedFor to "203.0.113.7", HttpHeaders.Forwarded to "for=203.0.113.7", "X-Real-IP" to "203.0.113.7")) {
            val r = c.get("/mcp") { header(HttpHeaders.Host, "127.0.0.1:3072"); header(relayed.first, relayed.second) }
            assertEquals(HttpStatusCode.Forbidden, r.status, relayed.first)
            assertTrue(Config.ENV_HTTP_TOKEN in r.bodyAsText(), "say what to set")
        }
        assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "127.0.0.1:3072") }.status, "a local client is unaffected")
    }

    @Test
    fun `with a token, a relayed request is served like any other`() = app(loopbackToken) { c ->
        val r = c.get("/mcp") {
            header(HttpHeaders.Host, "127.0.0.1")
            header(HttpHeaders.XForwardedFor, "203.0.113.7")
            header(HttpHeaders.Authorization, "Bearer s3cret-token")
        }
        assertEquals(HttpStatusCode.OK, r.status)
    }

    @Test
    fun `the lockout key is the peer, unless the peer is a trusted proxy`() {
        val proxy = setOf("127.0.0.1")
        // No trusted proxy: forwarding headers are anyone's to write, so they are never read.
        assertEquals("127.0.0.1", limiterKey("127.0.0.1", listOf("203.0.113.1"), emptySet()))
        assertEquals("198.51.100.9", limiterKey("198.51.100.9", listOf("203.0.113.1"), proxy), "a peer that is not the proxy")
        // Behind the proxy, the hop it appended: the right-most one.
        assertEquals("203.0.113.1", limiterKey("127.0.0.1", listOf("203.0.113.1"), proxy))
        assertEquals("203.0.113.1", limiterKey("127.0.0.1", listOf("10.9.9.9, 203.0.113.1"), proxy), "what the client wrote is to the left")
        assertEquals("203.0.113.1", limiterKey("127.0.0.1", listOf("10.9.9.9", "203.0.113.1"), proxy), "repeated header lines are one list")
        // A chain of trusted proxies is walked past.
        assertEquals("203.0.113.1", limiterKey("127.0.0.1", listOf("203.0.113.1, 10.0.0.2"), setOf("127.0.0.1", "10.0.0.2")))
        // Ports some proxies add, and IPv6, in canonical form.
        assertEquals("203.0.113.1", limiterKey("127.0.0.1", listOf("203.0.113.1:5678"), proxy))
        assertEquals("2001:db8:0:0:0:0:0:1", limiterKey("127.0.0.1", listOf("[2001:db8::1]:443"), proxy))
        assertEquals("2001:db8:0:0:0:0:0:1", limiterKey("127.0.0.1", listOf("2001:DB8::1"), proxy))
        assertEquals("203.0.113.1", limiterKey("0:0:0:0:0:0:0:1", listOf("203.0.113.1"), setOf("0:0:0:0:0:0:0:1")), "the peer is compared canonically")
        // Nothing usable: the proxy's own, shared, key. Never a name, never DNS.
        assertEquals("127.0.0.1", limiterKey("127.0.0.1", emptyList(), proxy))
        assertEquals("127.0.0.1", limiterKey("127.0.0.1", listOf("unknown"), proxy))
        assertEquals("127.0.0.1", limiterKey("127.0.0.1", listOf("client.example"), proxy))
        assertEquals("127.0.0.1", limiterKey("127.0.0.1", listOf("127.0.0.1"), proxy), "only proxies in the chain")
        // A peer that is not an address literal (the test engine's) is used as it is.
        assertEquals("localhost", limiterKey("localhost", listOf("203.0.113.1"), proxy))
    }

    @Test
    fun `address literals are canonicalised without DNS`() {
        assertEquals("127.0.0.1", canonicalIpLiteral(" 127.0.0.1 "))
        assertEquals("10.0.0.1", canonicalIpLiteral("010.000.000.001"))
        assertEquals("0:0:0:0:0:0:0:1", canonicalIpLiteral("::1"))
        assertEquals("0:0:0:0:0:0:0:1", canonicalIpLiteral("[0:0:0:0:0:0:0:1]"))
        assertEquals("fe80:0:0:0:0:0:0:1", canonicalIpLiteral("fe80::1%eth0"))
        for (notALiteral in listOf("", "localhost", "example.com", "1.2.3", "1.2.3.4.5", "256.1.1.1", "1.2.3.-4", "abc:def", "::g", "1.2.3.4/8")) {
            assertNull(canonicalIpLiteral(notALiteral), notALiteral)
        }
        assertEquals("[0:0:0:0:0:0:0:1]", canonicalHost("[::1]"))
        assertEquals("[0:0:0:0:0:0:0:1]", canonicalHost("0:0:0:0:0:0:0:1"))
        assertEquals("app.example", canonicalHost("App.Example"))
    }

    @Test
    fun `an IPv6 loopback bind accepts its own Host however it is spelt`() =
        app(loopbackNoToken.copy(bindHost = "0:0:0:0:0:0:0:1")) { c ->
            // The bind host used to be compared as typed, unbracketed, so this bind refused every client.
            assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "[0:0:0:0:0:0:0:1]:3072") }.status)
            assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "[::1]:3072") }.status)
            assertEquals(421, c.get("/mcp") { header(HttpHeaders.Host, "[::2]:3072") }.status.value)
        }

    @Test
    fun `an IPv6 allow-listed origin's host is an acceptable Host`() =
        app(loopbackNoToken.copy(allowedOrigins = listOf("http://[fd00::5]:5173"))) { c ->
            // Its host was cut at the first colon, to "[", and so never matched.
            assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "[fd00::5]:3072") }.status)
            assertEquals(HttpStatusCode.OK, c.get("/mcp") { header(HttpHeaders.Host, "[fd00:0:0:0:0:0:0:5]") }.status)
            assertEquals(421, c.get("/mcp") { header(HttpHeaders.Host, "[fd00::6]:3072") }.status.value)
        }

    @Test
    fun `localhost is bound as the literal it was approved as`() {
        for (name in listOf("localhost", "LOCALHOST", " localhost ")) assertEquals("127.0.0.1", bindAddressFor(name), name)
        for (other in listOf("127.0.0.1", "::1", "0.0.0.0", "mcp.corp.example")) assertEquals(other, bindAddressFor(other))
    }

    @Test
    fun `the guard settings never print the token`() {
        val printed = loopbackToken.toString()
        assertFalse("s3cret-token" in printed, printed)
        assertTrue("***" in printed)
        assertTrue("unset" in loopbackNoToken.toString())
    }
}
