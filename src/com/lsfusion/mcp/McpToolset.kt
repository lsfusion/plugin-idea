package com.lsfusion.mcp

import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.io.HttpRequests
import com.lsfusion.lang.meta.MetaChangeDetector
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.HttpURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlin.coroutines.coroutineContext

@Serializable
data class FindElementCodePart(
    @property:McpDescription(description = "Element location in source. Format: `<module>(<line>:<col>)` (1-based), e.g. `MyModule(10:5)`.")
    val location: String? = null,
    @property:McpDescription(description = "Element source code snippet. May be shortened depending on output size limits.")
    val code: String? = null,
    @property:McpDescription(description = "Stack of enclosing `META` blocks (headers), from nearest to farthest. Omitted when element is not inside `META`.")
    val metacodeStack: List<String>? = null,
)

@Serializable
data class FindElementItem(
    /** `LSFMCPDeclaration.ElementType.apiName` (e.g. `property`, `class`, ...). */
    @property:McpDescription(description = "Element type, e.g. `property`, `class`, `action`, ...")
    val type: String? = null,
    /** Canonical name (best-effort), when available. */
    @property:McpDescription(description = "Canonical element name (best-effort). Omitted for unnamed statements.")
    val name: String? = null,
    /** Additional names (e.g. from `EXTEND`), canonical names. */
    @property:McpDescription(description = "Additional canonical names for the same declaration (e.g. from `EXTEND`).")
    val moreNames: List<String>? = null,

    // Main statement code part (same fields as in `extends[*]`).
    @property:McpDescription(description = "Location of the main statement. Format: `<module>(<line>:<col>)` (1-based).")
    val location: String? = null,
    @property:McpDescription(description = "Main statement code snippet. May be shortened depending on output size limits.")
    val code: String? = null,
    @property:McpDescription(description = "Stack of enclosing `META` blocks for the main statement (headers), from nearest to farthest.")
    val metacodeStack: List<String>? = null,

    /** Code fragments of the element's extensions (without `type`/`name`). */
    @property:McpDescription(description = "Extensions of the element, each with its own `location`, `code` and `metacodeStack`: the implementations of an `ABSTRACT` property or action (`+=`, `ACTION+`), `EXTEND` statements and form `DESIGN`s. Looked up in all of `scope`, also outside `modules`. Only the first ones, the same limit for each element, or none if the answer does not fit into `maxSymbols` with all of them: `extendsTotal` is then their number.")
    val extends: List<FindElementCodePart>? = null,
    @property:McpDescription(description = "How many extensions the element has, when `extends` does not hold them all for lack of room: raise `maxSymbols` or narrow the search to get them. `neighbors` never have `extends`: search for the element itself to get them.")
    val extendsTotal: Int? = null,
)

@Serializable
data class FindElementsResult(
    @property:McpDescription(description = "Found elements (each item represents one declaration plus its extensions in `extends`).")
    val items: List<FindElementItem>,
    @property:McpDescription(description = "Elements that surround the found ones in the code of their modules, the nearest first, when an uncut answer is shorter than `minSymbols`: whether or not they match the filters, each with its code shortened and, of its extensions, only their number in `extendsTotal`.")
    val neighbors: List<FindElementItem>? = null,
    @property:McpDescription(description = "Optional single-line meta reason (e.g. `too long - timeout hit`, `too large - max symbols hit`). With `relatedElements`, `too long - timeout hit` goes on to tell how far the search got: that all directly related elements are found, or the locations of the given elements whose directly related ones are not all found.")
    val meta: String? = null,
    @property:McpDescription(description = "List of errors encountered during search (e.g. timeouts, internal errors).")
    val errors: List<String>? = null,
)

@Serializable
data class RemoteDocItem(
    @property:McpDescription(description = "Chunk origin (e.g. documentation-language, documentation-paradigm).")
    val source: String,
    @property:McpDescription(description = "Retrieved text snippet.")
    val text: String,
    @property:McpDescription(description = "Cosine similarity to the query. It orders THIS response and means nothing outside it: the number has no absolute scale, so comparing it against one from another call, or against a remembered figure, compares nothing. Read it as rank, not as confidence — a high score does not establish that a chunk answers the question, and a low one does not establish that the documentation lacks it. That is measured, not cautious: among chunks whose retrieval agents later reported on, the ones they called misleading did not score lower than the ones they called helpful. Whether a chunk answers your question is decided by reading it. NULL when no query was given — an article traversal has nothing to be similar to, and inventing a number would make document order look like a ranking; when it is null the list is in document order, when it is set the list is ranked by it, descending.")
    val score: Double? = null,
    // Nullable for the same reason `id` is: an older server does not send it.
    @property:McpDescription(description = "Which of the submitted queries this chunk answers; null when only one was submitted.")
    val query: String? = null,
    // Nullable with a default, deliberately: `ignoreUnknownKeys = true` protects an old
    // plugin talking to a new server, and the nullable default protects a new plugin
    // talking to an older server that does not send `id` yet — a non-null field would
    // make the new plugin fail to decode the old server's response.
    @property:McpDescription(description = "Stable chunk id, shaped `<article>::<section>`. Two uses, and the second is the one worth knowing: pass it in `exclude_ids` to keep this chunk out of a follow-up call, or pass it as `article` — unchanged, section and all — to read the WHOLE article this chunk came from. A chunk cannot show you the constraint it depends on, the case it omits, or the table it points at; those sit elsewhere in the same article. Reaching for the article is the cheap move there. Searching again with different wording is the expensive one.")
    val id: String? = null,
)

@Serializable
data class RetrieveDocsOutput(
    @property:McpDescription(description = "Relevant chunks returned from the RAG store.")
    val docs: List<RemoteDocItem>,
    @property:McpDescription(description = "Whether this response is the whole answer, and what to do when it is not. Always present, always a sentence, because the decision it drives — page again, or stop — is one a number leaves the reader to infer. It opens with a fixed label: COMPLETE, MORE, ARTICLE_COMPLETE, ARTICLE_PARTIAL or ARTICLE_NONE. Counts stay inside it; the log keeps them separately for us.")
    val status: String = "",
)

// A string parameter whose value is forwarded as the agent sent it: retrieve_docs' `query` / `article` (central
// also takes a list there, and its `status` asks for one, `article=[...]`) and find_elements' CSV parameters
// (agents often send a list of strings; MCPSearchUtils reads them and rejects other shapes). Decoded as a String,
// a list fails inside mcpserver with an IDE error ("Index -1 out of bounds for length 0") before the tool runs.
// The descriptor is String's own, so the schema is exactly a String parameter's.
@Serializable(with = JsonValueArg.Serializer::class)
class JsonValueArg(val raw: JsonElement) {
    object Serializer : KSerializer<JsonValueArg> {
        override val descriptor: SerialDescriptor = String.serializer().descriptor

        override fun serialize(encoder: Encoder, value: JsonValueArg) = (encoder as JsonEncoder).encodeJsonElement(value.raw)

        override fun deserialize(decoder: Decoder) = JsonValueArg((decoder as JsonDecoder).decodeJsonElement())
    }
}


// report_feedback DTOs — mirror mcp/tools/feedback.py. The input ones only describe the tool's schema:
// the report itself is forwarded as the agent sent it (see FeedbackReportArg) and central validates it.
// The IDE schema has no `default`, `maxLength` or `maxItems` keyword, so the descriptions state the
// defaults, and central's caps on a report as `At most <n> characters` / `At most <n> entries`
// (central refuses a report over one; mcp's drift test compares these with central's).
// Descriptions need the `property:` target: on a constructor `val` a plain annotation goes to
// the parameter, and the schema reads only the property's serial annotations.
@Serializable
data class FbExpectation(
    @property:McpDescription(description = "What the agent expected (depersonalized). At most 2000 characters.") val expected: String,
    @property:McpDescription(description = "What actually happened (depersonalized). At most 2000 characters.") val actual: String,
)

@Serializable
data class FbEvalError(
    @property:McpDescription(description = "The error text (depersonalized). At most 4000 characters.") val message: String,
    @property:McpDescription(description = "Where it surfaced. Default: unknown.") val phase: FbEvalPhase = FbEvalPhase.UNKNOWN,
    @SerialName("code_excerpt")
    @property:McpDescription(description = "Tiny abstracted snippet if essential — NO full source / project code. At most 2000 characters.") val codeExcerpt: String? = null,
    @SerialName("normalized_message")
    @property:McpDescription(description = "Optional normalized form (ids/literals stripped) for clustering. At most 2000 characters.") val normalizedMessage: String? = null,
)

@Serializable
data class FbRetrieveQuery(
    @property:McpDescription(description = "The query text. At most 2000 characters.") val query: String,
    @SerialName("returned_sources")
    @property:McpDescription(description = "Doc branches/files it surfaced, if noted. At most 30 entries.") val returnedSources: List<String>? = null,
    @property:McpDescription(description = "How useful the result was for this error.") val usefulness: FbUsefulness? = null,
)

@Serializable
data class FbRecommendation(
    @SerialName("primary_target")
    @property:McpDescription(description = "Main artifact to change.") val primaryTarget: FbTargetArtifact,
    @SerialName("secondary_targets")
    @property:McpDescription(description = "Other plausibly-affected artifacts. At most 30 entries.") val secondaryTargets: List<FbTargetArtifact> = emptyList(),
    @SerialName("suggested_change")
    @property:McpDescription(description = "Concrete suggestion (depersonalized). At most 4000 characters.") val suggestedChange: String,
    @property:McpDescription(description = "How confident the agent is. Default: medium.") val confidence: FbConfidence = FbConfidence.MEDIUM,
    @property:McpDescription(description = "Why, briefly. At most 2000 characters.") val rationale: String? = null,
)

@Serializable
data class FbToolContext(
    @SerialName("eval_server_kind")
    @property:McpDescription(description = "Eval server kind. At most 100 characters.") val evalServerKind: String? = null,
    @SerialName("eval_server_version")
    @property:McpDescription(description = "Eval server version. At most 100 characters.") val evalServerVersion: String? = null,
)

@Serializable
data class FeedbackReportInput(
    @SerialName("agent_journey_id")
    @property:McpDescription(description = "Agent-generated id grouping this task's errors/queries. At most 200 characters.") val agentJourneyId: String,
    @SerialName("signal_type")
    @property:McpDescription(description = "What kind of reinforcement signal this is (routing hint, not the decision).") val signalType: FbSignalType,
    @SerialName("problem_summary")
    @property:McpDescription(description = "Short depersonalized task description. At most 2000 characters.") val problemSummary: String,
    @property:McpDescription(description = "Suggested fix (a hint for triage, not a decision).") val recommendation: FbRecommendation,
    @property:McpDescription(description = "For expectation-mismatch/unclear-error: expected vs actual.") val expectation: FbExpectation? = null,
    @SerialName("eval_errors")
    @property:McpDescription(description = "Errors hit while running lsFusion code via eval. At most 50 entries.") val evalErrors: List<FbEvalError> = emptyList(),
    @SerialName("retrieve_queries")
    @property:McpDescription(description = "retrieve_docs queries tried while fixing the error. At most 50 entries.") val retrieveQueries: List<FbRetrieveQuery> = emptyList(),
    @SerialName("retrieved_docs_summary")
    @property:McpDescription(description = "Short PUBLIC summaries of retrieved docs (no chunk bodies). At most 30 entries.") val retrievedDocsSummary: List<String> = emptyList(),
    @SerialName("final_outcome")
    @property:McpDescription(description = "How the task ended (guards against survivorship bias). Default: unknown.") val finalOutcome: FbFinalOutcome = FbFinalOutcome.UNKNOWN,
    @SerialName("tool_context")
    @property:McpDescription(description = "Optional eval-server context.") val toolContext: FbToolContext? = null,
    @SerialName("client_dedup_hint")
    @property:McpDescription(description = "Optional agent hint; the SERVER computes the canonical dedup_fingerprint. At most 200 characters.") val clientDedupHint: String? = null,
    @SerialName("lsfusion_version")
    @property:McpDescription(description = "lsFusion version, if known. At most 100 characters.") val lsfusionVersion: String? = null,
    @SerialName("deployment_kind")
    @property:McpDescription(description = "Deployment kind, if known. At most 100 characters.") val deploymentKind: String? = null,
    @property:McpDescription(description = "Reporting agent and model, e.g. 'claude-code, claude-opus-4-5'. At most 100 characters.") val agent: String? = null,
    @SerialName("n_eval_attempts")
    @property:McpDescription(description = "Number of eval attempts.") val nEvalAttempts: Int? = null,
)

@Serializable
data class FeedbackOutput(
    @SerialName("report_id")
    @property:McpDescription(description = "Server-assigned id for this submission.") val reportId: String,
    // A String, not an enum: a status the central server adds later must still decode.
    @property:McpDescription(description = "Outcome: recorded|disabled|rejected.") val status: String,
    @SerialName("dedup_fingerprint")
    @property:McpDescription(description = "Server-computed clustering fingerprint (when recorded).") val dedupFingerprint: String? = null,
    @property:McpDescription(description = "Reason when disabled/rejected.") val detail: String? = null,
)

// The value sets of the fields above; each entry's @SerialName is the wire value. They stay below
// `data class FbExpectation`: central's drift test (mcp/tools/tests/test_proxy_schema_drift.py)
// looks for the report_feedback declarations from there to the toolset class.
@Serializable
enum class FbSignalType {
    @SerialName("doc-gap") DOC_GAP,
    @SerialName("expectation-mismatch") EXPECTATION_MISMATCH,
    @SerialName("unclear-error") UNCLEAR_ERROR,
    @SerialName("missing-capability") MISSING_CAPABILITY,
    @SerialName("rag-retrieval") RAG_RETRIEVAL,
    @SerialName("other") OTHER,
}

@Serializable
enum class FbTargetArtifact {
    @SerialName("how-to") HOW_TO,
    @SerialName("rules") RULES,
    @SerialName("brief") BRIEF,
    @SerialName("paradigm") PARADIGM,
    @SerialName("language") LANGUAGE,
    @SerialName("code-bug") CODE_BUG,
    @SerialName("rag-retrieval") RAG_RETRIEVAL,
    @SerialName("eval-error-message") EVAL_ERROR_MESSAGE,
}

@Serializable
enum class FbConfidence {
    @SerialName("low") LOW,
    @SerialName("medium") MEDIUM,
    @SerialName("high") HIGH,
}

@Serializable
enum class FbEvalPhase {
    @SerialName("syntax") SYNTAX,
    @SerialName("semantic") SEMANTIC,
    @SerialName("runtime") RUNTIME,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
enum class FbUsefulness {
    @SerialName("helpful") HELPFUL,
    @SerialName("irrelevant") IRRELEVANT,
    @SerialName("misleading") MISLEADING,
    @SerialName("incomplete") INCOMPLETE,
}

@Serializable
enum class FbFinalOutcome {
    @SerialName("fixed") FIXED,
    @SerialName("not_fixed") NOT_FIXED,
    @SerialName("workaround") WORKAROUND,
    @SerialName("abandoned") ABANDONED,
    @SerialName("unknown") UNKNOWN,
}

// The tool parameter: FeedbackReportInput's schema, while the value is the report object exactly as
// the agent sent it, forwarded unchanged. A value or field central adds after this plugin's release
// then still reaches it, and central's validation error, which names every bad field with its
// allowed values, reaches the agent. mcpserver reports any decoding exception other than
// McpExpectedError as an IDE error blamed on the plugin, so a report that is not an object becomes
// a tool error here.
@Serializable(with = FeedbackReportArg.Serializer::class)
class FeedbackReportArg(val raw: JsonObject) {
    object Serializer : KSerializer<FeedbackReportArg> {
        override val descriptor: SerialDescriptor =
            SerialDescriptor("com.lsfusion.mcp.FeedbackReportArg", FeedbackReportInput.serializer().descriptor)

        override fun serialize(encoder: Encoder, value: FeedbackReportArg) = (encoder as JsonEncoder).encodeJsonElement(value.raw)

        override fun deserialize(decoder: Decoder): FeedbackReportArg = FeedbackReportArg(
            (decoder as JsonDecoder).decodeJsonElement() as? JsonObject
                ?: throw RemoteMcpClient.mcpExpectedError("Invalid report: expected a JSON object")
        )
    }
}


/**
 * MCP toolset for IntelliJ MCP Server plugin.
 *
 * NOTE: Implemented in Kotlin so that JetBrains `mcpserver` (which uses Kotlin reflection
 * for schema generation) can expose stable parameter names in `tools/list`.
 *
 * TODO (AI agent task): Keep the list of proxied tools from https://ai.lsfusion.org/mcp up to date.
 * IMPORTANT: When updating AI tools, ensure that both McpBaseService.java and McpToolset.kt are synchronized.
 * These tools are proxied from https://ai.lsfusion.org, and their descriptors must be manually updated in both files.
 *
 * Background:
 * - We intentionally expose remote MCP tools as explicit local tools (not a generic JSON-RPC proxy),
 *   so IntelliJ MCP `tools/list` shows stable names, descriptions, and proper input/output schemas.
 * - The remote server uses MCP sessions: you MUST call `initialize` first and then pass the
 *   `mcp-session-id` header on subsequent requests.
 * - The remote server requires `Accept: application/json, text/event-stream` and may still respond
 *   with SSE (`text/event-stream`), so we extract JSON from the first `data:` line.
 *
 * How to refresh when remote tools/schemas change:
 * 1) Fetch remote tool descriptors:
 *    - POST https://ai.lsfusion.org/mcp method=`initialize` to obtain `mcp-session-id` header.
 *    - POST method=`tools/list` with `mcp-session-id` and required Accept header.
 * 2) Compare remote `tools[*].name`, `description`, `inputSchema`, and `outputSchema` with the local
 *    wrappers (currently: `lsfusion_retrieve_docs`, `lsfusion_get_guidance`, `lsfusion_report_feedback`).
 * 3) For each tool:
 *    - Update/add a corresponding `@McpTool` wrapper method.
 *    - Update/add `@Serializable` DTOs with `@property:McpDescription` on ALL fields: on a constructor `val`
 *      a plain annotation goes to the parameter, and the schema never shows that description.
 *    - Keep parsing tolerant (`ignoreUnknownKeys = true`) because remote schemas can evolve.
 * 4) Validate manually by running IDEA MCP `tools/list` and checking that parameter names and
 *    input/output schemas match expectations.
 */
class McpToolset : com.intellij.mcpserver.McpToolset {

    private val json = Json {
        // Remote tools and MCPSearchUtils JSON may evolve; keep MCP robust.
        ignoreUnknownKeys = true
    }


    private fun callRemoteToolResultJson(toolName: String, arguments: JSONObject): JsonElement {
        val res = RemoteMcpClient.callRemoteTool(toolName, arguments)
        return try {
            json.parseToJsonElement(res)
        } catch (e: Exception) {
            JsonPrimitive(res)
        }
    }

    private suspend fun getProjectFromMcpCallContextOrNull(): Project? {
        // `mcpserver` exposes call info in coroutine context, but the helper lives in its own jar.
        // To keep compilation working even when the helper jar isn't on the build classpath,
        // access it reflectively.
        return try {
            val kt = Class.forName("com.intellij.mcpserver.McpCallInfoKt")
            val m = kt.getMethod("getProjectOrNull", kotlin.coroutines.CoroutineContext::class.java)
            m.invoke(null, coroutineContext) as? Project
        } catch (_: Throwable) {
            null
        }
    }

    private fun mcpExpectedError(message: String): McpExpectedError {
        return RemoteMcpClient.mcpExpectedError(message)
    }

    @McpTool(name = "lsfusion_find_elements")
    @McpDescription(description = "Find and inspect lsFusion elements. Use it rather than a text search to learn which element a name is, what a property or an action takes, where an element is declared, what there is for a class or in a module, what uses an element or extends it; use a text search for the lines a text is in, a comment, or a file that is not lsFusion code. Results are prioritized (first what the given `modules` declare or extend and what `names` gives whole, then the rest; in each, the nearest first — to `relatedElements`, by the links between; of `classes`, what takes the class itself before what takes its parents —, then modules/classes > properties > actions > forms > others) and automatically truncated to a 'brief' (keeping key parts) to fit maxSymbols. Combine the filters you know in one call. If what you need is not in a complete answer, search with fewer filters or by `relatedElements`; if the call times out, or `meta` has `too long - timeout hit` (the search has ${MCPSearchUtils.TIMEOUT_SECS} s), with narrower ones (`modules`, `requiredModules: false`, `elementTypes`). A found `ABSTRACT` property or action comes with all its implementations in `extends` (if they do not fit, only with the first ones or none, and their number in `extendsTotal`): they are looked up in all of `scope`, also outside `modules`.")
    @Suppress("unused")
    suspend fun findElements(
        @McpDescription(description = "lsFusion module filter as CSV (comma-separated) or a list of strings, e.g. `ModuleA, ModuleB` or `[\"ModuleA\", \"ModuleB\"]`. Restricts the result only: `classes` and `relatedElements` are looked up in all of `scope`. A name that matches no lsFusion module in `scope` is an error.")
        modules: JsonValueArg? = null,
        @McpDescription(
            description = "Include required lsFusion modules for specified lsFusion modules (only if 'modules' is provided). Default: true."
        )
        requiredModules: Boolean = true,
        @McpDescription(
            description = "Scope filter (IDEA concept): omitted = project + libraries; `project` = project content only; otherwise, IDEA module names as CSV or a list of strings (not lsFusion modules, see `modules`). A name that is not an IDEA module is an error."
        )
        scope: JsonValueArg? = null,
        @McpDescription(
            description = "Element name filter as CSV (comma-separated) or a list of strings. A word (`sum`) is a part of the element's own name, in any case; a name with its namespace (`MyNS.sum`, `MyNS.MyClass`) is the whole canonical name, of a property or an action with its signature (`MyNS.sum[MyNS.MyClass]`) or without; anything else is a Java regex found in the element's own name. For an exact name, give `MyNS.sum` or `^sum\$`."
        )
        names: JsonValueArg? = null,
        @McpDescription(
            description = "Element code filter as CSV or a list of strings. A word (`posted`) is a part of the code of the element or of a statement extending it, in any case; anything else is a Java regex found in that code."
        )
        contains: JsonValueArg? = null,
        @McpDescription(
            description = "Element type filter as CSV or a list of strings. Allowed values: `module`, `metacode`, `class`, `property`, `action`, `form`, `navigatorElement`, `window`, `group`, `table`, `event`, `calculatedEvent`, `constraint`, `index`."
        )
        elementTypes: JsonValueArg? = null,
        @McpDescription(
            description = "Class filter as CSV or a list of strings (with namespace `MyNS.MyClass` or without `MyClass`). For property/action: matches parameter classes (best-effort). Looked up in all of `scope`, whatever `modules` is. A name that matches no class in `scope` is an error."
        )
        classes: JsonValueArg? = null,
        @McpDescription(
            description = "Related elements filter (usage-graph traversal seeds) as CSV or a list of strings. Each item is either `type:name` (named element; a property or action name may carry its signature, e.g. `property:MyNS.myProp[MyNS.A,MyNS.B]`) or `location` (unnamed element). `location` format: `<module>(<line>:<col>)`, 1-based, e.g. `MyModule(10:5)`. Looked up in all of `scope`, whatever `modules` is: with `modules`, the result is what of those modules the items use or are used by (e.g. which elements of B and C module A uses). An item that matches no element in `scope` is an error."
        )
        relatedElements: JsonValueArg? = null,
        @McpDescription(description = "Direction for ALL `relatedElements` seeds. Allowed values: `both`, `uses`, `used`. Default: `both`.")
        relatedDirection: JsonValueArg? = null,
        @McpDescription(
            description = "Additional filter objects of the same structure as the root, as a JSON array or its JSON text (e.g. `[{\"names\":\"Foo\", \"modules\" : \"MyModule\"},{\"names\":\"Bar\"}]`). Results are merged (OR)."
        )
        moreFilters: JsonValueArg? = null,
        @McpDescription(description = "An uncut answer shorter than this many JSON chars has `neighbors` too, up to this length: the elements that surround the found ones in the code of their modules, the nearest first, each shortened, with `extendsTotal` for its extensions. They do not have to match the filters. 0 for none. Default: ${MCPSearchUtils.DEFAULT_MIN_SYMBOLS}.")
        minSymbols: Int = MCPSearchUtils.DEFAULT_MIN_SYMBOLS,
        @McpDescription(description = "Approximate limit of the answer's size in JSON chars (>= 1): `/*…*/` stands for code left out. With `too large - max symbols hit` in `meta`, narrow the search or raise it. Default: ${MCPSearchUtils.DEFAULT_MAX_SYMBOLS}.")
        maxSymbols: Int = MCPSearchUtils.DEFAULT_MAX_SYMBOLS,
    ): FindElementsResult {
        // Prefer project from MCP call context (correct when multiple projects are open).
        // Fall back to "first open project" if MCP call context doesn't expose project in this build.
        val project = getProjectFromMcpCallContextOrNull()
            ?: ProjectManager.getInstance().openProjects.firstOrNull()

        if (project == null || project.isDisposed) {
            throw mcpExpectedError("No open project to run LSF MCP search on")
        }

        try {
            val query = JSONObject()
            fun putRaw(key: String, value: JsonValueArg?) {
                if (value != null) query.put(key, JSONTokener(value.raw.toString()).nextValue())
            }
            putRaw("modules", modules)
            putRaw("scope", scope)
            query.put("requiredModules", requiredModules)
            putRaw("names", names)
            putRaw("contains", contains)
            putRaw("elementTypes", elementTypes)
            putRaw("classes", classes)
            putRaw("relatedElements", relatedElements)
            putRaw("relatedDirection", relatedDirection)
            query.put("minSymbols", minSymbols)
            query.put("maxSymbols", maxSymbols)
            putRaw("moreFilters", moreFilters)

            // The IDE's MCP server cancels the job of the call when the client drops the request that carries it (closing
            // only an SSE stream does not); the search, which blocks this thread meanwhile, polls the job
            val job = coroutineContext.job
            val result = MCPSearchUtils.findElements(project, query) { job.isCancelled }
            val jsonElement = json.parseToJsonElement(result.toString())
            return json.decodeFromJsonElement<FindElementsResult>(jsonElement)
        } catch (e: McpExpectedError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Preserve user-visible error text
            throw mcpExpectedError("Invalid query or internal error: ${e.message}")
        }
    }

    @McpTool(name = "lsfusion_set_meta_visibility")
    @McpDescription(
        description = "Show (expand) or hide (collapse) generated `META` code bodies for ONE lsFusion file, without touching other files or the project-wide meta-code toggle. " +
            "`hide` collapses `@name(args){ ... }` usages back to bare `@name(args);` (the form that must be committed - a raised code-review rule rejects commits with expanded meta bodies). " +
            "`show` re-expands previously collapsed usages back to their generated body (e.g. to inspect or edit the generated code). " +
            "Works regardless of whether the file is currently open in the editor: it re-reads the file from disk first, so edits just made outside the IDE are kept, and saves the file to disk before returning, so a `hide` call is immediately safe to commit. " +
            "If the file has unsaved changes in the IDE and was also changed on disk, the call fails and changes nothing."
    )
    @Suppress("unused")
    suspend fun setMetaVisibility(
        @McpDescription(description = "Absolute path, or path relative to the project root, of the `.lsf` file.")
        path: String,
        @McpDescription(description = "`show` to expand META bodies inline; `hide` to collapse them back to bare declarations.")
        action: String,
    ): String {
        val project = getProjectFromMcpCallContextOrNull()
            ?: ProjectManager.getInstance().openProjects.firstOrNull()
            ?: throw mcpExpectedError("No open project to run on")

        val show = when (action) {
            "show" -> true
            "hide" -> false
            else -> throw mcpExpectedError("`action` must be `show` or `hide`, got: $action")
        }

        try {
            MetaChangeDetector.getInstance(project).reprocessFileForMcp(path, show)
        } catch (e: MetaChangeDetector.McpFileException) {
            throw mcpExpectedError(e.message.orEmpty())
        }
        return if (show) "Meta code shown for $path" else "Meta code hidden for $path"
    }

    @McpTool(name = "lsfusion_retrieve_docs")
    @McpDescription(description = "Search official lsFusion documentation, or read articles of it by name. TWO SELECTORS, at least one required, and which you pass decides what you get: `query` (or `queries`) alone searches all three branches by meaning and returns ranked chunks; `article` (or `articles`) alone WALKS the named articles from the top in document order — omit both `query` and `queries` to traverse; both together search inside them. Keeping a query while adding an article gets you a ranked search, not a traversal. Returns `{docs:[{id,source,text,score,query}], status}`; `status` is one sentence saying whether this response is the whole answer and, when it is not, the exact call that continues it. `score` is cosine similarity and is NULL in a traversal, which has nothing to be similar to; when it is null the list is in document order. ROUTING: reach for `article` after a search, when a chunk is on the right subject but visibly partial — the constraint it depends on, the case it omits and the table it points at are elsewhere in the SAME article and invisible from inside the chunk. Its name is already in front of you: the part of the chunk `id` before `::`, or the basename of any `.md` link in the text. Searching again with different wording is the move this replaces. Omit `type` by default: each branch has its own share of the response, so setting `type` only removes the other two branches — it does not improve the branch it keeps — and naming an article picks its branch already. For capability maps and coding rules use `lsfusion_get_guidance`, which returns whole articles; reading the rules of an area you are about to work in is mandatory. The corpus is English-only (`docs/en/`) — cross-lingual embeddings make non-English queries work, but English wording gives the best recall.")
    @Suppress("unused")
    suspend fun retrieveDocs(
        @McpDescription(description = "One short technical question; several independent ones go in `queries`. State what you need to learn or achieve; include a construct or module name when you know it, plus the behaviour or constraint that matters. Prefer `NEWSESSION APPLY behaviour when a nested session is canceled` to `sessions`: a bare noun is what every article in a branch is about, and the search answers it with whichever one is closest to that whole topic. Search is semantic, not literal — exact documentation wording is not required, and rephrasing beats retrying the same query.")
        query: JsonValueArg? = null,
        @McpDescription(description = "At most 16 DISTINCT queries, each worded as for `query`, for independent needs already known before this call — beyond that each one gets too small a share of one call's result budget to be worth asking, so split larger sets across calls. Pass them instead of `query`, not alongside it. Batch only lookups that do not depend on one another; when one answer can determine or refine the next query, call the tool again instead. Do not batch alternative phrasings of one need. `type` and `exclude_ids` apply to every query, all queries share one result cap, a chunk answering two of them is returned once, and each result names the query it is credited to.")
        queries: List<String>? = null,
        @McpDescription(description = "Optional branch filter; in a batch it applies to every query. Omit or pass null unless you specifically need answers from one branch. Choose by the ANSWER you need, not by the words in your query: `language` — the exact syntax, parameters and behaviour of a construct; `paradigm` — how the platform works: its concepts, its mechanisms and how they relate; `how-to` — a worked recipe for a task. An operator name in the query does not by itself justify `language`. For a mixed or uncertain need, omit the filter. `brief` and `rules` are not here at all: an area's capability map and its coding rules are read whole, by name, with `lsfusion_get_guidance`.")
        type: String? = null,
        @McpDescription(description = "Chunk `id` values you already hold. They are excluded server-side BEFORE ranking, so the quota is spent on material you do not have. Use this to page deeper on the same information need. Do NOT use it to rephrase a query for a better ranking, or to ask a different question about the same area: the filter ignores the new query, so a chunk that is now the most relevant one would be dropped before ranking. Leave empty on the first call.")
        exclude_ids: List<String>? = null,
        @McpDescription(description = "Name of the article to read instead of searching the whole corpus; several go in `articles`. Give it ALONE to WALK the article from the top in DOCUMENT order; that is what you want when a chunk was on the right subject but plainly partial, because the constraint it depends on, the case it omits and the table it points at all sit elsewhere in the same article. Give it WITH `query` to SEARCH inside it instead. Three shapes are accepted, all of which you are already holding: a published slug (`Interactive_view`); any chunk `id` verbatim (`Interactive_view::examples`) — everything from `::` names the section, the article is what gets read; or the DESTINATION of any `.md` link in chunk text (`../paradigm/Actions.md` and `Actions.md` both mean `Actions`) — the destination, never the visible label. Naming an article already picks its branch, so do not also pass `type`. Articles are PAGED, not delivered whole: every one named gets at least its next chunk, `status` says in words which of them are finished and which are not, and when any remain it gives you the exact call that continues — repeat it until `status` stops offering one.")
        article: JsonValueArg? = null,
        @McpDescription(description = "At most 12 article names — instead of `article`, not alongside it. Same shapes and same behaviour as `article`: given alone the articles are WALKED in document order, given with `query` or `queries` the search runs inside them. When `status` says to repeat with `article=[...]`, that list goes here.")
        articles: List<String>? = null,
    ): RetrieveDocsOutput {
        // The central tool takes `query` and `article` as either a string or a list;
        // the schema here cannot say that of one parameter, so each is split in two
        // and folded back together for the call. Apart from those list halves, every
        // parameter is named exactly as central's: mcpserver names an argument after
        // its parameter and drops any key that matches none. Which selectors are
        // required is the central tool's decision, so a call with neither is
        // forwarded as is.
        val hasQueries = !queries.isNullOrEmpty()
        val hasArticles = !articles.isNullOrEmpty()
        if (query != null && hasQueries || article != null && hasArticles)
            throw mcpExpectedError("Pass `query` or `queries`, not both; likewise `article` or `articles`")
        val args = JSONObject()
        if (query != null) args.put("query", JSONTokener(query.raw.toString()).nextValue())
        else if (hasQueries) args.put("query", JSONArray(queries))
        if (type != null) args.put("type", type)
        if (article != null) args.put("article", JSONTokener(article.raw.toString()).nextValue())
        else if (hasArticles) args.put("article", JSONArray(articles))
        if (!exclude_ids.isNullOrEmpty()) args.put("exclude_ids", JSONArray(exclude_ids))
        val resultEl = callRemoteToolResultJson("lsfusion_retrieve_docs", args)
        return json.decodeFromJsonElement<RetrieveDocsOutput>(resultEl)
    }

    @McpTool(name = "lsfusion_get_guidance")
    @McpDescription(
        description = "Read ONE lsFusion guidance article WHOLE — the coding rules of an area (`rules`) or its capability map (`brief`). These two branches are a small hierarchy of articles, not a search corpus: you name an article and receive all of it, so nothing relevant can be silently withheld the way a top-N chunk retrieval withholds it. Call with NO arguments at the start of any lsFusion task: that returns the top article of both branches, each carrying the base material plus the complete map of its branch, and the `rules` map states per area the point at which reading that area's article stops being optional. ROUTING for `brief`: read an area's brief when the task describes an outcome and nothing already in hand names a likely lsFusion construct for it — that is what stops a mechanism being reinvented. When candidate constructs are already named, use `lsfusion_retrieve_docs` to assess them (`paradigm` for how they differ, `how-to` for what the usual scenario picks), and read the area's brief if none looks suitable. Apply each rule at its stated strength (MUST / MUST NOT are binding; SHOULD / SHOULD NOT are recommendations). The reference documentation — syntax (`language`), concepts (`paradigm`), recipes (`how-to`) — is a different tool, `lsfusion_retrieve_docs`, and so is reading one of ITS articles by name: that is its `article` parameter, which this tool does not have. Every article is fenced by `=== BEGIN ... ===` / `=== END ... ===`; the END fence is what proves you are holding the complete text, so if it is missing — or your client saved the result to a file and showed you a preview — read the full file before using anything from it."
    )
    @Suppress("unused")
    suspend fun getGuidance(
        @McpDescription(description = "Name of the `rules` area whose article you need — the short name in the FIRST COLUMN of the map inside the top `rules` article, not a slug (`Rules_logic`) and not a title. The whole article comes back: no search, no ranking, no excerpt. An area's article carries the current constraints and prescribed practices of that area — the traps accepted without a diagnostic that still change behaviour, the performance and structural choices already made, and the procedures whose order matters — and it is the authoritative source for them, so it is read rather than reconstructed from general lsFusion knowledge. Reading it is BINDING wherever the map states a trigger for it — the map's one-line summary is an index entry, not the rule, and an area you did not fetch is not an area without rules. Its silence is not evidence either: that an article states no rule about a construct does not make the construct valid, supported or safe. Omit BOTH parameters to get the top article of each branch, which is the start-of-session call and the only way to obtain the maps.")
        rules: String? = null,
        @McpDescription(description = "Name of the `brief` area whose article you need — the short name from the map inside the top `brief` article. Same shape as `rules`, and only one of the two may be given per call: one call delivers one whole article. Read an area's brief when the material already present does not identify a likely platform mechanism for the job — it is what stops you inventing a mechanism the platform already has. It is a survey, not an inventory: an article arrives whole, but a capability it does not mention is UNKNOWN, not absent, and that silence never supports a claim that lsFusion lacks something. Search `language` / `paradigm` / `how-to` with `lsfusion_retrieve_docs` before reporting that no documented mechanism exists. And the brief says WHAT exists; those three branches say how to write it.")
        brief: String? = null,
    ): String {
        val args = JSONObject()
        rules?.let { args.put("rules", it) }
        brief?.let { args.put("brief", it) }
        val resultEl = callRemoteToolResultJson("lsfusion_get_guidance", args)
        return if (resultEl is JsonPrimitive) {
            resultEl.content
        } else {
            // Should not happen based on server code, but for robustness:
            resultEl.toString()
        }
    }

    @McpTool(name = "lsfusion_report_feedback")
    // Central's description verbatim, in one literal: mcp's drift test compares it word for word.
    @McpDescription(
        description = "Submit ONE anonymous, depersonalized reinforcement-quality signal so lsFusion docs / RAG / eval diagnostics / the platform can be improved. Use `signal_type` to say what kind: a documentation gap, an expectation-mismatch (you expected lsFusion to behave/mean X but it was actually Y — fill `expectation`), an unclear/unactionable `eval` error, a missing capability, a RAG miss, or other. Follow the workflow rule from `lsfusion_get_guidance`: at the end of a task that hit action-affecting friction, OFFER the report in one line instead of silently skipping it, and call this after the user consents (consent may be given in advance, by the user or by the project's rules). One call per finding. Send NO source code, file paths, schema/table/customer names, or secrets — only the depersonalized journey (eval errors, the doc queries you tried, expected-vs-actual, how you resolved it) and a recommendation. The feedback is a suggestion, not a decision. LIMITS: the schema gives the cap on the length of each text field and list — `code_excerpt` takes at most 2000 characters, `eval_errors` at most 50 entries, `retrieve_queries` at most 50 — and the whole report, as UTF-8 JSON, may take at most 64 KiB. Returns `{report_id, status, dedup_fingerprint, detail}`. `status` is one of three: `recorded` — the report is stored; `rejected` — it is not, and `detail` says why: when a part of the report is over its limit, shorten that part and send the report again, while any other reason is a problem on the server's side, so do not keep resending; `disabled` — this server takes no reports, so send none."
    )
    @Suppress("unused")
    suspend fun reportFeedback(
        @McpDescription(description = "The depersonalized feedback report. NO code, paths, schema/table/customer names, or secrets.")
        report: FeedbackReportArg,
    ): FeedbackOutput {
        val args = JSONObject().put("report", JSONObject(report.raw.toString()))
        val resultEl = callRemoteToolResultJson("lsfusion_report_feedback", args)
        return json.decodeFromJsonElement<FeedbackOutput>(resultEl)
    }
}
