package com.jitunicornfx.insightidr.mcp.tools

import com.jitunicornfx.insightidr.mcp.*
import io.ktor.http.*
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.*

// ---------------------------------------------------------------------------
// InsightIDR SIEM Alerts API (`/idr/at`, served from the v2 `api.insight.rapid7.com` host).
//
// Covers the Alerts, Actions, and Process Tree endpoints used for alert triage. All responses flow
// back through ApiResponse.toToolResult(), which wraps API data in the prompt-injection shield — this
// matters here because alert titles, evidence data, actor display names, process command lines, and
// action request payloads are all attacker-influenceable third-party content.
// ---------------------------------------------------------------------------

/** Common path prefix for the Alerts API (the v2 host carries it under `/idr/at`). */
private const val AT = "/idr/at"

private const val ALERT_RRN_DESC =
    "The Rapid7 Resource Name (RRN) of the alert — an opaque `rrn:`-prefixed identifier, as returned " +
        "in the `rrn` field of search_alerts results."
private const val ACTION_RRN_DESC =
    "The Rapid7 Resource Name (RRN) of the action (alert job) — as returned in the `action_rrn` field " +
        "of patch_alerts / investigate_alerts responses, or in the `rrn` field of each action from list_alert_actions."
private const val FIELD_ID_DESC =
    "The unique identifier of the alert field, e.g. `process.cmd_line`. Discover ids with list_alert_fields."

// The query key for the free-text SearchOptions filter. Exposed to callers as `search_text` to avoid
// colliding with the structured `search` request-body object on the same endpoints.
private const val SEARCH_OPTIONS_QUERY = "search"
private const val SEARCH_TEXT_ARG = "search_text"
private const val SEARCH_TEXT_DESC = "Case-insensitive free-text filter limiting results to those containing these terms."

private const val SEARCH_DESC =
    "The structured search criteria object (top-level terms are AND'ed): " +
        "{ \"start_time\": ISO-8601, e.g. \"2026-07-01T00:00:00Z\" (required), \"end_time\": ISO-8601, \"leql\": \"LEQL WHERE clause\", " +
        "\"terms\": [ { \"field_ids\": [string], " +
        "\"operator\": \"EQUALS\"|\"NOT_EQUALS\"|\"CONTAINS\"|\"GREATER_THAN\"|\"LESS_THAN\", " +
        "\"terms\": [value, ...] } ] (required) }. Valid field_ids come from list_alert_fields, and the values a " +
        "field can take from get_alert_field_values."

private const val PATCH_DESC =
    "The AlertPatch object of changes. Each field wraps its new value under `value`: " +
        "{ \"status\": { \"value\": \"OPEN\"|\"INVESTIGATING\"|\"WAITING\"|\"CLOSED\" }, " +
        "\"disposition\": { \"value\": \"BENIGN\"|\"MALICIOUS\"|\"FALSE_POSITIVE\"|\"SECURITY_TEST\"|\"NOT_APPLICABLE\"|\"UNDECIDED\"|\"UNKNOWN\" }, " +
        "\"priority\": { \"value\": \"INFO\"|\"LOW\"|\"MEDIUM\"|\"HIGH\"|\"CRITICAL\" }, " +
        "\"assignee_id\": { \"value\": \"user-id\" }, " +
        "\"investigation_rrn\": { \"value\": \"rrn\" }, " +
        "\"tags\": { \"value\": [string], \"action\": \"ADD\"|\"REMOVE\" }, " +
        "\"comment\": \"audit reason\" }."

private val ALERT_PRIORITY_VALUES = listOf("UNMAPPED", "INFO", "LOW", "MEDIUM", "HIGH", "CRITICAL")

// The alert-triage spec's enums for GET /actions (`type`, `status`) and GET /actions/{rrn}/tasks (`status`).
private val ALERT_ACTION_TYPES = listOf("PATCH_ALERT", "CREATE_INVESTIGATION")
private val ALERT_ACTION_STATUSES = listOf("PENDING", "RUNNING", "FAILED", "COMPLETE_WITH_ISSUES", "COMPLETED")

/** Read a string-array argument as a plain `List<String>` for query expansion (null if absent/empty). */
private fun JsonObject.stringListOrNull(key: String): List<String>? =
    arrayOrNull(key)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.takeIf { it.isNotEmpty() }

/** Require a JSON-object argument, mirroring [requireString]'s missing-parameter error. */
private fun JsonObject.requireObject(key: String): JsonObject =
    objectOrNull(key) ?: throw IllegalArgumentException("Missing required parameter '$key'")

/** Require a JSON-array argument, mirroring [requireString]'s missing-parameter error. */
private fun JsonObject.requireArray(key: String): JsonArray =
    arrayOrNull(key) ?: throw IllegalArgumentException("Missing required parameter '$key'")

/**
 * Said after a successful read whose body carries a non-empty top-level `region_failures` array.
 *
 * Alert-triage spec 39.10.0 gives that array to the responses of alert search, rrns, patch,
 * investigate and generateReport, of the field endpoints, and of the actions with their result and
 * tasks, and says "The presence of items in this field indicates partial failure". The array itself
 * already reaches the model inside the envelope; what was missing is the server saying, in its own
 * voice, that an answer carrying it is not a complete one. Observed only on GET /actions (2026-09-18:
 * HTTP 200, an EMPTY `actions` list, and region_failures), where it read as "there are no actions".
 * Whether the other endpoints really return it is from the spec alone (unverified).
 */
internal const val REGION_FAILURES_NOTE =
    "The response's region_failures array is not empty. The API documents that as a partial failure: " +
        "one or more regions did not answer, so this result is incomplete, and an empty or short list " +
        "here does not mean that nothing matched. Retry before drawing conclusions from it."

/**
 * [REGION_FAILURES_NOTE] for the two tools that CHANGE the alerts a search matches (patch_alerts,
 * investigate_alerts). Their 202 carries the field per the spec; that it does so live is unverified.
 */
internal const val REGION_FAILURES_CHANGE_NOTE =
    "The response's region_failures array is not empty. The API documents that as a partial failure: " +
        "one or more regions failed, so alerts held there may not have been changed. Do not report the " +
        "change as applied to every matching alert; check the action with get_alert_action_result and " +
        "get_alert_action_tasks, and search again to see what is left."

// `"region_failures"` followed by a non-empty array, anywhere in the text. See hasRegionFailures.
private val NON_EMPTY_REGION_FAILURES = Regex(""""region_failures"\s*+:\s*+\[\s*+[^\]\s]""")

/**
 * Whether [body] reports a partial failure: a non-empty `region_failures` array at its top level.
 *
 * A search body can be megabytes, and the budget ladder parses it once already, so it is parsed a
 * second time here only when the raw text holds `"region_failures"` followed by an array that is not
 * empty - a linear scan (possessive quantifiers, nothing to backtrack). The parse then settles that
 * the array is the top-level one and not an alert's own field of the same name. A body that is not
 * JSON, or too deep to parse, is said to carry none: this note is advice, and its absence is how
 * every response read before it existed.
 */
internal fun hasRegionFailures(body: String): Boolean {
    if (!NON_EMPTY_REGION_FAILURES.containsMatchIn(body)) return false
    val json = try {
        JsonCodec.compact.parseToJsonElement(body) as? JsonObject
    } catch (_: StackOverflowError) {
        null
    } catch (_: Exception) {
        null
    }
    return (json?.get("region_failures") as? JsonArray)?.isNotEmpty() == true
}

/** This response with [note] added after the envelope when it is a success that reports region failures. */
private fun Rapid7Client.ApiResponse.withRegionFailureNote(note: String = REGION_FAILURES_NOTE): Rapid7Client.ApiResponse =
    if (ok && hasRegionFailures(body)) {
        copy(serverNote = listOfNotNull(serverNote, note).joinToString(" "))
    } else {
        this
    }

/** Registers the InsightIDR SIEM Alerts API tools (search, retrieval, triage updates, reports). */
fun Server.registerAlertTools(client: Rapid7Client) {

    apiTool(
        name = "search_alerts",
        description = "Search SIEM alerts that match structured criteria, with sorting, extra fields, and aggregates.",
        readOnly = true,
        inputSchema = toolSchema("search") {
            objectParam("search", SEARCH_DESC)
            objectArrayParam("sorts", "Sort order: array of { \"field_id\": string, \"order\": \"ASCENDING_NULLS_LAST\"|\"ASCENDING_NULLS_FIRST\"|\"DESCENDING_NULLS_LAST\"|\"DESCENDING_NULLS_FIRST\" }.")
            stringArrayParam("field_ids", "Additional field identifiers to include for each alert.")
            objectArrayParam("aggregates", "Aggregations to apply across all matching results.")
            booleanParam("rrns_only", "If true, return only alert RRNs instead of full alert details. Defaults to false.")
            pagingParams(minSize = 0)
        },
    ) { args ->
        val body = buildJsonObject {
            put("search", args.requireObject("search"))
            putOpt("sorts", args.arrayOrNull("sorts"))
            putOpt("field_ids", args.arrayOrNull("field_ids"))
            putOpt("aggregates", args.arrayOrNull("aggregates"))
        }
        client.request(
            HttpMethod.Post,
            "$AT/alerts/ops/search",
            query = pagingQuery(args) + query("rrns_only" to args.booleanOrNull("rrns_only")),
            jsonBody = body,
        ).withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "get_alert",
        description = "Retrieve a single SIEM alert by its Rapid7 Resource Name (RRN).",
        readOnly = true,
        inputSchema = toolSchema("alert_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        client.request(HttpMethod.Get, "$AT/alerts/${seg(alertRrn)}").toToolResult()
    }

    apiTool(
        name = "get_alerts_by_rrn",
        description = "Retrieve multiple SIEM alerts by their Rapid7 Resource Names (RRNs).",
        readOnly = true,
        inputSchema = toolSchema("rrns") {
            stringArrayParam("rrns", "The RRNs of the alerts to retrieve.")
            stringArrayParam("field_ids", "Additional field identifiers to include for each alert.")
            booleanParam("strict", "If true, return a 404 when no alerts are found.")
        },
    ) { args ->
        val body = buildJsonObject {
            put("rrns", args.requireArray("rrns"))
            putOpt("field_ids", args.arrayOrNull("field_ids"))
        }
        client.request(
            HttpMethod.Post,
            "$AT/alerts/ops/rrns",
            query = query("strict" to args.booleanOrNull("strict")),
            jsonBody = body,
        ).withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "patch_alert",
        description = "Asynchronously update a single SIEM alert (status, disposition, priority, assignee, tags, etc.).",
        inputSchema = toolSchema("alert_rrn", "patch") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            objectParam("patch", PATCH_DESC)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        client.request(
            HttpMethod.Patch,
            "$AT/alerts/${seg(alertRrn)}",
            jsonBody = args.requireObject("patch"),
        ).toToolResult()
    }

    apiTool(
        name = "patch_alerts",
        description = "Asynchronously update multiple SIEM alerts matching a search. Returns an action RRN to " +
            "track progress. Changes EVERY alert the search matches, with no cap on how many: run " +
            "search_alerts with the same search (rrns_only=true) first to see what it will change.",
        // Overwrites status, disposition, priority, assignee or investigation link on an unbounded set
        // in one call - the alert-side twin of bulk_close_investigations, which has at least an optional
        // cap where this has none. So a client that confirms destructive tools should get the chance to
        // confirm it. patch_alert, one alert and reversible, stays non-destructive.
        destructive = true,
        inputSchema = toolSchema("search", "patch") {
            objectParam("search", SEARCH_DESC)
            objectParam("patch", PATCH_DESC)
        },
    ) { args ->
        val body = buildJsonObject {
            put("search", args.requireObject("search"))
            put("patch", args.requireObject("patch"))
        }
        client.request(HttpMethod.Patch, "$AT/alerts", jsonBody = body)
            .withRegionFailureNote(REGION_FAILURES_CHANGE_NOTE)
            .toToolResult()
    }

    apiTool(
        name = "get_alert_evidences",
        description = "Retrieve the evidence associated with a single SIEM alert.",
        readOnly = true,
        inputSchema = toolSchema("alert_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        client.request(
            HttpMethod.Get,
            "$AT/alerts/${seg(alertRrn)}/evidences",
            query = pagingQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "get_alert_actors",
        description = "Retrieve the actors (assets, accounts, IP addresses) associated with a single SIEM alert.",
        readOnly = true,
        inputSchema = toolSchema("alert_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        client.request(
            HttpMethod.Get,
            "$AT/alerts/${seg(alertRrn)}/actors",
            query = pagingQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "get_alert_assignee_options",
        description = "Retrieve the users that could be assigned to a single SIEM alert.",
        readOnly = true,
        inputSchema = toolSchema("alert_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            stringParam(SEARCH_TEXT_ARG, SEARCH_TEXT_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        client.request(
            HttpMethod.Get,
            "$AT/alerts/${seg(alertRrn)}/assigneeOptions",
            query = pagingQuery(args) + query(SEARCH_OPTIONS_QUERY to args.stringOrNull(SEARCH_TEXT_ARG)),
        ).toToolResult()
    }

    apiTool(
        name = "get_assignee_options",
        description = "Retrieve the users that could be assigned to the SIEM alerts matching a search.",
        readOnly = true,
        inputSchema = toolSchema("search") {
            objectParam("search", SEARCH_DESC)
            stringParam(SEARCH_TEXT_ARG, SEARCH_TEXT_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val body = buildJsonObject { put("search", args.requireObject("search")) }
        client.request(
            HttpMethod.Post,
            "$AT/alerts/assigneeOptions",
            query = pagingQuery(args) + query(SEARCH_OPTIONS_QUERY to args.stringOrNull(SEARCH_TEXT_ARG)),
            jsonBody = body,
        ).toToolResult()
    }

    apiTool(
        name = "get_alert_field",
        description = "Retrieve a single alert field definition by its identifier.",
        readOnly = true,
        inputSchema = toolSchema("field_id") {
            stringParam("field_id", FIELD_ID_DESC)
        },
    ) { args ->
        val fieldId = args.requireString("field_id")
        client.request(HttpMethod.Get, "$AT/alerts/fields/${seg(fieldId)}").toToolResult()
    }

    apiTool(
        name = "get_alert_field_values",
        description = "Retrieve the enumerated values for a single (enumerable) alert field.",
        readOnly = true,
        inputSchema = toolSchema("field_id") {
            stringParam("field_id", FIELD_ID_DESC)
            stringParam(SEARCH_TEXT_ARG, SEARCH_TEXT_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val fieldId = args.requireString("field_id")
        client.request(
            HttpMethod.Get,
            "$AT/alerts/fields/${seg(fieldId)}/values",
            query = pagingQuery(args) + query(SEARCH_OPTIONS_QUERY to args.stringOrNull(SEARCH_TEXT_ARG)),
        ).withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "list_alert_fields",
        description = "Retrieve all supported alert fields (searchable/sortable/aggregatable/enumerable), with optional path filtering.",
        readOnly = true,
        inputSchema = toolSchema {
            stringParam("path", "Limit results to descendants of this node in the field hierarchy (period-separated).")
            integerParam("path_depth", "Depth to round results to after the path filter is applied (minimum 1).", min = 1)
            stringParam(SEARCH_TEXT_ARG, SEARCH_TEXT_DESC)
            pagingParams(minSize = 0)
        },
    ) { args ->
        client.request(
            HttpMethod.Get,
            "$AT/alerts/2/fields",
            query = pagingQuery(args) + query(
                "path" to args.stringOrNull("path"),
                "path_depth" to args.intOrNull("path_depth"),
                SEARCH_OPTIONS_QUERY to args.stringOrNull(SEARCH_TEXT_ARG),
            ),
        ).withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "investigate_alerts",
        description = "Create a new investigation from the SIEM alerts matching a search. Alerts are attached asynchronously.",
        // Not destructive: what it makes is a NEW investigation. Whether an alert that already belongs
        // to an investigation is moved out of it is not documented by the spec and has not been
        // measured (unverified); if it is, this tool overwrites links the way patch_alerts does and
        // should be annotated as patch_alerts is.
        inputSchema = toolSchema("organization_id", "title", "disposition", "status", "search") {
            stringParam("organization_id", "The organization that the investigation belongs to.")
            stringParam("title", "The title of the investigation.")
            // Deliberately NOT enums. Alert-triage spec 39.10.0 types both as a bare string and lists no
            // values; the sets below are the v2 investigations API's. They are almost certainly the same,
            // but a hard enum built on "almost certainly" would refuse a value this API accepts.
            stringParam(
                "disposition",
                "The disposition of the investigation. This API's spec lists no values; the investigations API " +
                    "uses ${DISPOSITION_BODY_VALUES.joinToString(", ")}.",
            )
            stringParam(
                "status",
                "The status of the investigation. This API's spec lists no values; the investigations API " +
                    "uses ${CREATE_STATUS_VALUES.joinToString(", ")} when creating one.",
            )
            objectParam("search", SEARCH_DESC)
            stringParam("assignee_id", "Identifier of the user to assign the investigation to.")
            stringParam("priority", "The priority of the investigation.", enum = ALERT_PRIORITY_VALUES)
            stringArrayParam("tags", "Tags to apply to the investigation.")
            stringParam("comment", "Reason for creating the investigation, captured in the audit log.")
        },
    ) { args ->
        val body = buildJsonObject {
            put("organization_id", args.requireString("organization_id"))
            put("title", args.requireString("title"))
            put("disposition", args.requireString("disposition"))
            put("status", args.requireString("status"))
            put("search", args.requireObject("search"))
            putOpt("assignee_id", args.stringOrNull("assignee_id"))
            putOpt("priority", args.stringOrNull("priority"))
            putOpt("tags", args.arrayOrNull("tags"))
            putOpt("comment", args.stringOrNull("comment"))
        }
        client.request(HttpMethod.Post, "$AT/alerts/ops/investigate", jsonBody = body)
            .withRegionFailureNote(REGION_FAILURES_CHANGE_NOTE)
            .toToolResult()
    }

    apiTool(
        name = "generate_alert_report",
        description = "Generate a report (counts and aggregations) for the SIEM alerts matching a search.",
        readOnly = true,
        inputSchema = toolSchema("search") {
            objectParam("search", SEARCH_DESC)
            objectArrayParam("aggregates", "Aggregations to apply across all matching results.")
        },
    ) { args ->
        val body = buildJsonObject {
            put("search", args.requireObject("search"))
            putOpt("aggregates", args.arrayOrNull("aggregates"))
        }
        client.request(HttpMethod.Post, "$AT/alerts/ops/generateReport", jsonBody = body)
            .withRegionFailureNote()
            .toToolResult()
    }
}

/** Registers the SIEM Alerts "Actions" tools (alert jobs and their tasks/results). */
fun Server.registerAlertActionTools(client: Rapid7Client) {

    apiTool(
        name = "list_alert_actions",
        description = "List the alert actions (alert jobs) created within a time period, with filtering and sorting. " +
            "Check the response for a 'region_failures' array: the API can answer HTTP 200 with an EMPTY " +
            "'actions' list while one or more regions failed (observed 2026-09-18), which means the lookup " +
            "did not complete — not that there are no actions.",
        readOnly = true,
        inputSchema = toolSchema {
            stringParam("start_time", "ISO-8601 timestamp (e.g. 2026-07-01T00:00:00Z); only actions created at/after this time.")
            stringArrayParam("types", "Action types to include.", itemEnum = ALERT_ACTION_TYPES)
            stringParam("sort_field", "Field to sort on.", enum = listOf("CREATED_AT", "TASK_COUNT"))
            stringParam("sort_order", "Sort order.", enum = listOf("ASC", "DESC"))
            stringArrayParam("statuses", "Action statuses to include.", itemEnum = ALERT_ACTION_STATUSES)
            booleanParam("has_failed_tasks", "If true, limit results to actions that have failed tasks.")
            pagingParams(minSize = 0)
        },
    ) { args ->
        client.request(
            HttpMethod.Get,
            "$AT/actions",
            query = pagingQuery(args) + query(
                "start_time" to args.stringOrNull("start_time"),
                "type" to args.stringListOrNull("types"),
                "sort_field" to args.stringOrNull("sort_field"),
                "sort_order" to args.stringOrNull("sort_order"),
                "status" to args.stringListOrNull("statuses"),
                "has_failed_tasks" to args.booleanOrNull("has_failed_tasks"),
            ),
        ).withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "get_alert_action_result",
        description = "Retrieve the result of a single alert action (alert job).",
        readOnly = true,
        inputSchema = toolSchema("action_rrn") {
            stringParam("action_rrn", ACTION_RRN_DESC)
        },
    ) { args ->
        val actionRrn = args.requireString("action_rrn")
        client.request(HttpMethod.Get, "$AT/actions/${seg(actionRrn)}/result").withRegionFailureNote().toToolResult()
    }

    apiTool(
        name = "get_alert_action_tasks",
        description = "Retrieve the tasks associated with a single alert action (alert job).",
        readOnly = true,
        inputSchema = toolSchema("action_rrn") {
            stringParam("action_rrn", ACTION_RRN_DESC)
            stringArrayParam("statuses", "Task statuses to include.", itemEnum = ALERT_ACTION_STATUSES)
            pagingParams(minSize = 0)
        },
    ) { args ->
        val actionRrn = args.requireString("action_rrn")
        client.request(
            HttpMethod.Get,
            "$AT/actions/${seg(actionRrn)}/tasks",
            query = pagingQuery(args) + query("status" to args.stringListOrNull("statuses")),
        ).withRegionFailureNote().toToolResult()
    }
}

/**
 * Said beside a 404 from get_alert_process_trees asked without force_refresh, after the status line's
 * generic "the id/RRN may be wrong".
 *
 * Without force_refresh the endpoint returns only trees generated before ("the cached version is
 * returned if available", spec 39.10.0). The spec's 404 reads "Process tree doesn't exist, or you don't
 * have the privileges to access it"; it does not say that a tree never generated counts as not existing,
 * or that an alert that does not exist gets the same 404 with an empty body - both of which the API does.
 * Measured 2026-11-06 on one tenant: 32 of 32 alerts sampled had no tree, of every age from minutes to
 * 9 weeks, open and closed, handled by an analyst or not; two of them got a tree at once from
 * force_refresh=true, the tenant kept it, and the plain call then returned it. With force_refresh=true,
 * a made-up alert RRN and an ad_admin alert (no process data) were still 404.
 *
 * Only for a first-page request: a page past the last one, or size=0, is also a 404 with an empty body
 * (measured the same day, on an alert whose tree exists), and there the note would send the model to
 * regenerate a tree it already has.
 */
internal const val PROCESS_TREE_NOT_GENERATED_NOTE =
    "A 404 from this endpoint is also what the API answers when no process tree has been generated for " +
        "the alert yet: without force_refresh it returns only trees it has already generated, and often " +
        "none has been. Call get_alert_process_trees again with force_refresh=true to generate them (slower; " +
        "the tenant keeps what it generates). If that is 404 too, the alert does not exist, has no process " +
        "data to build a tree from, or this API key cannot see it."

/**
 * Registers the SIEM Alerts "Process Tree" tools.
 *
 * Neither is annotated read-only, although a call without force_refresh only reads. An annotation is
 * per tool, not per call, and with force_refresh=true both generate trees that the tenant then keeps
 * (measured 2026-11-06, see [PROCESS_TREE_NOT_GENERATED_NOTE]) in what the spec calls an expensive
 * operation - and the 404 note itself sends the model to make that call. readOnlyHint=true promises
 * the tool does not modify its environment, and clients auto-approve on it, so a loop of
 * regenerations would run unconfirmed. They are additive, not destructive: what is written is a
 * derived cache of process data the tenant already holds. The cost of this choice is a confirmation
 * on plain reads in a client that confirms every tool that is not read-only. Splitting force_refresh
 * into a tool of its own would avoid it, at the price of a changed tool inventory (kept for later).
 */
fun Server.registerAlertProcessTreeTools(client: Rapid7Client) {

    apiTool(
        name = "get_alert_process_tree",
        description = "Retrieve a single process tree for a SIEM alert. force_refresh=true regenerates it on " +
            "the tenant, which keeps the result.",
        // Not read-only: see registerAlertProcessTreeTools.
        readOnly = false,
        destructive = false,
        inputSchema = toolSchema("alert_rrn", "process_tree_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            stringParam(
                "process_tree_rrn",
                "The Rapid7 Resource Name (RRN) of the process tree, as returned in the `rrn` of a " +
                    "get_alert_process_trees result.",
            )
            booleanParam("force_refresh", "If true, regenerate the tree instead of returning a cached version (expensive).")
            integerParam("branch", "The branch number to generate the process tree with.")
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        val processTreeRrn = args.requireString("process_tree_rrn")
        client.request(
            HttpMethod.Post,
            "$AT/alerts/${seg(alertRrn)}/process_trees/${seg(processTreeRrn)}/latest",
            query = query(
                "force_refresh" to args.booleanOrNull("force_refresh"),
                "branch" to args.intOrNull("branch"),
            ),
        ).toToolResult()
    }

    apiTool(
        name = "get_alert_process_trees",
        description = "Retrieve all process trees for a SIEM alert. Without force_refresh the API returns only " +
            "trees it has already generated, and answers 404 when there are none, which is common; " +
            "force_refresh=true generates them, and the tenant keeps what it generates.",
        // Not read-only: see registerAlertProcessTreeTools.
        readOnly = false,
        destructive = false,
        inputSchema = toolSchema("alert_rrn") {
            stringParam("alert_rrn", ALERT_RRN_DESC)
            booleanParam(
                "force_refresh",
                "If true, generate the trees now: slower (the API calls it expensive), and the trees generated " +
                    "are kept and returned to later calls. Without it, only trees generated before are " +
                    "returned, and a 404 can mean none has been.",
            )
            integerParam("branch", "The branch number to generate the process trees with.")
            pagingParams(minSize = 0)
        },
    ) { args ->
        val alertRrn = args.requireString("alert_rrn")
        val forceRefresh = args.booleanOrNull("force_refresh")
        val response = client.request(
            HttpMethod.Post,
            "$AT/alerts/${seg(alertRrn)}/process_trees/latest",
            query = pagingQuery(args) + query(
                "force_refresh" to forceRefresh,
                "branch" to args.intOrNull("branch"),
            ),
        )
        // Only without force_refresh: with it, a 404 means no tree could be generated, and the note's
        // next step would only repeat the call that just failed. And only for the first page: a page past
        // the last one, or size=0, is a 404 too, for an alert whose trees exist.
        val firstPage = (args.intOrNull("index") ?: 0) == 0 && (args.intOrNull("size")?.let { it > 0 } ?: true)
        if (response.status == 404 && forceRefresh != true && firstPage) {
            response.copy(
                serverNote = listOfNotNull(response.serverNote, PROCESS_TREE_NOT_GENERATED_NOTE).joinToString(" "),
            ).toToolResult()
        } else {
            response.toToolResult()
        }
    }
}
