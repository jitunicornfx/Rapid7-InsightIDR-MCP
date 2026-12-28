package com.jitunicornfx.insightidr.mcp

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The process's one shutdown hook, running its steps in a fixed order.
 *
 * Why it exists: a staged update on Windows is applied by rewriting the running JAR in place
 * ([UpdateInstaller.overwriteInPlace]), and any class the JVM loads from it after that fails. The
 * JVM starts every shutdown hook at once, in no set order, so with one hook per concern (as up to
 * 0.4.6) the rewrite ran alongside Ktor's own hook stopping the HTTP engine - which serves in-flight
 * calls for a grace period - alongside the main thread's teardown that the engine stop releases, and
 * alongside the client close. All of those load classes they have not used before. Here they are
 * steps of one hook instead:
 *
 *  1. the [onStop] steps, newest first (the engine stop, registered by the transport, before the
 *     client close registered at startup), each one finishing before the next starts;
 *  2. only when a [onLast] step is set: a wait of at most [teardownWaitMillis] for the transport to
 *     report its own teardown finished ([teardownFinished]) - that teardown runs on the main thread,
 *     which the engine stop releases;
 *  3. the [onLast] step, the rewrite.
 *
 * Without a last step the wait is skipped, so a shutdown with no update pending is no slower than
 * before. The wait is bounded because a teardown that never reports must not hold the JVM open.
 * This orders everything this server starts; it cannot order work a library hands to its own threads
 * after its close() returns.
 */
internal class ShutdownSequence(
    private val teardownWaitMillis: Long = TEARDOWN_WAIT_MILLIS,
) {
    private val lock = Any()
    private var started = false
    private val stops = ArrayList<() -> Unit>()
    private var last: (() -> Unit)? = null
    private val teardown = CountDownLatch(1)

    /**
     * Add a step that stops or closes something. Returns false, without keeping [step], when the
     * shutdown has already begun.
     */
    fun onStop(step: () -> Unit): Boolean = synchronized(lock) {
        if (started) return false
        stops += step
        true
    }

    /**
     * Set the step that runs after everything else. Only one: a second call replaces the first.
     * Returns false, without keeping [step], when the shutdown has already begun - the caller must
     * then treat [step] as never going to run.
     */
    fun onLast(step: () -> Unit): Boolean = synchronized(lock) {
        if (started) return false
        last = step
        true
    }

    /** Called by the transport once its own teardown, on its own thread, is complete. */
    fun teardownFinished() = teardown.countDown()

    /** Run the steps once; later calls return at once. A step that throws does not stop the rest. */
    fun run() {
        val (stopSteps, lastStep) = synchronized(lock) {
            if (started) return
            started = true
            stops.asReversed().toList() to last
        }
        stopSteps.forEach { bestEffort(it) }
        if (lastStep == null) return
        bestEffort { teardown.await(teardownWaitMillis, TimeUnit.MILLISECONDS) }
        bestEffort(lastStep)
    }

    /** Register [run] as a JVM shutdown hook. */
    fun install(runtime: Runtime = Runtime.getRuntime()) {
        runtime.addShutdownHook(Thread(::run, THREAD_NAME))
    }

    companion object {
        /**
         * Longest the last step waits for the transport's teardown. The engine stop before it already
         * waits out Ktor's own grace period and timeout; what remains is cancelling the update check
         * and closing the client, which take milliseconds.
         */
        const val TEARDOWN_WAIT_MILLIS = 10_000L

        const val THREAD_NAME = "insightidr-mcp-shutdown"

        /**
         * The system property that turns Ktor's own shutdown hook off. Ktor 3.6.3 reads it once, in
         * the static initializer of `io.ktor.server.engine.ShutdownHookJvmKt` (`"true"` unless set),
         * so it must be set before the first server starts. Read from the bytecode on 2026-12-28;
         * `ShutdownSequenceTest` checks the class still names it.
         */
        const val KTOR_SHUTDOWN_HOOK_PROPERTY = "io.ktor.server.engine.ShutdownHook"
    }
}
