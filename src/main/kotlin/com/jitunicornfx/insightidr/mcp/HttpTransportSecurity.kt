package com.jitunicornfx.insightidr.mcp

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import java.net.InetAddress
import java.security.MessageDigest

/**
 * Settings for the `--http` transport's request guard.
 *
 * Ported from the InsightVM server, where it has been in service; the one deliberate difference is
 * [isLoopback], which here consults no DNS.
 */
data class HttpSecurity(
    /** Interface the server binds to; used for the `Host` header check and the token requirement. */
    val bindHost: String,
    val bindPort: Int,
    /** Shared secret expected as `Authorization: Bearer <token>`; null disables the check (loopback only). */
    val token: String?,
    /** Browser origins (`scheme://host[:port]`) allowed to make cross-origin requests. */
    val allowedOrigins: List<String>,
    /** Requests larger than this (by `Content-Length`) are refused with 413. */
    val maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    /** Failed bearer attempts allowed per client address per [authFailureWindowMillis] before 429s. */
    val maxAuthFailures: Int = DEFAULT_MAX_AUTH_FAILURES,
    val authFailureWindowMillis: Long = DEFAULT_AUTH_FAILURE_WINDOW_MILLIS,
    /**
     * Reverse proxies (IP address literals) whose `X-Forwarded-For` is believed when deciding which
     * client a failed bearer attempt counts against; see [limiterKey]. Empty, the default, believes
     * no forwarding header at all.
     */
    val trustedProxies: List<String> = emptyList(),
) {
    /** A data class would print the token. This one never does. */
    override fun toString(): String =
        "HttpSecurity(bindHost=$bindHost, bindPort=$bindPort, token=${if (token == null) "unset" else "***"}, " +
            "allowedOrigins=${allowedOrigins.size}, trustedProxies=${trustedProxies.size})"

    companion object {
        const val DEFAULT_MAX_BODY_BYTES = 4L * 1024 * 1024
        const val DEFAULT_MAX_AUTH_FAILURES = 20
        const val DEFAULT_AUTH_FAILURE_WINDOW_MILLIS = 60_000L
    }
}

/**
 * Sliding-window counter of failed authentication attempts per client address, so a weak bearer
 * token cannot be brute-forced at line rate. Memory is bounded: entries expire with the window and
 * the table is capped, evicting the oldest entry when full.
 */
internal class AuthFailureLimiter(
    private val maxFailures: Int,
    private val windowMillis: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTrackedClients: Int = 10_000,
) {
    private class Entry(var windowStart: Long, var failures: Int)

    private val entries = LinkedHashMap<String, Entry>()

    /** True when [client] has exhausted its budget and must be refused before credentials are even checked. */
    @Synchronized
    fun isBlocked(client: String): Boolean {
        val now = clock()
        val e = entries[client] ?: return false
        if (now - e.windowStart >= windowMillis) {
            entries.remove(client)
            return false
        }
        return e.failures >= maxFailures
    }

    @Synchronized
    fun recordFailure(client: String) {
        val now = clock()
        val e = entries[client]
        if (e == null || now - e.windowStart >= windowMillis) {
            if (e == null && entries.size >= maxTrackedClients) {
                entries.remove(entries.keys.first())
            }
            entries[client] = Entry(now, 1)
        } else {
            e.failures++
        }
    }

    @Synchronized
    fun recordSuccess(client: String) {
        entries.remove(client)
    }
}

/**
 * Hardening for the Streamable-HTTP/SSE transport. Installed before the MCP routes so every request
 * passes through it first:
 *
 *  1. **Host check** (loopback binds) — the `Host` header must name this server (bind address,
 *     `localhost`, a loopback address, or an allow-listed origin's host). Defeats DNS rebinding, where
 *     a malicious page resolves its own name to 127.0.0.1 and talks to the local server with a
 *     foreign `Host`. Address literals are compared in one canonical form ([canonicalHost]), so
 *     `[::1]` and `[0:0:0:0:0:0:0:1]` are the same host.
 *  2. **Origin check** — browsers always send `Origin` on cross-origin requests; unless the origin is
 *     allow-listed the request is refused with 403. Non-browser MCP clients send no `Origin`.
 *  3. **Relayed requests need a token** — with no token configured, a request carrying `Forwarded`,
 *     `X-Forwarded-For` or `X-Real-IP` is refused with 403: see the comment at the check.
 *  4. **Bearer token** — when configured, every request must carry the exact token; comparison is
 *     constant-time. Startup refuses to bind a non-loopback interface without a token.
 *  5. **Body size cap** — declared `Content-Length` above the limit is refused with 413.
 *  6. **Brute-force throttle** — after [HttpSecurity.maxAuthFailures] WRONG tokens from one client
 *     address within the window, further attempts get 429 until the window passes. A request that
 *     presents no token at all is refused but not counted: see the comment at the check. The client
 *     address is the TCP peer, unless that peer is one of [HttpSecurity.trustedProxies]; see
 *     [limiterKey]. Behind a proxy that is NOT listed, every client shares the proxy's one budget.
 *  7. **CORS** — default-deny; only the allow-listed origins get CORS headers. That includes the
 *     guard's own refusals (401, 429, 413, and the 403 of check 3) to an allow-listed origin, which
 *     the CORS plugin never sees: see [corsForRefusal].
 */
fun Application.installTransportSecurity(security: HttpSecurity) {
    val allowedOriginSet = security.allowedOrigins.mapNotNull { normalizeOrigin(it) }.toSet()
    val allowedHosts = buildSet {
        add(canonicalHost(security.bindHost))
        add("localhost")
        add(canonicalHost("127.0.0.1"))
        add(canonicalHost("[::1]"))
        // hostPart, not substringBefore(':'): an IPv6 origin host is itself full of colons.
        allowedOriginSet.forEach { origin -> add(canonicalHost(hostPart(origin.substringAfter("://")))) }
    }
    // Entries that are not address literals never match a peer, so they are dropped here; Config
    // refuses them at startup, so this only matters for a caller that skips Config.
    val trustedProxies = security.trustedProxies.mapNotNull(::canonicalIpLiteral).toSet()

    val enforceHost = isLoopback(security.bindHost)
    val limiter = AuthFailureLimiter(security.maxAuthFailures, security.authFailureWindowMillis)

    intercept(ApplicationCallPipeline.Plugins) {
        val request = call.request

        // DNS rebinding only matters for a loopback bind (the attack reaches a local server through the
        // victim's browser). On other interfaces the bearer token is mandatory and clients legitimately
        // use arbitrary host names, so the Host check is skipped there.
        val host = request.header(HttpHeaders.Host)?.trim()?.lowercase()
        if (enforceHost && (host == null || canonicalHost(hostPart(host)) !in allowedHosts)) {
            call.respondText("Host header not accepted by this server.", status = HttpStatusCode(421, "Misdirected Request"))
            return@intercept finish()
        }

        val origin = request.header(HttpHeaders.Origin)
        if (origin != null) {
            val normalized = normalizeOrigin(origin)
            if (normalized == null || normalized !in allowedOriginSet) {
                // Deliberately no CORS headers: this origin is exactly the one that may not read anything.
                call.respondText("Origin not allowed.", status = HttpStatusCode.Forbidden)
                return@intercept finish()
            }
        }
        // From here on, an Origin present at all is an allow-listed one.

        // With no token, this server trusts whoever can reach it, which is meant to be local processes
        // only. A forwarding header almost always means a proxy relayed the request from another
        // machine: the README's own remote setup is a TLS proxy in front of a 127.0.0.1 bind, and with
        // the token forgotten that would hand every tool to anyone who can reach the proxy, the Host
        // check passing because the proxy sends Host 127.0.0.1. A heuristic, not a proof: a proxy can
        // be set to send none of these headers, and an SSH tunnel sends none. It fails closed.
        if (security.token == null && FORWARDING_HEADERS.any { request.headers.contains(it) }) {
            call.corsForRefusal(origin)
            call.respondText(
                "This request was relayed by a proxy, and this server has no ${Config.ENV_HTTP_TOKEN}. " +
                    "Set one before serving it through a proxy.",
                status = HttpStatusCode.Forbidden,
            )
            return@intercept finish()
        }

        // A CORS preflight carries no credentials, so the CORS plugin is left to answer it (and it only
        // grants anything to an allow-listed origin). "Preflight" means exactly what that plugin means
        // by it: OPTIONS, an Origin, AND Access-Control-Request-Method. Without that last header the
        // plugin steps aside, and an OPTIONS excused the token would go on to the MCP routes
        // unauthenticated.
        val isPreflight = request.httpMethod == HttpMethod.Options &&
            request.header(HttpHeaders.Origin) != null &&
            request.header(HttpHeaders.AccessControlRequestMethod) != null

        security.token?.let { expected ->
            if (!isPreflight) {
                val client = limiterKey(
                    peer = request.origin.remoteAddress,
                    forwardedFor = request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty(),
                    trustedProxies = trustedProxies,
                )
                if (limiter.isBlocked(client)) {
                    call.corsForRefusal(origin, HttpHeaders.RetryAfter)
                    call.response.header(HttpHeaders.RetryAfter, (security.authFailureWindowMillis / 1000).toString())
                    call.respondText("Too many failed authentication attempts.", status = HttpStatusCode.TooManyRequests)
                    return@intercept finish()
                }
                val presented = request.header(HttpHeaders.Authorization)?.let(::bearerToken)
                if (presented == null || !constantTimeEquals(presented, expected)) {
                    // Only a token that was PRESENTED and wrong counts towards the lockout. Guessing
                    // needs a presented token, so nothing is lost; but a request with no credential
                    // is something any web page can make a browser send to 127.0.0.1 — no Origin on
                    // a no-cors GET, the right Host — and if those counted, any page the analyst
                    // opened could lock them out of their own server a minute at a time.
                    if (presented != null) limiter.recordFailure(client)
                    call.corsForRefusal(origin, HttpHeaders.WWWAuthenticate)
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"$SERVER_NAME\"")
                    call.respondText("Unauthorized.", status = HttpStatusCode.Unauthorized)
                    return@intercept finish()
                }
                limiter.recordSuccess(client)
            }
        }

        request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { length ->
            if (length > security.maxBodyBytes) {
                call.corsForRefusal(origin)
                call.respondText("Request body too large.", status = HttpStatusCode.PayloadTooLarge)
                return@intercept finish()
            }
        }
    }

    install(CORS) {
        // No anyHost(): the server fronts credentialed APIs, so only explicitly allow-listed browser
        // origins may call it. Non-browser MCP clients are unaffected.
        allowedOriginSet.forEach { origin ->
            val scheme = origin.substringBefore("://")
            val hostAndPort = origin.substringAfter("://")
            allowHost(hostAndPort, schemes = listOf(scheme))
        }
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("Mcp-Session-Id")
        allowHeader("MCP-Protocol-Version")
        allowHeader("Last-Event-ID")
        exposeHeader("Mcp-Session-Id")
        // Not CORS-safelisted, so script cannot read them unless exposed. The guard's own 401 and 429
        // expose them itself (see corsForRefusal); these cover any that reach the routes.
        exposeHeader(HttpHeaders.WWWAuthenticate)
        exposeHeader(HttpHeaders.RetryAfter)
        allowNonSimpleContentTypes = true
    }
}

/** Headers by which a proxy says it relayed a request. Their presence alone is what check 3 looks at. */
private val FORWARDING_HEADERS = listOf(HttpHeaders.Forwarded, HttpHeaders.XForwardedFor, "X-Real-IP")

/**
 * The CORS headers for one of the guard's own refusals, sent only to an allow-listed [origin] (the
 * guard has refused any other by the time this is called).
 *
 * The guard runs in the Plugins phase; Ktor's CORS plugin hooks the later Validators phase
 * (`onCallValidators`, read from the bytecode on 3.6.1), so a refusal the guard finishes never gets
 * CORS headers from it. HttpTransportSecurityTest is what checks this on the version in use: it
 * asserts the 401, 429 and 413 carry exactly one `Access-Control-Allow-Origin`, so a later Ktor that
 * added its own as well (two values, which browsers reject) would fail it. Without these the browser
 * turns a 401 or a 429 into an opaque network error, and a browser client cannot tell an expired
 * token, or a throttle, from a server that is down. [exposed] names the non-safelisted header the
 * refusal carries, so that script can read it.
 */
private fun io.ktor.server.application.ApplicationCall.corsForRefusal(origin: String?, vararg exposed: String) {
    if (origin == null) return
    response.header(HttpHeaders.AccessControlAllowOrigin, origin)
    response.header(HttpHeaders.Vary, HttpHeaders.Origin)
    if (exposed.isNotEmpty()) response.header(HttpHeaders.AccessControlExposeHeaders, exposed.joinToString(", "))
}

/**
 * The address a failed bearer attempt is counted against.
 *
 * Normally the TCP [peer]. Behind a reverse proxy that is the proxy, for every client, so one
 * client's wrong tokens would lock out all of them, valid tokens included: the lockout is checked
 * before the token is. When [peer] is one of [trustedProxies], the key is instead the right-most
 * `X-Forwarded-For` hop that is not itself a trusted proxy: the right-most entries are the ones the
 * trusted proxies appended, and anything to their left is whatever the client chose to send.
 *
 * Only `X-Forwarded-For` is read, not `Forwarded` or `X-Real-IP`. One header, so that a client can
 * never choose which of two the server believes. It follows that a listed proxy must set or append
 * `X-Forwarded-For`: one that passes the client's own header through untouched lets the client pick
 * its key, and the lockout no longer slows it. That costs the throttle, not the authentication; the
 * token's minimum length is what defeats guessing ([Config.MIN_HTTP_TOKEN_CHARS]).
 *
 * A hop that is not an address literal (`unknown`, an obfuscated name) ends the walk, and the peer's
 * own address is used: the shared, conservative key. So is a missing header. Nothing here consults DNS.
 */
internal fun limiterKey(peer: String, forwardedFor: List<String>, trustedProxies: Set<String>): String {
    val peerIp = canonicalIpLiteral(peer) ?: return peer
    if (peerIp !in trustedProxies) return peerIp
    val hops = forwardedFor.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
    for (hop in hops.asReversed()) {
        val ip = canonicalIpLiteral(forwardedHopAddress(hop)) ?: return peerIp
        if (ip !in trustedProxies) return ip
    }
    return peerIp
}

/** An `X-Forwarded-For` hop without the port some proxies add: `1.2.3.4:5678`, `[::1]:443`. */
private fun forwardedHopAddress(hop: String): String = when {
    hop.startsWith("[") -> hostPart(hop)
    hop.count { it == ':' } == 1 -> hop.substringBefore(':')
    else -> hop
}

/**
 * [text] as a canonical IP address literal (`127.0.0.1`, `0:0:0:0:0:0:0:1`), or null when it is not
 * one. Brackets and an IPv6 zone (`%eth0`) are dropped.
 *
 * Never DNS. IPv4 is parsed here, strictly: four decimal parts. IPv6 goes to [InetAddress] in
 * brackets, the form in which the JDK parses a literal or throws ("invalid IPv6 address literal",
 * checked 2026-12-28 on JDK 25), and never looks the text up as a name. (`InetAddress.ofLiteral`
 * would say so directly, but it is JDK 22 and this targets 21.)
 */
internal fun canonicalIpLiteral(text: String): String? {
    val bare = text.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    if (bare.isEmpty()) return null
    if (':' !in bare) {
        val parts = bare.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            part.toInt().takeIf { it in 0..255 } ?: return null
        }
        return octets.joinToString(".")
    }
    if (!bare.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
    return runCatching { InetAddress.getByName("[$bare]").hostAddress }.getOrNull()
}

/**
 * A `Host` value without its port, in the one form the Host check compares: an address literal
 * canonical (IPv6 bracketed), anything else lowercased.
 */
internal fun canonicalHost(host: String): String {
    val lowered = host.trim().lowercase()
    val ip = canonicalIpLiteral(lowered) ?: return lowered
    return if (':' in ip) "[$ip]" else ip
}

/**
 * The address to actually bind for `--host` [host]: `localhost` becomes the literal `127.0.0.1`.
 *
 * [isLoopback] approves `localhost` without DNS, but the engine binds a name by RESOLVING it, through
 * the hosts file and the resolver: the very things [isLoopback] refuses to trust. The JDK has no
 * special case for the name (measured 2026-12-28 on JDK 25: with `-Djdk.net.hosts.file` mapping
 * `localhost` to 10.1.2.3, `InetSocketAddress("localhost", 0)` was 10.1.2.3, not loopback), so such
 * an entry would put a server approved as local, possibly with no token, on that interface. Binding
 * the literal makes what is bound the thing that was approved.
 */
internal fun bindAddressFor(host: String): String =
    if (host.trim().equals("localhost", ignoreCase = true)) "127.0.0.1" else host

/** `scheme://host[:port]` lowercased with default ports stripped, or null if unparseable / wildcard. */
internal fun normalizeOrigin(origin: String): String? {
    val trimmed = origin.trim().lowercase().trimEnd('/')
    if (trimmed.isEmpty() || trimmed == "*" || trimmed == "null") return null
    val scheme = trimmed.substringBefore("://", missingDelimiterValue = "")
    if (scheme != "http" && scheme != "https") return null
    val rest = trimmed.substringAfter("://")
    if (rest.isEmpty() || rest.contains('/') || rest.contains('@') || rest.contains('?') || rest.contains('#')) return null
    val defaultPort = if (scheme == "https") ":443" else ":80"
    val hostPort = if (rest.endsWith(defaultPort)) rest.removeSuffix(defaultPort) else rest
    return "$scheme://$hostPort"
}

/** Strip the port from a `Host` header value, keeping IPv6 brackets intact. */
internal fun hostPart(host: String): String =
    if (host.startsWith("[")) host.substringBefore("]") + "]" else host.substringBefore(':')

internal fun bearerToken(header: String): String? {
    val parts = header.trim().split(Regex("\\s+"), limit = 2)
    if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
    return parts[1].takeIf { it.isNotEmpty() }
}

internal fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/**
 * True for `localhost` and for loopback ADDRESS LITERALS (`127.0.0.0/8`, `::1`), and for nothing else.
 *
 * Deliberately no DNS. This decides whether the server may run without a bearer token, and a name
 * that merely RESOLVES to loopback is not evidence of anything: a hosts-file entry, or a resolver
 * someone else controls, could make `--host public.example` look local and switch authentication
 * off. A bind address that is not literally loopback is treated as reachable from the network.
 * Nor is `localhost` resolved when the port is opened: the bind uses [bindAddressFor].
 */
internal fun isLoopback(host: String): Boolean {
    val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
    if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
    val octets = h.split('.')
    return octets.size == 4 && octets[0] == "127" && octets.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
}
