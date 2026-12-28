package com.jitunicornfx.insightidr.mcp

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.help
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.switch
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import java.io.File
import java.io.PrintStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private const val DEFAULT_HTTP_HOST = "127.0.0.1"
private const val DEFAULT_HTTP_PORT = 3001

/** Streamable HTTP, the current MCP transport: POST/GET/DELETE on one path, sessions by header. */
const val STREAMABLE_HTTP_PATH = "/mcp"

/** The older HTTP+SSE transport: GET opens the event stream, POST `?sessionId=` carries messages. */
const val LEGACY_SSE_PATH = "/sse"

/**
 * Where the legacy transport used to live, and the only URL 0.3.x clients know. Kept so that an
 * unattended self-update does not strand them, and to be removed in a later release; new
 * configurations should use [STREAMABLE_HTTP_PATH]. Remove together with its README note.
 */
const val DEPRECATED_ROOT_SSE_PATH = "/"

/**
 * How long to wait, after a client says `initialized`, before pushing it the update notice.
 *
 * Over Streamable HTTP a server-initiated message travels on a stream the CLIENT opens with a GET,
 * and clients open it just after `initialized`, not before. A notice sent the instant `initialized`
 * arrives therefore has nowhere to go and is dropped. This gives the client time to open the stream.
 * It remains best-effort: a client that never opens one never gets the push, which is why
 * `insightidr_server_info` — a request the client makes — is the authoritative answer.
 */
internal const val HTTP_NOTIFY_GRACE_MILLIS = 2_000L

/**
 * How long a Streamable HTTP session may sit idle before the SDK closes it; its id then answers 404 and
 * the client has to initialize again. The SDK's default is 30 minutes, which a person reading a long
 * investigation between tool calls easily exceeds. Expiry is still wanted — without it abandoned
 * sessions are never freed — so it is set to a working day rather than switched off.
 */
internal val HTTP_SESSION_IDLE_TIMEOUT: Duration = 8.hours

/**
 * The most Streamable HTTP sessions open at once; the SDK refuses more with 503. Each session holds a
 * whole [Server] with every tool registered, so the cap bounds what a flood of `initialize` requests
 * can hold. It is the SDK's default, kept large on purpose: a client that never ends its sessions
 * (one per run of a script, say) keeps each for [HTTP_SESSION_IDLE_TIMEOUT], and a small cap would
 * then refuse every client, interactive ones included, until the oldest expired. At 10,000 that
 * takes a new abandoned session more often than every 2.88 seconds, for eight hours on end.
 *
 * The legacy HTTP+SSE streams, on both of their paths together, are capped at the same number in a
 * budget of their own (see [legacySseTransport]); the SDK's count of Streamable HTTP sessions is
 * internal to it, so the two cannot share one. A legacy session ends with its connection, so that cap
 * is only ever reached by that many sockets held open at once.
 */
internal const val HTTP_MAX_SESSIONS = 10_000

/**
 * This process's "running from this JAR" marker; see [UpdateInstaller.markInUse]. A top-level
 * reference on purpose: it has to stay reachable for the life of the process, or its lock is dropped.
 */
@Volatile
private var inUseMarker: AutoCloseable? = null

/**
 * This process's one shutdown hook; see [ShutdownSequence]. Every shutdown step - stopping the HTTP
 * engine, closing the client, applying a staged update - is a step of it, so they run in order
 * rather than as concurrent JVM hooks.
 */
private val shutdownSequence = ShutdownSequence()

/** Guards [autoInstall] so a release is downloaded and installed at most once per process. */
private val installAttempted = java.util.concurrent.atomic.AtomicBoolean(false)

internal enum class Transport { STDIO, HTTP }

/**
 * Command-line entry point for the Rapid7 InsightIDR MCP server (built with Clikt).
 *
 * Transports:
 *  - `--stdio` (default): standard MCP stdio transport for local desktop clients.
 *  - `--http`: Streamable HTTP on `/mcp` (and legacy HTTP+SSE on `/sse`), bound to `--host`/`--port`.
 *
 * All diagnostics are written to stderr so stdout stays reserved for the JSON-RPC channel.
 *
 * The [configProvider] and [serve] seams exist so tests can drive option parsing and the
 * run() dispatch without reading the real environment or starting a (blocking) server.
 */
class Rapid7InsightIdrCommand internal constructor(
    private val configProvider: () -> Config,
    private val serve: (transport: Transport, host: String, port: Int, config: Config) -> Unit,
) : CliktCommand() {

    /** Production entry point: reads config from the environment and starts a real server. */
    constructor() : this({ Config.fromEnv() }, ::runServer)

    override fun help(context: Context): String =
        "Run the Rapid7 InsightIDR MCP server over stdio (default) or HTTP."

    // Blank lines separate paragraphs so each environment variable renders on its own line.
    override fun helpEpilog(context: Context): String =
        """
        |Environment variables:
        |
        |${Config.ENV_API_KEY} (required): Insight platform API key.
        |
        |${Config.ENV_REGION} (optional): region code, default ${Config.DEFAULT_REGION} (us, us2, us3, eu, ca, au, ap).
        |
        |${Config.ENV_BASE_URL} (optional): override the full base URL (advanced/testing).
        |
        |${Config.ENV_TIMEOUT_MS} (optional): per-request timeout in ms, default ${Config.DEFAULT_TIMEOUT_MS}.
        |
        |${Config.ENV_MAX_RESULT_CHARS} (optional): max characters of API data per tool result, default ${Config.DEFAULT_MAX_RESULT_CHARS}. Larger results are compacted, then trimmed, with a notice.
        |
        |${Config.ENV_SPOOL_DIR} (optional): directory for results spooled by logsearch_spool_query_to_file, default ~/.rapid7-insightidr-mcp/spool.
        |
        |${Config.ENV_SPOOL_RETENTION_HOURS} (optional): hours before a spooled result is deleted (swept at startup and every hour while running), default ${Config.DEFAULT_SPOOL_RETENTION_HOURS}. 0 never sweeps.
        |
        |${Config.ENV_UPLOAD_DIR} (optional): the one directory upload_attachment may read files from. Unset, that tool is disabled.
        |
        |${Config.ENV_HTTP_TOKEN}: bearer token every --http request must present (at least ${Config.MIN_HTTP_TOKEN_CHARS} characters). REQUIRED when --host is not a loopback address; the server refuses to start without it.
        |
        |${Config.ENV_HTTP_ALLOWED_ORIGINS} (optional): comma-separated browser origins allowed to call --http. Default: none.
        |
        |${Config.ENV_HTTP_TRUSTED_PROXIES} (optional): comma-separated IP addresses of reverse proxies whose X-Forwarded-For identifies the client for the failed-token lockout. Default: none. Setting it requires ${Config.ENV_HTTP_TOKEN}.
        """.trimMargin()

    private val transport: Transport by option()
        .switch("--stdio" to Transport.STDIO, "--http" to Transport.HTTP)
        .default(Transport.STDIO)
        .help("Transport to run. Defaults to --stdio.")

    private val host: String by option("--host", "--ip")
        .default(DEFAULT_HTTP_HOST)
        .help("IP address to listen on in HTTP mode. Defaults to $DEFAULT_HTTP_HOST.")

    // Checked here, as a usage error, rather than by the engine at bind time: by then every startup
    // step has run (spool audit and sweeps, the in-use marker, the update check), and the failure is
    // an uncaught IllegalArgumentException ("port out of range") with a stack trace. No 0: an
    // ephemeral port is of no use to a client that has to be configured with it.
    private val port: Int by option("--port")
        .int()
        .restrictTo(1..65_535)
        .default(DEFAULT_HTTP_PORT)
        .help("Port to listen on in HTTP mode. Defaults to $DEFAULT_HTTP_PORT.")

    private val noAutoUpdate: Boolean by option("--no-auto-update")
        .flag(default = false)
        .help(
            "Never download or install a new release; only report that one is available. " +
                "Equivalent to ${Config.ENV_DISABLE_AUTO_UPDATE}=1.",
        )

    private val noUpdateCheck: Boolean by option("--no-update-check")
        .flag(default = false)
        .help(
            "Skip the startup check for a newer release entirely (implies --no-auto-update). " +
                "Equivalent to ${Config.ENV_DISABLE_UPDATE_CHECK}=1.",
        )

    override fun run() {
        val fromEnv = try {
            configProvider()
        } catch (e: Exception) {
            echo("Configuration error: ${e.message}", err = true)
            throw ProgramResult(1)
        }
        // A command-line flag can only ever tighten the environment's setting, never re-enable
        // something the environment switched off.
        val config = fromEnv.copy(
            updateCheckDisabled = fromEnv.updateCheckDisabled || noUpdateCheck,
            autoUpdateDisabled = fromEnv.autoUpdateDisabled || noAutoUpdate || noUpdateCheck,
        )
        unauthenticatedExposure(transport, host, config)?.let { refusal ->
            echo(refusal, err = true)
            // Distinct from a configuration ERROR (1): the configuration is valid, and unsafe.
            throw ProgramResult(EXIT_REFUSED_UNSAFE)
        }
        serve(transport, host, port, config)
    }
}

/** Exit code when the server declines to start because doing so would be unsafe. */
internal const val EXIT_REFUSED_UNSAFE = 2

/**
 * Why this combination must not be served, or null if it may be.
 *
 * `--http` on anything but loopback, with no bearer token, puts a server holding the InsightIDR API
 * key on the network for anyone who can reach the port: every tool, including the ones that close
 * investigations and delete data. There is no configuration in which that is what the operator
 * meant, so it is refused rather than warned about. Loopback without a token is still allowed —
 * it is the existing local setup — and warned about, because any local process can then call it.
 *
 * Except behind a proxy: [Config.httpTrustedProxies] says the server is fronted by one, and through a
 * proxy a loopback bind is reachable from wherever the proxy is. So a trusted proxy without a token
 * is refused too, whatever the bind. A proxy nobody listed cannot be seen from here; the request
 * guard refuses relayed requests when there is no token, as far as their headers show them.
 */
internal fun unauthenticatedExposure(transport: Transport, host: String, config: Config): String? {
    if (transport != Transport.HTTP || config.httpAuthToken != null) return null
    if (config.httpTrustedProxies.isNotEmpty()) {
        return "Refusing to serve through the proxies in ${Config.ENV_HTTP_TRUSTED_PROXIES} without authentication. " +
            "A proxy makes this server reachable from wherever the proxy is. Set ${Config.ENV_HTTP_TOKEN} to a " +
            "secret of at least ${Config.MIN_HTTP_TOKEN_CHARS} characters (clients send it as " +
            "'Authorization: Bearer <token>')."
    }
    if (isLoopback(host)) return null
    return "Refusing to listen on '$host' without authentication. This server holds your InsightIDR API key, " +
        "and --host $host makes it reachable from the network. Set ${Config.ENV_HTTP_TOKEN} to a secret of at " +
        "least ${Config.MIN_HTTP_TOKEN_CHARS} characters (clients send it as 'Authorization: Bearer <token>'), " +
        "or bind to 127.0.0.1."
}

fun main(args: Array<String>) = Rapid7InsightIdrCommand().main(args)

/** Creates the shared client and dispatches to the selected transport. */
private fun runServer(transport: Transport, host: String, port: Int, config: Config) {
    config.startupWarnings().forEach { System.err.println("[insightidr-mcp] $it") }

    // Install before anything can serve a tool call. There is exactly one Config per process — the
    // --http path builds a fresh Server per connection but never a fresh Config — so one budget and
    // one spool directory per process is the right granularity.
    ResultBudget.install(ResultBudget(maxChars = config.maxResultChars))
    SpoolStore.install(SpoolStore.resolve(config.spoolDirectory))
    // Now, while the operator is watching - not on the first spool, days later.
    SpoolStore.active.auditAtStartup()
    UploadPolicy.install(UploadPolicy.resolve(config.uploadDirectory))
    // Narrowed from the post-flag-merge config, so the update flags reported by
    // insightidr_server_info reflect --no-update-check / --no-auto-update, not just the environment.
    ServerFacts.install(ServerFacts.from(config, httpBindHost = host.takeIf { transport == Transport.HTTP }))

    val client = Rapid7Client(config)
    // The first stop registered, so the last to run: after the transport's own stop steps.
    shutdownSequence.onStop { client.close() }
    shutdownSequence.install()

    // Reap abandoned staged downloads (orphaned .new files) from earlier runs killed mid-update, so
    // they don't pile up beside the JAR. The 0-byte install lock is deliberately not swept.
    // Reuse this single resolution for the reported status, so no tool handler ever has to do
    // classloader/URI work (or handle the host path) itself.
    UpdateInstaller.runningJar()
        .also { UpdateStatus.markRunningFromJar(it != null) }
        ?.let {
            inUseMarker = UpdateInstaller.markInUse(it)
            UpdateInstaller.sweepStaleSidecars(it)
        }

    // Likewise for spooled Log Search results, which are far larger: now, and every hour after, since
    // an --http server may not be restarted for weeks. Retention 0 keeps them forever, for an analyst
    // who needs the files preserved as evidence.
    if (config.spoolRetentionHours > 0) {
        val _ = SpoolStore.active.startRetention(config.spoolRetentionHours * 3_600_000L)
    }

    when (transport) {
        Transport.STDIO -> {
            // In stdio mode stdout carries the JSON-RPC stream. Capture the real stdout for the
            // transport and redirect System.out to stderr so stray writes can't corrupt the channel.
            val protocolOut: PrintStream = System.out
            System.setOut(System.err)
            runStdio(client, config, protocolOut)
        }

        Transport.HTTP -> runHttp(client, config, host, port)
    }
}

/**
 * Start the GitHub update check concurrently with startup, or return null when it is disabled.
 *
 * Kicked off as a [Deferred] so the server begins serving immediately: the result is only awaited
 * inside a session's `onInitialized` callback, by which point the check has almost always finished.
 */
private fun CoroutineScope.startUpdateCheck(config: Config): Deferred<UpdateChecker.Result>? =
    if (config.updateCheckDisabled) {
        System.err.println("[insightidr-mcp] Update check disabled via ${Config.ENV_DISABLE_UPDATE_CHECK}.")
        UpdateStatus.markCheckDisabled()
        null
    } else {
        UpdateStatus.markCheckStarted()
        // Recorded inside the async, not at the await site: the status must be correct even when no
        // session ever awaits the Deferred (HTTP mode with no connections, or a client that never
        // finishes initializing).
        async(Dispatchers.IO) { UpdateChecker.check().also(UpdateStatus::recordCheck) }
    }

/** Attach the deferred update result to a session, notifying the client once it is initialized. */
private fun CoroutineScope.notifyWhenInitialized(
    server: io.modelcontextprotocol.kotlin.sdk.server.Server,
    session: io.modelcontextprotocol.kotlin.sdk.server.ServerSession,
    updateCheck: Deferred<UpdateChecker.Result>?,
    config: Config,
) {
    if (updateCheck == null) return
    session.onInitialized {
        launch {
            val result = runCatching { updateCheck.await() }.getOrNull()
                ?: run { UpdateStatus.markCheckFailed(); return@launch }
            if (result.updateAvailable) System.err.println("[insightidr-mcp] ${result.message()}")
            server.notifyUpdateAvailable(session, result)
            if (result.updateAvailable) {
                val outcome = autoInstall(config, result)
                if (outcome != null) server.notifyUpdateInstalled(session, outcome)
            }
        }
    }
}

/**
 * Download and install [result]'s release, unless automatic installation is switched off.
 *
 * Returns null when nothing was attempted. A [UpdateInstaller.Outcome.Staged] result becomes the
 * last step of [shutdownSequence], which finishes the swap as the JVM exits — on Windows the running
 * JAR cannot be renamed or moved over, and rewriting its bytes breaks any class loaded from it
 * afterwards, so it runs only once the engine, the transport's teardown and the client are done.
 */
private suspend fun autoInstall(config: Config, result: UpdateChecker.Result): UpdateInstaller.Outcome? {
    // At most one installation per process: in HTTP mode every connecting session runs this path,
    // and concurrent downloads would race over the same staging file and target JAR.
    if (!installAttempted.compareAndSet(false, true)) return null
    if (config.autoUpdateDisabled) {
        System.err.println(
            "[insightidr-mcp] Automatic installation is disabled " +
                "(${Config.ENV_DISABLE_AUTO_UPDATE} / --no-auto-update); update it manually.",
        )
        UpdateStatus.markAutoInstallDisabled()
        return null
    }
    val outcome = UpdateInstaller.install(result)
    UpdateStatus.recordInstall(outcome)
    when (outcome) {
        is UpdateInstaller.Outcome.Installed ->
            System.err.println("[insightidr-mcp] Installed ${outcome.version}; restart to run it.")

        is UpdateInstaller.Outcome.Staged -> {
            System.err.println("[insightidr-mcp] Staged ${outcome.version}; it will be applied as this server exits.")
            val staged = File(outcome.stagedPath)
            val target = UpdateInstaller.runningJar()
            if (target != null) {
                // The staged file has to survive until this process exits, which can be days away;
                // see keepStagedFresh for what would otherwise delete it.
                val keepAlive = UpdateInstaller.keepStagedFresh(staged) {
                    System.err.println(
                        "[insightidr-mcp] WARNING: staged ${outcome.version} has been removed from disk " +
                            "and will NOT be applied. It will be downloaded again on the next start.",
                    )
                    UpdateStatus.markStagedLost()
                }
                // Refused once shutdown has already begun — which is reachable here, since a stdio
                // client can close stdin while the download is still running.
                val wired = shutdownSequence.onLast {
                    // First: on Windows the keep-alive holds the staged file open, which would block
                    // the swap's own delete of it.
                    bestEffort { keepAlive.close() }
                    // Our own marker has to go before anyone can have sole use of the JAR.
                    bestEffort { inUseMarker?.close() }
                    val applied = runCatching {
                        UpdateInstaller.installStagedAtShutdown(
                            staged, target, outcome.sha256, outcome.replacesSha256, expectedVersion = outcome.version,
                        )
                    }.getOrDefault(false)
                    if (!applied) {
                        System.err.println("[insightidr-mcp] ${outcome.version} was not applied during shutdown.")
                    }
                }
                if (wired) {
                    // Only now is the swap actually wired up; before this the staged file would
                    // never be applied, and the reported status must not claim otherwise.
                    UpdateStatus.markStagedAppliesOnExit()
                } else {
                    bestEffort { keepAlive.close() }
                    System.err.println(
                        "[insightidr-mcp] Shutting down already; ${outcome.version} remains staged at " +
                            "${outcome.stagedPath} and will not be applied automatically.",
                    )
                }
            }
        }

        is UpdateInstaller.Outcome.Failed ->
            System.err.println("[insightidr-mcp] Automatic update did not complete: ${outcome.reason}")

        UpdateInstaller.Outcome.Skipped -> Unit
    }
    return outcome
}

private fun runStdio(client: Rapid7Client, config: Config, protocolOut: PrintStream) = runBlocking {
    System.err.println("[insightidr-mcp] Starting over stdio — region=${config.region.code}, baseUrl=${config.baseUrl}")
    val server = buildInsightIdrServer(client)
    // Run the check in its own supervised scope, never as a child of this runBlocking scope: a
    // failure there must not cancel the scope that is serving the MCP session.
    val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val updateCheck = checkScope.startUpdateCheck(config)
    val transport = StdioServerTransport(
        input = System.`in`.asSource().buffered(),
        output = protocolOut.asSink().buffered(),
    )

    // The transport (not the server) fires onClose when stdin reaches EOF / the client
    // disconnects. Register it before starting the session so the process exits cleanly
    // instead of blocking on done.join() forever.
    val done = Job()
    transport.onClose { done.complete() }
    // A signal (rather than EOF) leaves this thread in done.join(); release it so the teardown below
    // runs, and is finished, before a staged update rewrites the JAR (see ShutdownSequence).
    shutdownSequence.onStop { done.complete() }
    try {
        val session = server.createSession(transport)
        checkScope.notifyWhenInitialized(server, session, updateCheck, config)
        done.join()
    } finally {
        updateCheck?.cancel()
        checkScope.cancel()
        client.close()
        shutdownSequence.teardownFinished()
    }
}

/** Everything [runHttp] needs to start and later tear down; returned unstarted so tests can drive it. */
internal class HttpRuntime(
    val engine: EmbeddedServer<*, *>,
    /** The address actually bound: `--host` after [bindAddressFor]. */
    val bindHost: String,
    /** The grace period this runtime actually uses; see [HTTP_NOTIFY_GRACE_MILLIS]. */
    val notifyGraceMillis: Long,
    private val checkScope: CoroutineScope,
    private val updateCheck: Deferred<UpdateChecker.Result>?,
    private val client: Rapid7Client,
) {
    fun shutdown() {
        updateCheck?.cancel()
        checkScope.cancel()
        client.close()
    }
}

/** Build the HTTP transport — the request guard, then the MCP routes — without starting it. */
internal fun buildHttpRuntime(
    client: Rapid7Client,
    config: Config,
    host: String,
    port: Int,
    notifyGraceMillis: Long = HTTP_NOTIFY_GRACE_MILLIS,
    sessionIdleTimeout: Duration = HTTP_SESSION_IDLE_TIMEOUT,
    /** Caps Streamable HTTP sessions, and separately the legacy SSE streams; see [HTTP_MAX_SESSIONS]. */
    maxSessions: Int = HTTP_MAX_SESSIONS,
    /** Starts the one update check for the process. A parameter so tests need not call GitHub. */
    startCheck: CoroutineScope.(Config) -> Deferred<UpdateChecker.Result>? = { startUpdateCheck(it) },
): HttpRuntime {
    // The command already refuses this. Checked again here because this is what actually opens the
    // port, and a second caller must not be able to skip the rule by not going through the command.
    require(unauthenticatedExposure(Transport.HTTP, host, config) == null) {
        "Refusing to serve HTTP without ${Config.ENV_HTTP_TOKEN} on a non-loopback address or behind a trusted proxy."
    }
    // What was approved above is what gets bound: see bindAddressFor.
    val bindHost = bindAddressFor(host)
    System.err.println("[insightidr-mcp] Starting over HTTP on $bindHost:$port — region=${config.region.code}, baseUrl=${config.baseUrl}")
    System.err.println(
        "[insightidr-mcp] Streamable HTTP at $STREAMABLE_HTTP_PATH; legacy HTTP+SSE at $LEGACY_SSE_PATH " +
            "(and, deprecated, at $DEPRECATED_ROOT_SSE_PATH).",
    )
    if (config.httpAuthToken == null) {
        System.err.println(
            "[insightidr-mcp] WARNING: no ${Config.ENV_HTTP_TOKEN} is set, so ANY local process — and any web " +
                "page that gets past the Host/Origin checks — can call this server on $bindHost:$port. Set a token. " +
                "Requests relayed by a reverse proxy are refused until you do.",
        )
    }
    // One check for the process, shared by every connecting session (a server is built per
    // connection); a supervisor scope keeps a failed check from cancelling anything else.
    val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val updateCheck = checkScope.startCheck(config)
    // One budget for both legacy paths: see legacySseTransport.
    val legacySessions = java.util.concurrent.Semaphore(maxSessions)
    val engine = embeddedServer(CIO, host = bindHost, port = port) {
        // FIRST, ahead of routing: nothing below may run for a request the guard would refuse.
        installTransportSecurity(
            HttpSecurity(
                bindHost = bindHost,
                bindPort = port,
                token = config.httpAuthToken,
                allowedOrigins = config.httpAllowedOrigins,
                trustedProxies = config.httpTrustedProxies,
            ),
        )
        val newServer: () -> Server = {
            buildInsightIdrServer(client).also { server ->
                if (updateCheck != null) {
                    server.attachUpdateNotifier(checkScope) { session ->
                        val result = runCatching { updateCheck.await() }.getOrNull()
                        if (result == null) {
                            UpdateStatus.markCheckFailed()
                        } else {
                            delay(notifyGraceMillis) // see HTTP_NOTIFY_GRACE_MILLIS
                            server.notifyUpdateAvailable(session, result)
                            if (result.updateAvailable) {
                                val outcome = autoInstall(config, result)
                                if (outcome != null) server.notifyUpdateInstalled(session, outcome)
                            }
                        }
                    }
                }
            }
        }
        // The SDK's own Host/Origin check is switched off, because it is localhost-only: it knows
        // nothing of INSIGHTIDR_HTTP_ALLOWED_ORIGINS or of a non-loopback bind, and answers 403 to
        // both. With it on, an allow-listed browser origin was let through by CORS and then refused
        // here — the setting had never worked. installTransportSecurity above does the same checks
        // with that knowledge, and runs first.
        //
        // Streamable HTTP installs the Ktor SSE plugin that the legacy routes below need (since SDK
        // 0.16.0 it reuses one that is already installed), so it stays first.
        mcpStreamableHttp(
            path = STREAMABLE_HTTP_PATH,
            enableDnsRebindingProtection = false,
            sessionIdleTimeout = sessionIdleTimeout,
            maxSessions = maxSessions,
        ) { newServer() }
        routing {
            legacySseTransport(LEGACY_SSE_PATH, sessionLimit = legacySessions, newServer = newServer)
            legacySseTransport(DEPRECATED_ROOT_SSE_PATH, sessionLimit = legacySessions, newServer = newServer)
        }
    }
    return HttpRuntime(engine, bindHost, notifyGraceMillis, checkScope, updateCheck, client)
}

private fun runHttp(client: Rapid7Client, config: Config, host: String, port: Int) {
    // Ktor's own hook would stop the engine concurrently with a staged update's rewrite of the JAR;
    // the engine stop is a step of shutdownSequence instead, run first. Set before start(), which is
    // where Ktor reads it.
    System.setProperty(ShutdownSequence.KTOR_SHUTDOWN_HOOK_PROPERTY, "false")
    val runtime = buildHttpRuntime(client, config, host, port)
    // Ktor's defaults for the grace period and timeout, as its own hook used. Returning releases
    // start(wait = true) below, whose finally is the teardown the sequence then waits for.
    shutdownSequence.onStop { runtime.engine.stop() }
    try {
        runtime.engine.start(wait = true)
    } finally {
        runtime.shutdown()
        shutdownSequence.teardownFinished()
    }
}
