package com.jitunicornfx.insightidr.mcp

import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.MissingApplicationPluginException
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.plugin
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.method
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sse.sse
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.SseServerTransport
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * The legacy HTTP+SSE transport (GET [path] opens the event stream, POST [path]?sessionId=… carries
 * client messages), mounted so that it works for every client.
 *
 * The SDK's own `Route.mcp(path)` announces a *relative* endpoint (`?sessionId=…`). Browsers and the
 * TypeScript SDK resolve that against the stream URL (→ `/sse?sessionId=…`), but the Kotlin SDK client
 * resolves it against the stream URL's parent (→ `/?sessionId=…`), which 404s. Announcing the absolute
 * path removes the ambiguity. Otherwise this mirrors the SDK helper: one [Server] per connection, a
 * session map keyed by the transport's session id, entries removed when the server closes.
 *
 * The connection is held open by a handler that only waits, and on CIO a handler that only waits is not
 * told that its client has gone: up to 0.4.5 a disconnected client's session, a whole [Server] with
 * every tool registered, stayed until the server restarted - a failed write to the dead stream did not
 * end it either (measured 2026-11-16: 60 answers written to it, each failing, and the session still
 * took messages). As the SDK's own helper does since 0.16.0, the GET installs [HttpRequestLifecycle]
 * with `cancelCallOnClose`, so the engine cancels the call when the client disconnects; the session is
 * then removed and its [Server] closed. Only the GET: [path] may be the routing root, whose other
 * handlers must not be cancelled that way.
 *
 * Each open stream holds a whole [Server] with every tool registered, so the number open at once is
 * capped by [sessionLimit], one [Semaphore] shared by every mount (both paths draw on the same
 * budget). A GET over the cap is answered 503 before any [Server] is built and before the event
 * stream starts; the permit is returned when the stream ends, however it ends. Since 0.4.6 a legacy
 * session lasts only as long as its connection, so holding N sessions already takes N open sockets;
 * the cap bounds what those sockets can make this process hold.
 *
 * Requires the Ktor `SSE` plugin to be installed (done by `mcpStreamableHttp`, which is therefore
 * called first).
 *
 * The SDK deprecated [SseServerTransport] in 0.16.0 in favour of Streamable HTTP, at WARNING, and 0.17.0
 * leaves it unchanged (same source, same level; checked 2026-12-28). It still works, and clients
 * configured for `/sse` and `/` still depend on it, so it stays until those paths are retired. Hence the
 * `@Suppress("DEPRECATION")` below: deliberate, and on this one function, which exists only to host the
 * deprecated transport, so that a deprecation anywhere else in the project still warns.
 *
 * Ported from the InsightVM server. Unlike the SDK's `mcp {}` it applies no Host/Origin check of its
 * own — [installTransportSecurity] has already made those checks, ahead of routing, with knowledge of
 * the allow-list and the bind address that the SDK's localhost-only check does not have.
 */
@Suppress("DEPRECATION")
fun Route.legacySseTransport(
    path: String,
    maxRequestBodySize: Long = HttpSecurity.DEFAULT_MAX_BODY_BYTES,
    sessionLimit: Semaphore,
    newServer: () -> Server,
) {
    val transports = ConcurrentHashMap<String, SseServerTransport>()

    route(path) {
        method(HttpMethod.Get) {
            installCancelCallOnClose()
            install(LegacySseAdmission) { limit = sessionLimit }
            sse {
                val transport = SseServerTransport(path, this, maxRequestBodySize)
                transports[transport.sessionId] = transport
                val server = newServer()
                server.onClose { transports.remove(transport.sessionId) }
                try {
                    server.createSession(transport)
                    awaitCancellation()
                } finally {
                    transports.remove(transport.sessionId)
                    // Without its stream the session can no longer answer anything.
                    withContext(NonCancellable) { runCatching { server.close() } }
                }
            }
        }
    }

    post(path) {
        val sessionId = call.request.queryParameters["sessionId"]
        if (sessionId == null) {
            call.respond(HttpStatusCode.BadRequest, "sessionId query parameter is not provided")
            return@post
        }
        val transport = transports[sessionId]
        if (transport == null) {
            call.respond(HttpStatusCode.NotFound, "Session not found")
            return@post
        }
        transport.handlePostMessage(call)
    }
}

/** Configuration of [LegacySseAdmission]. */
class LegacySseAdmissionConfig {
    /** The permits; set by [legacySseTransport]. */
    var limit: Semaphore = Semaphore(0)
}

/**
 * Admits a legacy stream only while [LegacySseAdmissionConfig.limit] has a permit, holding it for as
 * long as the GET is being handled; see [legacySseTransport].
 *
 * A wrapper around the handler rather than a check inside it: inside `sse {}` the 200 and the event
 * stream's headers have already gone out, too late for a 503. The SSE handler writes its stream from
 * inside `respond`, so the handler, and the [proceed][io.ktor.util.pipeline.PipelineContext.proceed]
 * around it, return only when the stream ends; HttpRuntimeTest shows a second stream refused while the
 * first is open and admitted once it has closed.
 */
private val LegacySseAdmission = createRouteScopedPlugin("LegacySseAdmission", ::LegacySseAdmissionConfig) {
    on(AdmitWithin(pluginConfig.limit), Unit)
}

private class AdmitWithin(private val limit: Semaphore) : Hook<Unit> {
    override fun install(pipeline: ApplicationCallPipeline, handler: Unit) {
        val permits = limit
        pipeline.intercept(ApplicationCallPipeline.Call) {
            if (!permits.tryAcquire()) {
                call.respond(HttpStatusCode.ServiceUnavailable, "Too many open sessions.")
                return@intercept finish()
            }
            try {
                proceed()
            } finally {
                permits.release()
            }
        }
    }
}

/**
 * Has the engine cancel a call once its client disconnects (CIO and Netty support this). One already
 * installed on this route, a parent route or the application is kept as it is. Mirrors the SDK's
 * private helper of the same name.
 */
private fun Route.installCancelCallOnClose() {
    try {
        plugin(HttpRequestLifecycle)
    } catch (_: MissingApplicationPluginException) {
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
    }
}
