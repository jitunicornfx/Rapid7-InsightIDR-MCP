package com.jitunicornfx.insightidr.mcp

import com.jitunicornfx.insightidr.mcp.testutil.parseEnvelope
import com.jitunicornfx.insightidr.mcp.tools.registerLogSearchAuditTools
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogSearchAuditToolsTest {

    private suspend fun harness(
        body: String = "{}",
        responses: List<Pair<HttpStatusCode, String>>? = null,
    ) = mcpHarness(responseBody = body, responses = responses) { registerLogSearchAuditTools(it) }

    @Test
    fun `audit log management endpoints resolve their paths`() = runBlocking {
        val h = harness(body = "[]")
        h.call("logsearch_list_audit_logs")
        assertEquals("/audit/management/logs", h.lastRequest.url.encodedPath)

        h.call("logsearch_get_audit_log", mapOf("log_id" to "al1"))
        assertEquals("/audit/management/logs/al1", h.lastRequest.url.encodedPath)
    }

    @Test
    fun `audit query endpoints resolve their paths with LEQL params`() = runBlocking {
        val h = harness()
        h.call(
            "logsearch_audit_query_log",
            mapOf("log_key" to "al1", "query" to "where(action=login)", "time_range" to "today"),
        )
        assertEquals(HttpMethod.Get, h.lastRequest.method)
        assertEquals("/audit/query/logs/al1", h.lastRequest.url.encodedPath)
        assertEquals("where(action=login)", h.lastRequest.url.parameters["query"])

        h.call(
            "logsearch_audit_query_logs",
            mapOf("log_keys" to listOf("al1", "al2"), "query" to "where(x)", "time_range" to "today"),
        )
        assertEquals(HttpMethod.Post, h.lastRequest.method)
        assertEquals("/audit/query/logs", h.lastRequest.url.encodedPath)
        val body = h.lastBodyJson()
        assertEquals(2, body["logs"]!!.jsonArray.size)
        assertEquals("where(x)", body["leql"]!!.jsonObject["statement"]!!.jsonPrimitive.content)

        h.call("logsearch_audit_poll_query", mapOf("query_id" to "cont-a"))
        assertEquals("/audit/query/cont-a", h.lastRequest.url.encodedPath)

        h.call("logsearch_audit_list_query_endpoints")
        assertEquals("/audit/query", h.lastRequest.url.encodedPath)
    }

    @Test
    fun `audit query auto-polls 202 continuations`() = runBlocking {
        val poll = "https://us.rest.logs.insight.rapid7.com/audit/query/cont-b"
        val h = harness(
            responses = listOf(
                HttpStatusCode.Accepted to """{"id":"cont-b","links":[{"rel":"Self","href":"$poll"}]}""",
                HttpStatusCode.OK to """{"events":[]}""",
            ),
        )
        val result = h.call("logsearch_audit_query_log", mapOf("log_key" to "al1", "time_range" to "today"))
        assertEquals(2, h.requests.size)
        assertEquals("/audit/query/cont-b", h.lastRequest.url.encodedPath)
        assertTrue(result.isError != true)
    }

    @Test
    fun `an audit query still running when the tool returns is said to be unfinished, and an audit export is not`() = runBlocking {
        val self = "https://us.rest.logs.insight.rapid7.com/audit/query/cont-c"
        val running = """{"logs":["al1"],"progress":40,"id":"cont-c","events":[{"message":"one so far"}],"links":[{"rel":"Self","href":"$self"}]}"""
        val calls = mapOf(
            "logsearch_audit_query_log" to mapOf("log_key" to "al1", "time_range" to "today"),
            "logsearch_audit_query_logs" to mapOf("log_keys" to listOf("al1"), "time_range" to "today"),
            "logsearch_audit_poll_query" to mapOf("query_id" to "cont-c"),
        )
        val h = harness(responses = listOf(HttpStatusCode.Accepted to running))
        val waiting = h.tools().filter { "poll_timeout_ms" in it.inputSchema.properties!! }.map { it.name }.toSet()
        assertEquals(waiting, calls.keys, "every tool here that waits for a query is called below")

        for ((tool, args) in calls) {
            for (stop in listOf("poll_timeout_ms" to 0, "wait_for_completion" to false)) {
                val text = (h.call(tool, args + stop).content.first() as TextContent).text
                val envelope = parseEnvelope(text)
                assertTrue("one so far" in envelope.body, "precondition: the partial result came back")
                assertTrue(UNFINISHED_QUERY_NOTE in envelope.after, "$tool with $stop: $text")
            }
        }

        val exportJob = "https://us.rest.logs.insight.rapid7.com/audit/exports/a782e81a-1414-47c4-a8c6-8dfb16ebfc17"
        val export = harness(
            responses = listOf(
                HttpStatusCode.Accepted to """{"logs":["al1"],"progress":0,"id":"a782e81a","events":[],"links":[{"rel":"Self","href":"$exportJob"}]}""",
            ),
        )
        for (tool in listOf("logsearch_audit_query_log", "logsearch_audit_query_logs")) {
            val text = (export.call(tool, calls.getValue(tool) + ("export_format" to "csv") + ("poll_timeout_ms" to 0)).content.first() as TextContent).text
            assertTrue("a782e81a" in text, "precondition: the export's 202 came back")
            assertFalse(UNFINISHED_QUERY_NOTE in text, "$tool: $text")
        }
    }

    @Test
    fun `an audit statistic query rejected for pagination is retried without pagination params`() = runBlocking {
        // The audit query tools used to call the API directly, bypassing submitLogSearchQuery, so
        // audit calculate/groupby queries still failed with 101009 after the fix landed elsewhere.
        val h = harness(
            responses = listOf(
                HttpStatusCode.BadRequest to
                    """{"errorCode":101009,"message":"Invalid Query Request: Pagination is not supported with statistic queries"}""",
                HttpStatusCode.OK to """{"statistics":{"count":3}}""",
            ),
        )
        val result = h.call(
            "logsearch_audit_query_log",
            mapOf("log_key" to "al1", "query" to "where(x) calculate(count)", "time_range" to "today"),
        )
        assertEquals(2, h.requests.size, "the rejected audit statistic query must be retried exactly once")
        assertEquals("100", h.requests[0].url.parameters["per_page"])
        assertEquals(null, h.requests[1].url.parameters["per_page"], "the retry must drop pagination")
        assertEquals("/audit/query/logs/al1", h.requests[1].url.encodedPath)
        assertTrue(result.isError != true)
    }

    @Test
    fun `audit export endpoints resolve their paths`() = runBlocking {
        val h = harness(body = "[]")
        h.call("logsearch_audit_list_export_jobs")
        assertEquals("/audit/exports", h.lastRequest.url.encodedPath)

        h.call("logsearch_audit_get_export_job", mapOf("export_job_id" to "ex1"))
        assertEquals("/audit/exports/ex1", h.lastRequest.url.encodedPath)
    }

    @Test
    fun `an audit export with the default polling makes one request and hands back the 202 that names the job`() = runBlocking {
        // As for the ordinary query tools: the 202's rel="Self" link is the export job's, read with
        // logsearch_audit_get_export_job, and the default wait_for_completion=true must not poll it.
        val exportJob = "https://us.rest.logs.insight.rapid7.com/audit/exports/a782e81a-1414-47c4-a8c6-8dfb16ebfc17"
        val submitted = """{"logs":["al1"],"progress":0,"id":"a782e81a","events":[],"links":[{"rel":"Self","href":"$exportJob"}]}"""
        val polled = """{"state":"polled-job-state","links":[{"rel":"Self","href":"$exportJob"}]}"""
        for ((tool, args) in listOf(
            "logsearch_audit_query_log" to mapOf("log_key" to "al1", "time_range" to "today"),
            "logsearch_audit_query_logs" to mapOf("log_keys" to listOf("al1"), "time_range" to "today"),
        )) {
            val h = harness(responses = listOf(HttpStatusCode.Accepted to submitted, HttpStatusCode.OK to polled))
            val text = (h.call(tool, args + ("export_format" to "csv")).content.first() as TextContent).text
            assertEquals(1, h.requests.size, "$tool: the export job must not be polled as a query")
            assertTrue("a782e81a" in text && "polled-job-state" !in text, "$tool: $text")
        }
    }
}
