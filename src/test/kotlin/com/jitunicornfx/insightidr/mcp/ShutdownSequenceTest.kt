package com.jitunicornfx.insightidr.mcp

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The order of the process's shutdown. What matters is that a staged update's rewrite of the JAR
 * comes strictly after everything else that might still load classes from it.
 */
class ShutdownSequenceTest {

    @Test
    fun `stop steps run newest first, then the last step`() {
        val order = CopyOnWriteArrayList<String>()
        val sequence = ShutdownSequence(teardownWaitMillis = 5_000)
        sequence.onStop { order += "client closed" } // registered at startup
        sequence.onStop { order += "engine stopped" } // registered by the transport
        sequence.onLast { order += "jar rewritten" }
        sequence.teardownFinished()

        sequence.run()

        assertEquals(listOf("engine stopped", "client closed", "jar rewritten"), order.toList())
    }

    @Test
    fun `the last step waits for the transport's teardown on its own thread`() {
        // In --http mode the engine stop releases the main thread, whose finally then tears the
        // transport down - concurrently with this hook. Rewriting the JAR during that teardown is
        // what broke its class loading.
        val order = CopyOnWriteArrayList<String>()
        val sequence = ShutdownSequence(teardownWaitMillis = 10_000)
        val engineStopped = CountDownLatch(1)
        sequence.onStop { engineStopped.countDown() }
        sequence.onLast { order += "jar rewritten" }
        val mainThread = Thread {
            engineStopped.await()
            Thread.sleep(300) // the teardown takes a while
            order += "teardown finished"
            sequence.teardownFinished()
        }.apply { start() }

        sequence.run()
        mainThread.join()

        assertEquals(listOf("teardown finished", "jar rewritten"), order.toList())
    }

    @Test
    fun `a teardown that never reports holds the last step only for the bounded wait`() {
        var ran = false
        val sequence = ShutdownSequence(teardownWaitMillis = 200)
        sequence.onLast { ran = true }

        val started = System.nanoTime()
        sequence.run()
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

        assertTrue(ran, "the update is still applied")
        assertTrue(elapsedMillis in 150..5_000, "waited $elapsedMillis ms")
    }

    @Test
    fun `without a last step there is nothing to wait for`() {
        val sequence = ShutdownSequence(teardownWaitMillis = 30_000)
        var stopped = false
        sequence.onStop { stopped = true }

        val started = System.nanoTime()
        sequence.run()

        assertTrue(stopped)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000, "a shutdown with no update pending must not wait")
    }

    @Test
    fun `a step offered once shutdown has begun is refused, and never runs`() {
        // Reachable: a stdio client can close stdin while the download is still running. The caller
        // must learn that the staged update will not be applied, so it can say so.
        val sequence = ShutdownSequence(teardownWaitMillis = 0)
        sequence.run()
        var ran = false

        assertFalse(sequence.onLast { ran = true })
        assertFalse(sequence.onStop { ran = true })
        sequence.run()

        assertFalse(ran)
    }

    @Test
    fun `it runs once, and a failing step does not stop the rest`() {
        val order = CopyOnWriteArrayList<String>()
        val sequence = ShutdownSequence(teardownWaitMillis = 0)
        sequence.onStop { order += "client closed" }
        sequence.onStop { throw IllegalStateException("engine stop failed") }
        sequence.onLast { order += "jar rewritten" }

        sequence.run()
        sequence.run()

        assertEquals(listOf("client closed", "jar rewritten"), order.toList())
    }

    @Test
    fun `the Ktor property we set is still the one Ktor reads`() {
        // Ktor reads it in a static initializer we cannot re-run here, so check the class still
        // names it. If a Ktor bump renames it, Ktor's own hook comes back and stops the engine
        // concurrently with the JAR rewrite again.
        val bytes = ClassLoader.getSystemResourceAsStream("io/ktor/server/engine/ShutdownHookJvmKt.class")
            ?.use { it.readBytes() }
            ?: Thread.currentThread().contextClassLoader
                .getResourceAsStream("io/ktor/server/engine/ShutdownHookJvmKt.class")!!.use { it.readBytes() }
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(ShutdownSequence.KTOR_SHUTDOWN_HOOK_PROPERTY in text, "Ktor no longer reads ${ShutdownSequence.KTOR_SHUTDOWN_HOOK_PROPERTY}")
    }
}
