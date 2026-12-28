package com.jitunicornfx.insightidr.mcp

import com.github.ajalt.clikt.testing.test
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainTest {

    private val fakeConfig = Config(
        apiKey = "test-key",
        region = Region.US,
        baseUrl = "https://us.api.insight.rapid7.com",
        requestTimeoutMillis = 60_000,
    )

    private class Captured {
        var transport: Transport? = null
        var host: String? = null
        var port: Int? = null
        var config: Config? = null
    }

    /** Build a command whose config is fixed and whose server launch is captured (never blocks). */
    private fun commandCapturing(captured: Captured, config: Config = fakeConfig) =
        Rapid7InsightIdrCommand(
            configProvider = { config },
            serve = { transport, host, port, effectiveConfig ->
                captured.transport = transport
                captured.host = host
                captured.port = port
                captured.config = effectiveConfig
            },
        )

    @Test
    fun `help documents transport and http options`() {
        val result = commandCapturing(Captured()).test("--help")
        assertEquals(0, result.statusCode)
        assertTrue("--http" in result.output && "--stdio" in result.output)
        assertTrue("--host" in result.output || "--ip" in result.output)
        assertTrue("--port" in result.output)
    }

    @Test
    fun `unknown option is a usage error`() {
        val result = commandCapturing(Captured()).test("--definitely-not-an-option")
        assertTrue(result.statusCode != 0)
    }

    @Test
    fun `default run selects stdio with default host and port`() {
        val captured = Captured()
        val result = commandCapturing(captured).test("")
        assertEquals(0, result.statusCode)
        assertEquals(Transport.STDIO, captured.transport)
        assertEquals("127.0.0.1", captured.host)
        assertEquals(3001, captured.port)
    }

    @Test
    fun `explicit stdio flag selects stdio`() {
        val captured = Captured()
        commandCapturing(captured).test("--stdio")
        assertEquals(Transport.STDIO, captured.transport)
    }

    private val withToken = fakeConfig.copy(httpAuthToken = "0123456789abcdef-token")

    @Test
    fun `http on a network address without a token is refused, and nothing is served`() {
        for (exposed in listOf("0.0.0.0", "1.2.3.4", "::", "192.168.1.10", "mcp.corp.example")) {
            val captured = Captured()
            val result = commandCapturing(captured).test("--http --host $exposed")
            assertEquals(EXIT_REFUSED_UNSAFE, result.statusCode, exposed)
            assertNull(captured.transport, "the server must not start on $exposed")
            assertTrue(Config.ENV_HTTP_TOKEN in result.output, "say what to set: ${result.output}")
        }
    }

    @Test
    fun `a host name that merely sounds local is still refused`() {
        // isLoopback consults no DNS, so this cannot be talked into looking local.
        val captured = Captured()
        assertEquals(EXIT_REFUSED_UNSAFE, commandCapturing(captured).test("--http --host localhost.example.com").statusCode)
        assertNull(captured.transport)
    }

    @Test
    fun `loopback http still starts without a token, and stdio is never affected`() {
        for (local in listOf("127.0.0.1", "localhost", "::1")) {
            val captured = Captured()
            assertEquals(0, commandCapturing(captured).test("--http --host $local").statusCode, local)
            assertEquals(Transport.HTTP, captured.transport)
        }
        // --host is meaningless under stdio; it must not trip the rule.
        val captured = Captured()
        assertEquals(0, commandCapturing(captured).test("--stdio --host 0.0.0.0").statusCode)
        assertEquals(Transport.STDIO, captured.transport)
    }

    @Test
    fun `unauthenticatedExposure is the single rule both the command and the runtime apply`() {
        assertTrue(unauthenticatedExposure(Transport.HTTP, "0.0.0.0", fakeConfig) != null)
        assertNull(unauthenticatedExposure(Transport.HTTP, "0.0.0.0", withToken))
        assertNull(unauthenticatedExposure(Transport.HTTP, "127.0.0.1", fakeConfig))
        assertNull(unauthenticatedExposure(Transport.STDIO, "0.0.0.0", fakeConfig))
        val refusal = unauthenticatedExposure(Transport.HTTP, "0.0.0.0", fakeConfig)!!
        assertTrue("127.0.0.1" in refusal, "offer the safe alternative as well as the fix")
    }

    @Test
    fun `a port the engine cannot bind is a usage error, before anything starts`() {
        // Unchecked, 70000 got as far as the bind, after every startup step, and ended in a stack trace.
        for (bad in listOf("0", "70000", "-1", "65536")) {
            val captured = Captured()
            val result = commandCapturing(captured, withToken).test(listOf("--http", "--port=$bad"))
            assertTrue(result.statusCode != 0, "--port $bad: ${result.output}")
            assertTrue("--port" in result.output, "name the option: ${result.output}")
            assertNull(captured.transport, "nothing may start on --port $bad")
        }
        for (good in listOf(1, 65_535)) {
            val captured = Captured()
            assertEquals(0, commandCapturing(captured, withToken).test(listOf("--http", "--port=$good")).statusCode)
            assertEquals(good, captured.port)
        }
    }

    @Test
    fun `a trusted proxy without a token is refused even on loopback`() {
        // Through a proxy, a 127.0.0.1 bind is reachable from wherever the proxy is.
        val proxied = fakeConfig.copy(httpTrustedProxies = listOf("127.0.0.1"))
        val captured = Captured()
        val result = commandCapturing(captured, proxied).test("--http --host 127.0.0.1")
        assertEquals(EXIT_REFUSED_UNSAFE, result.statusCode, result.output)
        assertNull(captured.transport)
        assertTrue(Config.ENV_HTTP_TOKEN in result.output && Config.ENV_HTTP_TRUSTED_PROXIES in result.output, result.output)

        val withBoth = Captured()
        assertEquals(0, commandCapturing(withBoth, proxied.copy(httpAuthToken = "0123456789abcdef-token")).test("--http").statusCode)
        assertEquals(Transport.HTTP, withBoth.transport)
        // Stdio has no HTTP to proxy.
        assertNull(unauthenticatedExposure(Transport.STDIO, "127.0.0.1", proxied))
    }

    @Test
    fun `http with host and port is parsed and dispatched`() {
        val captured = Captured()
        val result = commandCapturing(captured, withToken).test("--http --host 1.2.3.4 --port 9999")
        assertEquals(0, result.statusCode)
        assertEquals(Transport.HTTP, captured.transport)
        assertEquals("1.2.3.4", captured.host)
        assertEquals(9999, captured.port)
    }

    @Test
    fun `ip is an alias for host`() {
        val captured = Captured()
        commandCapturing(captured, withToken).test("--http --ip 10.0.0.5")
        assertEquals("10.0.0.5", captured.host)
        assertEquals(3001, captured.port)
    }

    @Test
    fun `configuration error exits non-zero without launching a server`() {
        val captured = Captured()
        val command = Rapid7InsightIdrCommand(
            configProvider = { throw IllegalStateException("missing INSIGHTIDR_API_KEY") },
            serve = { transport, host, port, _ ->
                captured.transport = transport
                captured.host = host
                captured.port = port
            },
        )
        val result = command.test("--http")
        assertEquals(1, result.statusCode)
        assertTrue("Configuration error" in result.output)
        assertTrue("missing INSIGHTIDR_API_KEY" in result.output)
        assertNull(captured.transport, "server must not launch when config fails")
    }

    @Test
    fun `help documents the update opt-out options`() {
        val output = commandCapturing(Captured()).test("--help").output
        assertTrue("--no-auto-update" in output)
        assertTrue("--no-update-check" in output)
    }

    @Test
    fun `automatic installation runs unless it is switched off`() {
        val on = Captured()
        commandCapturing(on).test("--stdio")
        assertEquals(false, on.config?.autoUpdateDisabled, "enabled by default")

        val off = Captured()
        commandCapturing(off).test("--stdio --no-auto-update")
        assertEquals(true, off.config?.autoUpdateDisabled)
        assertEquals(false, off.config?.updateCheckDisabled, "the check itself still runs")
    }

    @Test
    fun `--no-update-check also stops anything being installed`() {
        val captured = Captured()
        commandCapturing(captured).test("--stdio --no-update-check")
        assertEquals(true, captured.config?.updateCheckDisabled)
        assertEquals(true, captured.config?.autoUpdateDisabled, "no check means nothing to install")
    }

    @Test
    fun `a command-line flag can only tighten what the environment already disabled`() {
        // The environment switched installation off; omitting the flag must NOT turn it back on.
        val envDisabled = fakeConfig.copy(autoUpdateDisabled = true, updateCheckDisabled = true)
        val captured = Captured()
        commandCapturing(captured, envDisabled).test("--stdio")
        assertEquals(true, captured.config?.autoUpdateDisabled)
        assertEquals(true, captured.config?.updateCheckDisabled)
    }
}
