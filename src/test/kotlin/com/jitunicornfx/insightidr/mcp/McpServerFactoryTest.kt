package com.jitunicornfx.insightidr.mcp

import com.jitunicornfx.insightidr.mcp.testutil.InMemoryTransport
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McpServerFactoryTest {

    /** The production server, built over a MockEngine that answers `{}`, with a client connected to it. */
    private suspend fun connectedClient(): Pair<Client, MockEngine> {
        val engine = MockEngine { respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val config = Config(
            apiKey = "test-key",
            region = Region.US,
            baseUrl = "https://us.api.insight.rapid7.com",
            requestTimeoutMillis = 60_000,
        )
        val server = buildInsightIdrServer(Rapid7Client(config, engine))

        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        val client = Client(Implementation("test-client", "1.0"))
        coroutineScope {
            launch { client.connect(clientTransport) }
            launch { server.createSession(serverTransport) }
        }
        return client to engine
    }

    @Test
    fun `buildInsightIdrServer registers the complete tool inventory`() = runBlocking {
        val (client, _) = connectedClient()

        val tools = client.listTools().tools
        val names = tools.map { it.name }.toSet()

        assertEquals(146, tools.size, "expected the full tool inventory")
        assertEquals(tools.size, names.size, "tool names must be unique")

        // One representative per registry group.
        for (probe in listOf(
            "validate_connection",           // system
            "insightidr_server_info",        // system: version / build / update status
            "list_investigations",           // v2 investigations
            "search_alerts",                 // SIEM alerts
            "list_alert_actions",            // SIEM alert actions
            "get_alert_process_tree",        // SIEM alert process trees
            "search_accounts",               // entities
            "list_comments",                 // comments
            "list_attachments",              // attachments
            "list_cloud_webhooks",           // cloud webhooks
            "create_community_threat",       // community threats
            "add_collector",                 // collectors
            "get_health_metrics",            // health metrics
            "logsearch_query_log",           // log search: query
            "logsearch_get_next_page",       // log search: pagination
            "logsearch_spool_query_to_file", // log search: spool to file
            "logsearch_list_logs",           // log search: management
            "logsearch_list_variables",      // log search: variables/metrics
            "logsearch_list_detection_rules", // log search: detection rules
            "logsearch_list_audit_logs",     // log search: audit
        )) {
            assertTrue(probe in names, "missing tool: $probe")
        }
    }

    /**
     * A name no tool has is refused by the SDK before any tool code runs. Up to MCP Kotlin SDK 0.16.0
     * that was a tool result marked isError ("Tool x not found"); since 0.17.0 (#1120) it is the
     * JSON-RPC error INVALID_PARAMS (-32602), which Client.callTool throws as an McpException. Either
     * way the client is told and the session lives on: measured on 2026-12-28, this pins the 0.17.0
     * shape, so an SDK that changes it again fails here rather than in a client.
     *
     * The SDK also writes the refusal to stderr at ERROR, with a stack trace, from its Protocol logger.
     * That logger is left at its level in simplelogger.properties: see the note there.
     */
    @Test
    fun `an unknown tool name is a JSON-RPC error to the client and the session goes on`() = runBlocking {
        val (client, engine) = connectedClient()

        val refused = assertFailsWith<McpException> { client.callTool("no_such_tool", emptyMap()) }

        assertEquals(RPCError.ErrorCode.INVALID_PARAMS, refused.code)
        assertEquals("Tool not found: no_such_tool", refused.message)
        assertTrue(engine.requestHistory.isEmpty(), "nothing may reach the API for a tool that does not exist")
        // The same session still answers: the refusal closed nothing.
        assertEquals(146, client.listTools().tools.size)
        val result = client.callTool("validate_connection", emptyMap())
        assertTrue(result.isError != true, "a real tool still runs after the refusal: ${result.content}")
    }
}
