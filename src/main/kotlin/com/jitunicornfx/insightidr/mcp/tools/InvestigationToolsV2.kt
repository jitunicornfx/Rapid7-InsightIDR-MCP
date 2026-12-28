package com.jitunicornfx.insightidr.mcp.tools

import com.jitunicornfx.insightidr.mcp.*
import io.ktor.http.*
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.*

// List of status and dispositions to set for incidents.
// Status-change endpoints accept WAITING; the create request body schema does not.
private val STATUS_VALUES = listOf("OPEN", "INVESTIGATING", "WAITING", "CLOSED")
internal val CREATE_STATUS_VALUES = listOf("OPEN", "INVESTIGATING", "CLOSED")
private val PRIORITY_VALUES = listOf("UNSPECIFIED", "LOW", "MEDIUM", "HIGH", "CRITICAL")
private val DISPOSITION_PATH_VALUES = listOf("BENIGN", "MALICIOUS", "NOT_APPLICABLE")
internal val DISPOSITION_BODY_VALUES = listOf("UNDECIDED", "BENIGN", "MALICIOUS", "NOT_APPLICABLE")
private val THREAT_COMMAND_REASONS = listOf(
    "ProblemSolved", "InformationalOnly", "ProblemWeAreAlreadyAwareOf", "NotRelatedToMyCompany",
    "FalsePositive", "LegitimateApplication/Profile", "CompanyOwnedDomain", "Other",
)

// Sources the two read endpoints accept as a filter. Measured against the live API (us region) on
// 2026-10-12, because the v2 spec (2.3.1.0) does not settle it: the `sources` query parameter of
// GET /investigations is a bare string whose example is "USER,ALERT", the _search field table names
// no values for `source`, and the only enums are the single comma-joined strings "MANUAL,HUNT,ALERT"
// (InvestigationV2.source) and "ALERT,MANUAL,HUNT" (BulkCloseInvestigationsRequestV2.source).
//  - GET /investigations?sources=MANUAL: HTTP 400, "Invalid value MANUAL for field sources. Valid
//    options are [HUNT, ALERT, USER, AUTOMATION]." _search on source EQUALS MANUAL: the same 400,
//    naming the field `source`.
//  - GET /investigations with ALERT, HUNT, USER, AUTOMATION and "USER,HUNT": HTTP 200 each. The
//    records returned for USER carry "source": "USER"; HUNT and AUTOMATION matched no records on
//    the tenant measured.
//  - _search on source EQUALS USER: HTTP 200, the same records as the list call.
// NOT measured: POST /investigations/bulk_close. Probing it risks closing investigations, so its
// `source` parameter further down is a plain string that names both lists and refuses nothing.
private val SOURCE_FILTER_VALUES = listOf("HUNT", "ALERT", "USER", "AUTOMATION")

// The MSSP scoping flag: a snake_case tool argument mapped to the hyphenated API query parameter.
private const val MULTI_CUSTOMER_ARG = "multi_customer"
private const val MULTI_CUSTOMER_QUERY = "multi-customer"
private const val MULTI_CUSTOMER_DESC = "MSSP only: include/resolve investigations across managed organizations."
private const val ID_DESC = "The investigation id or RRN."

/** Build the optional `assignee` object `{ "email": ... }` from an email argument. */
private fun JsonObject.assigneeObject(): JsonObject? =
    stringOrNull("assignee_email")?.let { email -> buildJsonObject { put("email", email) } }

/** Standard `multi-customer` query parameter derived from the [MULTI_CUSTOMER_ARG] argument. */
private fun multiCustomerQuery(args: JsonObject): Map<String, List<String>> =
    query(MULTI_CUSTOMER_QUERY to args.booleanOrNull(MULTI_CUSTOMER_ARG))

// ---------------------------------------------------------------------------
// Investigations _search: field/operator/value criteria, per the v2 spec's field table.
// ---------------------------------------------------------------------------

/** The search operators the `_search` endpoint accepts (case-insensitive). */
private val SEARCH_OPERATORS = listOf("EQUALS", "CONTAINS", "IN")

/**
 * Searchable fields mapped to the operator the API supports for each, taken verbatim from the v2
 * `_search` spec's field table. `IN` may additionally be used with an array value to match any of
 * several values for a given field.
 */
private val SEARCHABLE_FIELD_OPERATORS = linkedMapOf(
    "title" to "CONTAINS",
    "actor_asset_hostname" to "CONTAINS",
    "actor_user_name" to "CONTAINS",
    "status" to "EQUALS",
    "source" to "EQUALS",
    "priority" to "EQUALS",
    "rrn" to "EQUALS",
    "assignee_id" to "EQUALS",
    "organization_id" to "EQUALS",
    "alert_rule_rrn" to "EQUALS",
    "alert_mitre_t_codes" to "EQUALS",
)

/** Fields `GET /investigations` and `_search` allow sorting on (v2 spec 2.3.1.0; both list the same five). */
private val SORTABLE_FIELDS = listOf(
    "created_time", "priority", "rrn",
    "alerts_most_recent_created_time", "alerts_most_recent_detection_created_time",
)

private val SEARCH_CRITERIA_DESC =
    "Array of filter criteria, all AND'ed together. Each item is " +
        "{ \"field\": string, \"operator\": \"EQUALS\"|\"CONTAINS\"|\"IN\", \"value\": any } " +
        "(use operator IN with an array value to match any of several values). Searchable fields and " +
        "the operator each supports: " +
        SEARCHABLE_FIELD_OPERATORS.entries.joinToString(", ") { "${it.key} (${it.value})" } +
        ". source is one of ${SOURCE_FILTER_VALUES.joinToString(", ")}; the API rejects MANUAL" +
        ". Example: [{\"field\":\"status\",\"operator\":\"EQUALS\",\"value\":\"OPEN\"}," +
        "{\"field\":\"title\",\"operator\":\"CONTAINS\",\"value\":\"phishing\"}]."

private val SEARCH_SORT_DESC =
    "Array of sort objects { \"field\": string, \"order\": \"ASC\"|\"DESC\" }. Sortable fields: " +
        SORTABLE_FIELDS.joinToString(", ") + "."

/** The string content of a JSON object's primitive property, or null if absent/non-primitive. */
private fun JsonObject.primitiveText(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/**
 * Structurally validate `_search` criteria before the API call, so malformed field/operator/value
 * items produce an actionable message instead of a raw API 400. Field names are documented, not
 * hard-restricted, so newly-added searchable fields keep working.
 */
private fun validateSearchCriteria(search: JsonArray?) {
    search?.forEachIndexed { i, element ->
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("search[$i] must be an object { field, operator, value }.")
        if (obj.primitiveText("field").isNullOrBlank()) {
            throw IllegalArgumentException("search[$i].field is required.")
        }
        val operator = obj.primitiveText("operator")
        if (operator == null || operator.uppercase() !in SEARCH_OPERATORS) {
            throw IllegalArgumentException(
                "search[$i].operator must be one of ${SEARCH_OPERATORS.joinToString(", ")} (${echoToken(operator)}).",
            )
        }
        if (obj["value"].let { it == null || it is JsonNull }) {
            throw IllegalArgumentException("search[$i].value is required.")
        }
    }
}

/** Structurally validate `_search` sort objects. */
private fun validateSort(sort: JsonArray?) {
    sort?.forEachIndexed { i, element ->
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("sort[$i] must be an object { field, order }.")
        if (obj.primitiveText("field").isNullOrBlank()) {
            throw IllegalArgumentException("sort[$i].field is required.")
        }
        val order = obj.primitiveText("order")
        if (order == null || order.uppercase() !in listOf("ASC", "DESC")) {
            throw IllegalArgumentException("sort[$i].order must be ASC or DESC (${echoToken(order)}).")
        }
    }
}

/** Registers the InsightIDR API v2 Investigations tools. */
fun Server.registerInvestigationV2Tools(client: Rapid7Client) {

    apiTool(
        name = "list_investigations",
        description = "List InsightIDR investigations (API v2). Supports filtering by status, source, " +
            "priority, assignee, tags, and a time window, with pagination and sorting. Without start_time " +
            "the API returns only investigations created in the last 28 days.",
        readOnly = true,
        inputSchema = toolSchema {
            pagingParams("Number of investigations per page (max 100). Defaults to 20.", maxSize = 100, defaultSize = 20)
            stringParam("statuses", "Comma-separated statuses to include (OPEN, INVESTIGATING, WAITING, CLOSED).")
            stringParam(
                "sources",
                "Comma-separated investigation sources to include (${SOURCE_FILTER_VALUES.joinToString(", ")}). " +
                    "The API rejects MANUAL.",
            )
            stringParam("priorities", "Comma-separated priorities to include (UNSPECIFIED, LOW, MEDIUM, HIGH, CRITICAL).")
            stringParam("assignee_email", "Filter to investigations assigned to this user email.")
            // The three defaults below are the v2 spec's (2.3.1.0) for GET /investigations; the server
            // sends none of them, so the API's own apply. Not measured live. Left unsaid, "only
            // investigations created at/after this time" read as no lower bound when omitted, and a
            // question about an older open investigation got a confident "there is none".
            stringParam(
                "start_time",
                "ISO-8601 timestamp; only investigations created at/after this time. Defaults to 28 days ago.",
            )
            stringParam(
                "end_time",
                "ISO-8601 timestamp; only investigations created at/before this time. Defaults to the current time.",
            )
            stringParam("tags", "Comma-separated tags to filter by.")
            stringParam(
                "sort",
                "Sort expression 'field,ASC|DESC' (${SORTABLE_FIELDS.joinToString(", ")}), e.g. " +
                    "'created_time,DESC'. Defaults to 'priority,DESC'.",
            )
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        client.request(
            HttpMethod.Get,
            "/idr/v2/investigations",
            query = pagingQuery(args) + query(
                "statuses" to args.stringOrNull("statuses"),
                "sources" to args.stringOrNull("sources"),
                "priorities" to args.stringOrNull("priorities"),
                "assignee.email" to args.stringOrNull("assignee_email"),
                "start_time" to args.stringOrNull("start_time"),
                "end_time" to args.stringOrNull("end_time"),
                "tags" to args.stringOrNull("tags"),
                "sort" to args.stringOrNull("sort"),
                MULTI_CUSTOMER_QUERY to args.booleanOrNull(MULTI_CUSTOMER_ARG),
            ),
        ).toToolResult()
    }

    apiTool(
        name = "get_investigation",
        description = "Get a single InsightIDR investigation by its id or RRN (API v2).",
        readOnly = true,
        inputSchema = toolSchema("id") {
            stringParam("id", ID_DESC)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        client.request(HttpMethod.Get, "/idr/v2/investigations/${seg(id)}", query = multiCustomerQuery(args)).toToolResult()
    }

    apiTool(
        name = "search_investigations",
        description = "Search and filter investigations with structured field/operator/value criteria and " +
            "sorting over a created_time window (API v2 _search).",
        readOnly = true,
        inputSchema = toolSchema {
            objectArrayParam("search", SEARCH_CRITERIA_DESC)
            objectArrayParam("sort", SEARCH_SORT_DESC)
            stringParam("start_time", "ISO-8601 start of the created_time window. Defaults to 28 days ago.")
            stringParam("end_time", "ISO-8601 end of the created_time window. Defaults to the current time.")
            pagingParams("Page size (max 100). Defaults to 20.", maxSize = 100, defaultSize = 20)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val search = args.arrayOrNull("search")
        val sort = args.arrayOrNull("sort")
        validateSearchCriteria(search)
        validateSort(sort)
        val body = buildJsonObject {
            putOpt("search", search)
            putOpt("sort", sort)
            putOpt("start_time", args.stringOrNull("start_time"))
            putOpt("end_time", args.stringOrNull("end_time"))
        }
        client.request(
            HttpMethod.Post,
            "/idr/v2/investigations/_search",
            query = pagingQuery(args) + query(MULTI_CUSTOMER_QUERY to args.booleanOrNull(MULTI_CUSTOMER_ARG)),
            jsonBody = body,
        ).toToolResult()
    }

    apiTool(
        name = "create_investigation",
        description = "Create a new InsightIDR investigation (API v2).",
        inputSchema = toolSchema("title") {
            stringParam("title", "The name of the investigation.")
            stringParam("status", "Initial status. Defaults to OPEN.", enum = CREATE_STATUS_VALUES)
            stringParam("priority", "Initial priority. Defaults to UNSPECIFIED.", enum = PRIORITY_VALUES)
            stringParam("disposition", "Initial disposition. Defaults to UNDECIDED.", enum = DISPOSITION_BODY_VALUES)
            stringParam("assignee_email", "Email of the user to assign the investigation to.")
        },
    ) { args ->
        val body = buildJsonObject {
            put("title", args.requireString("title"))
            putOpt("status", args.stringOrNull("status"))
            putOpt("priority", args.stringOrNull("priority"))
            putOpt("disposition", args.stringOrNull("disposition"))
            putOpt("assignee", args.assigneeObject())
        }
        client.request(HttpMethod.Post, "/idr/v2/investigations", jsonBody = body).toToolResult()
    }

    apiTool(
        name = "update_investigation",
        description = "Update fields on an existing investigation (API v2). Omitted fields are left unchanged.",
        inputSchema = toolSchema("id") {
            stringParam("id", ID_DESC)
            stringParam("title", "New title.")
            stringParam("status", "New status.", enum = STATUS_VALUES)
            stringParam("priority", "New priority.", enum = PRIORITY_VALUES)
            stringParam("disposition", "New disposition.", enum = DISPOSITION_PATH_VALUES)
            stringParam(
                "assignee_email",
                "Email of the user to assign; use an empty string to unassign. Omitted or null leaves the " +
                    "assignee unchanged.",
            )
            stringParam(
                "threat_command_close_reason",
                "Threat Command close reason (only for Threat Command investigations being closed).",
                enum = THREAT_COMMAND_REASONS,
            )
            stringParam("threat_command_free_text", "Additional free text when closing a Threat Command investigation.")
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        val body = buildJsonObject {
            putOpt("title", args.stringOrNull("title"))
            putOpt("status", args.stringOrNull("status"))
            putOpt("priority", args.stringOrNull("priority"))
            putOpt("disposition", args.stringOrNull("disposition"))
            // Per the spec, unassigning requires assignee.email = null; an empty (or blank) STRING maps to
            // that. JSON null does not: it means "not given", as it does for every other optional argument
            // here, and clients that serialize every schema property send it for the ones the model left
            // out - which, read as "unassign", removed the analyst from an investigation that was only
            // being renamed. Anything else that is not a string is refused rather than guessed at.
            args.elementOrNull("assignee_email")?.let { email ->
                require(email is JsonPrimitive && email.isString) {
                    "'assignee_email' must be a string: an email to assign, or an empty string to unassign."
                }
                putJsonObject("assignee") {
                    if (email.content.isBlank()) put("email", JsonNull) else put("email", email.content)
                }
            }
            putOpt("threat_command_close_reason", args.stringOrNull("threat_command_close_reason"))
            putOpt("threat_command_free_text", args.stringOrNull("threat_command_free_text"))
        }
        client.request(
            HttpMethod.Patch,
            "/idr/v2/investigations/${seg(id)}",
            query = multiCustomerQuery(args),
            jsonBody = body,
        ).toToolResult()
    }

    apiTool(
        name = "set_investigation_status",
        description = "Set an investigation's status (API v2). When closing, optional disposition and Threat " +
            "Command close details may be supplied.",
        inputSchema = toolSchema("id", "status") {
            stringParam("id", ID_DESC)
            stringParam("status", "The new status.", enum = STATUS_VALUES)
            stringParam("disposition", "Disposition to set (only applied when closing).", enum = DISPOSITION_PATH_VALUES)
            stringParam("threat_command_close_reason", "Threat Command close reason.", enum = THREAT_COMMAND_REASONS)
            stringParam("threat_command_free_text", "Additional free text for a Threat Command close.")
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        val status = args.requireString("status")
        val body = buildJsonObject {
            putOpt("disposition", args.stringOrNull("disposition"))
            putOpt("threat_command_close_reason", args.stringOrNull("threat_command_close_reason"))
            putOpt("threat_command_free_text", args.stringOrNull("threat_command_free_text"))
        }
        client.request(
            HttpMethod.Put,
            "/idr/v2/investigations/${seg(id)}/status/${seg(status)}",
            query = multiCustomerQuery(args),
            // The new status travels in the path; the body only carries optional close metadata, and
            // its requestBody is the one operation in the v2 spec not marked required. Send no body
            // at all rather than an empty {} when the caller supplied none of those fields.
            jsonBody = body.takeIf { it.isNotEmpty() },
        ).toToolResult()
    }

    apiTool(
        name = "set_investigation_priority",
        description = "Set an investigation's priority (API v2).",
        inputSchema = toolSchema("id", "priority") {
            stringParam("id", ID_DESC)
            stringParam("priority", "The new priority.", enum = PRIORITY_VALUES)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        val priority = args.requireString("priority")
        client.request(
            HttpMethod.Put,
            "/idr/v2/investigations/${seg(id)}/priority/${seg(priority)}",
            query = multiCustomerQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "set_investigation_disposition",
        description = "Set an investigation's disposition (API v2).",
        inputSchema = toolSchema("id", "disposition") {
            stringParam("id", ID_DESC)
            stringParam("disposition", "The new disposition.", enum = DISPOSITION_PATH_VALUES)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        val disposition = args.requireString("disposition")
        client.request(
            HttpMethod.Put,
            "/idr/v2/investigations/${seg(id)}/disposition/${seg(disposition)}",
            query = multiCustomerQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "assign_investigation",
        description = "Assign a user to an investigation by email (API v2).",
        inputSchema = toolSchema("id", "user_email_address") {
            stringParam("id", ID_DESC)
            stringParam("user_email_address", "Email address of the user to assign.")
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val id = args.requireString("id")
        val body = buildJsonObject { put("user_email_address", args.requireString("user_email_address")) }
        client.request(
            HttpMethod.Put,
            "/idr/v2/investigations/${seg(id)}/assignee",
            query = multiCustomerQuery(args),
            jsonBody = body,
        ).toToolResult()
    }

    apiTool(
        name = "bulk_close_investigations",
        description = "Close multiple investigations in bulk by source and time window (API v2). Closes " +
            "every investigation matching the window, which is unbounded unless " +
            "max_investigations_to_close is set.",
        // Closes an unbounded set in one call, so a client that confirms destructive tools should get
        // the chance to confirm — more so than remove_alert_from_investigation, which unlinks one alert.
        destructive = true,
        inputSchema = toolSchema("source", "from", "to") {
            // Deliberately NOT an enum. The spec's enum for this body is the single string
            // "ALERT,MANUAL,HUNT", and the read endpoints were measured to reject MANUAL and to accept
            // USER and AUTOMATION (see SOURCE_FILTER_VALUES). This endpoint has not been measured, and a
            // hard enum built on either list could refuse a value it accepts.
            stringParam(
                "source",
                "Investigation source whose investigations should be closed. The spec lists ALERT, MANUAL, " +
                    "HUNT; the list and search endpoints instead accept ${SOURCE_FILTER_VALUES.joinToString(", ")} " +
                    "and reject MANUAL. Which of the two this endpoint follows has not been measured, so the " +
                    "value is sent as given.",
            )
            stringParam("from", "ISO-8601 timestamp; close investigations created at/after this time.")
            stringParam("to", "ISO-8601 timestamp; close investigations created at/before this time.")
            stringParam("alert_type", "Category of alert types to close (required for some sources).")
            stringParam("disposition", "Disposition to set on closed investigations. Defaults to NOT_APPLICABLE.", enum = DISPOSITION_BODY_VALUES)
            stringParam("detection_rule_rrn", "Only close investigations associated with this detection rule RRN.")
            integerParam(
                "max_investigations_to_close",
                "Optional safety limit on how many this request may close. If the limit is exceeded the " +
                    "API returns a 400 error. When omitted there is no maximum. Minimum 0.",
                min = 0,
            )
        },
    ) { args ->
        // Read FIRST, and strictly: see strictIntOrNull. This is what stands between "close these 25"
        // and "close every investigation in the window".
        val limit = args.strictIntOrNull("max_investigations_to_close", min = 0)
        val body = buildJsonObject {
            put("source", args.requireString("source"))
            put("from", args.requireString("from"))
            put("to", args.requireString("to"))
            putOpt("alert_type", args.stringOrNull("alert_type"))
            putOpt("disposition", args.stringOrNull("disposition"))
            putOpt("detection_rule_rrn", args.stringOrNull("detection_rule_rrn"))
            putOpt("max_investigations_to_close", limit)
        }
        // Note: the bulk_close operation does not define a multi-customer query parameter in the spec.
        client.request(HttpMethod.Post, "/idr/v2/investigations/bulk_close", jsonBody = body).toToolResult()
    }

    apiTool(
        name = "list_investigation_alerts",
        description = "List the alerts associated with a specific investigation (API v2).",
        readOnly = true,
        inputSchema = toolSchema("identifier") {
            stringParam("identifier", ID_DESC)
            pagingParams("Page size (max 100). Defaults to 20.", maxSize = 100, defaultSize = 20)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val identifier = args.requireString("identifier")
        client.request(
            HttpMethod.Get,
            "/idr/v2/investigations/${seg(identifier)}/alerts",
            query = pagingQuery(args) + multiCustomerQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "get_investigation_product_alerts",
        description = "Get the list of Rapid7 product alerts associated with a specific investigation (API v2).",
        readOnly = true,
        inputSchema = toolSchema("identifier") {
            stringParam("identifier", ID_DESC)
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val identifier = args.requireString("identifier")
        client.request(
            HttpMethod.Get,
            "/idr/v2/investigations/${seg(identifier)}/rapid7-product-alerts",
            query = multiCustomerQuery(args),
        ).toToolResult()
    }

    apiTool(
        name = "remove_alert_from_investigation",
        description = "Remove (disassociate) an alert from an investigation (API v2).",
        destructive = true,
        inputSchema = toolSchema("identifier", "alert_rrn") {
            stringParam("identifier", ID_DESC)
            stringParam("alert_rrn", "The RRN of the alert to remove.")
            booleanParam(MULTI_CUSTOMER_ARG, MULTI_CUSTOMER_DESC)
        },
    ) { args ->
        val identifier = args.requireString("identifier")
        val alertRrn = args.requireString("alert_rrn")
        client.request(
            HttpMethod.Delete,
            "/idr/v2/investigations/${seg(identifier)}/alerts/${seg(alertRrn)}",
            query = multiCustomerQuery(args),
        ).toToolResult()
    }
}
