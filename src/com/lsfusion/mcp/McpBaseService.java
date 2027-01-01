package com.lsfusion.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.BufferExposingByteArrayOutputStream;
import com.lsfusion.lang.meta.MetaChangeDetector;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.ide.RestService;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Set;

public abstract class McpBaseService extends RestService {

    protected static final String MCP_PROTOCOL_VERSION = "2024-11-05";
    protected static final String TOOL_NAME = "lsfusion_find_elements";
    protected static final String TOOL_SET_META_VISIBILITY = "lsfusion_set_meta_visibility";

    protected static final String TOOL_RETRIEVE_DOCS = "lsfusion_retrieve_docs";
    protected static final String TOOL_GET_GUIDANCE = "lsfusion_get_guidance";
    protected static final String TOOL_REPORT_FEEDBACK = "lsfusion_report_feedback";

    private static final String TOOL_RETRIEVE_DOCS_DESCRIPTION = "Search official lsFusion documentation, or read articles of it by name. TWO SELECTORS, at least one required, and which you pass decides what you get: `query` alone searches all three branches by meaning and returns ranked chunks; `article` alone WALKS the named articles from the top in document order — omit `query` to traverse; both together search inside them. Keeping `query` while adding `article` gets you a ranked search, not a traversal. Returns `{docs:[{id,source,text,score,query}], status}`; `status` is one sentence saying whether this response is the whole answer and, when it is not, the exact call that continues it. `score` is cosine similarity and is NULL in a traversal, which has nothing to be similar to; when it is null the list is in document order. ROUTING: reach for `article` after a search, when a chunk is on the right subject but visibly partial — the constraint it depends on, the case it omits and the table it points at are elsewhere in the SAME article and invisible from inside the chunk. Its name is already in front of you: the part of the chunk `id` before `::`, or the basename of any `.md` link in the text. Searching again with different wording is the move this replaces. Omit `type` by default: each branch has its own share of the response, so setting `type` only removes the other two branches — it does not improve the branch it keeps — and naming an article picks its branch already. For capability maps and coding rules use `lsfusion_get_guidance`, which returns whole articles; reading the rules of an area you are about to work in is mandatory. The corpus is English-only (`docs/en/`) — cross-lingual embeddings make non-English queries work, but English wording gives the best recall.";

    // Sister tools lsfusion_retrieve_howtos / lsfusion_retrieve_community were
    // removed together with the legacy Pinecone backend that fed them; the new
    // The VS indexes the three reference doc folders (language, paradigm, how-to).
    // `brief` and `rules` are published but NOT indexed: an article there is named
    // and delivered whole by get_guidance, so chunking it would only recreate the
    // partial-delivery problem that change removed. under the single lsfusion_retrieve_docs tool.
    private static final Set<String> REMOTE_TOOL_NAMES = Set.of(
            TOOL_RETRIEVE_DOCS,
            TOOL_GET_GUIDANCE,
            TOOL_REPORT_FEEDBACK
    );

    private static final int FALLBACK_ID = 0;

    protected abstract Logger getLogger();

    protected String getRpcHandlerName() {
        return "MCP handler";
    }

    protected abstract boolean useFallbackId();

    protected JSONObject handleInitialize(String jsonrpc, Object id, @Nullable JSONObject params) {
        JSONObject result = new JSONObject()
                .put("protocolVersion", MCP_PROTOCOL_VERSION)
                .put("serverInfo", new JSONObject()
                        .put("name", "lsfusion-intellij")
                        .put("version", RemoteMcpClient.PLUGIN_VERSION))
                .put("capabilities", new JSONObject()
                        .put("tools", new JSONObject().put("listChanged", false))
                        .put("resources", new JSONObject().put("listChanged", false))
                        .put("prompts", new JSONObject().put("listChanged", false)));
        String instructions = RemoteMcpClient.instructions();
        if (instructions != null) {
            result.put("instructions", instructions);
        }
        return rpcResult(jsonrpc, id, result);
    }

    protected JSONObject handleToolsList(String jsonrpc, Object id, @Nullable JSONObject params) {
        return rpcResult(jsonrpc, id, new JSONObject().put("tools", buildToolsList()));
    }

    protected JSONObject handleToolsCall(@NotNull Project project,
                                         String jsonrpc,
                                         Object id,
                                         @Nullable JSONObject params) {
        if (params == null) {
            return rpcError(jsonrpc, id, -32602, "Missing params for tools/call", null);
        }

        String name = params.optString("name", params.optString("toolName", null));
        JSONObject arguments = params.optJSONObject("arguments");
        if (arguments == null) {
            arguments = new JSONObject();
        }

        if (isRemoteToolName(name)) {
            return handleRemoteToolCall(jsonrpc, id, name, arguments);
        }

        if (TOOL_SET_META_VISIBILITY.equals(name)) {
            return handleSetMetaVisibilityToolCall(project, jsonrpc, id, arguments);
        }

        if (!TOOL_NAME.equals(name)) {
            return rpcError(jsonrpc, id, -32601, "Unknown tool: " + name, null);
        }

        return handleFindElementsToolCall(project, jsonrpc, id, arguments);
    }

    protected JSONObject handleRpc(@NotNull Project project, @NotNull JSONObject rpc) {
        String jsonrpc = rpc.optString("jsonrpc", "2.0");
        Object id = rpc.opt("id");
        String method = rpc.optString("method", null);
        JSONObject params = rpc.optJSONObject("params");

        if (!"2.0".equals(jsonrpc)) {
            return rpcError(jsonrpc, id, -32600, "Invalid jsonrpc version, expected 2.0", null);
        }
        if (method == null) {
            return rpcError(jsonrpc, id, -32600, "Missing method", null);
        }

        try {
            return switch (method) {
                case "initialize" -> handleInitialize(jsonrpc, id, params);
                case "tools/list" -> handleToolsList(jsonrpc, id, params);
                case "tools/call" -> handleToolsCall(project, jsonrpc, id, params);
                default -> rpcError(jsonrpc, id, -32601, "Method not found: " + method, null);
            };
        } catch (Exception e) {
            getLogger().warn("Exception in " + getRpcHandlerName(), e);
            JSONObject data = new JSONObject()
                    .put("exception", e.getClass().getName())
                    .put("message", String.valueOf(e.getMessage()));
            return rpcError(jsonrpc, id, -32000, "Internal MCP server error", data);
        }
    }

    protected JSONObject rpcResult(String jsonrpc, Object id, JSONObject result) {
        JSONObject resp = new JSONObject().put("jsonrpc", jsonrpc);
        if (useFallbackId()) {
            resp.put("id", id != null && id != JSONObject.NULL ? id : FALLBACK_ID);
        } else if (id != null) {
            resp.put("id", id);
        }
        resp.put("result", result);
        return resp;
    }

    protected JSONObject rpcError(String jsonrpc,
                                  Object id,
                                  int code,
                                  String message,
                                  @Nullable JSONObject data) {
        JSONObject error = new JSONObject().put("code", code).put("message", message);
        if (data != null) {
            error.put("data", data);
        }
        JSONObject resp = new JSONObject().put("jsonrpc", jsonrpc);
        if (useFallbackId()) {
            resp.put("id", id != null && id != JSONObject.NULL ? id : FALLBACK_ID);
        } else if (id != null) {
            resp.put("id", id);
        }
        resp.put("error", error);
        return resp;
    }

    protected JSONObject handleRemoteToolCall(String jsonrpc, Object id, String toolName, JSONObject arguments) {
        try {
            String payload = RemoteMcpClient.callRemoteTool(toolName, arguments);

            JSONObject callResult = new JSONObject()
                    .put("content", new JSONArray().put(new JSONObject()
                            .put("type", "text")
                            .put("text", payload)))
                    .put("isError", false);

            if (!TOOL_GET_GUIDANCE.equals(toolName)) {
                // Most remote tools (except get_guidance for now) return JSON object; try parse and attach structuredContent
                try {
                    callResult.put("structuredContent", new JSONObject(payload));
                } catch (Exception e1) {
                    // Some tools could return JSON arrays; try that too
                    try {
                        callResult.put("structuredContent", new JSONArray(payload));
                    } catch (Exception ignored) {
                        callResult.put("structuredContent", payload);
                    }
                }
            }

            return rpcResult(jsonrpc, id, callResult);
        } catch (Exception e) {
            getLogger().warn(toolName + " failed", e);
            return rpcResult(jsonrpc, id, buildToolCallErrorResult(toolName, e.getMessage()));
        }
    }

    protected JSONObject handleFindElementsToolCall(@NotNull Project project,
                                                    String jsonrpc,
                                                    Object id,
                                                    @NotNull JSONObject arguments) {
        try {
            // No way to tell the caller has gone: the request is handled on the built-in server's I/O thread, which then
            // reads nothing, so the call ends by MCPSearchUtils.TIMEOUT_SECS
            JSONObject payloadObj = MCPSearchUtils.findElements(project, arguments, () -> false);
            return rpcResult(jsonrpc, id, buildLocalToolCallResult(payloadObj));
        } catch (MCPSearchUtils.InvalidQueryException e) {
            return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_NAME, e.getMessage()));
        } catch (Exception e) {
            getLogger().warn(TOOL_NAME + " failed", e);
            return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_NAME, e.getMessage()));
        }
    }

    protected JSONObject handleSetMetaVisibilityToolCall(@NotNull Project project,
                                                         String jsonrpc,
                                                         Object id,
                                                         @NotNull JSONObject arguments) {
        try {
            String path = arguments.optString("path", null);
            String action = arguments.optString("action", null);
            if (path == null || path.isEmpty()) {
                return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_SET_META_VISIBILITY, "Missing required argument: path"));
            }
            boolean show;
            if ("show".equals(action)) {
                show = true;
            } else if ("hide".equals(action)) {
                show = false;
            } else {
                return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_SET_META_VISIBILITY, "`action` must be `show` or `hide`, got: " + action));
            }

            MetaChangeDetector.getInstance(project).reprocessFileForMcp(path, show);

            JSONObject payloadObj = new JSONObject().put("status", show ? "shown" : "hidden").put("path", path);
            return rpcResult(jsonrpc, id, buildLocalToolCallResult(payloadObj));
        } catch (MetaChangeDetector.McpFileException e) {
            return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_SET_META_VISIBILITY, e.getMessage()));
        } catch (Exception e) {
            getLogger().warn(TOOL_SET_META_VISIBILITY + " failed", e);
            return rpcResult(jsonrpc, id, buildToolCallErrorResult(TOOL_SET_META_VISIBILITY, e.getMessage()));
        }
    }

    protected JSONObject buildLocalToolCallResult(@NotNull JSONObject payloadObj) {
        return new JSONObject()
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", payloadObj.toString())))
                .put("structuredContent", payloadObj)
                .put("isError", false);
    }

    protected JSONObject buildToolCallErrorResult(@NotNull String toolName, @Nullable String message) {
        return new JSONObject()
                .put("content", new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", toolName + " error: " + message)))
                .put("isError", true);
    }

    protected boolean isRemoteToolName(@Nullable String name) {
        return name != null && REMOTE_TOOL_NAMES.contains(name);
    }

    protected JSONArray buildToolsList() {
        return new JSONArray()
                .put(buildFindElementsToolDescriptor())
                .put(buildSetMetaVisibilityToolDescriptor())
                .put(buildRetrieveDocsToolDescriptor())
                .put(buildGetGuidanceToolDescriptor())
                .put(buildReportFeedbackToolDescriptor());
    }

    private static final String SET_META_VISIBILITY_DESCRIPTION =
            "Show (expand) or hide (collapse) generated `META` code bodies for ONE lsFusion file, without touching other files or the project-wide meta-code toggle. " +
            "`hide` collapses `@name(args){ ... }` usages back to bare `@name(args);` (the form that must be committed - a raised code-review rule rejects commits with expanded meta bodies). " +
            "`show` re-expands previously collapsed usages back to their generated body (e.g. to inspect or edit the generated code). " +
            "Works regardless of whether the file is currently open in the editor: it re-reads the file from disk first, so edits just made outside the IDE are kept, and saves the file to disk before returning, so a `hide` call is immediately safe to commit. " +
            "If the file has unsaved changes in the IDE and was also changed on disk, the call fails and changes nothing.";

    protected static JSONObject buildSetMetaVisibilityToolDescriptor() {
        JSONObject inputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("path", new JSONObject()
                                .put("type", "string")
                                .put("description", "Absolute path, or path relative to the project root, of the `.lsf` file."))
                        .put("action", new JSONObject()
                                .put("type", "string")
                                .put("enum", new JSONArray().put("show").put("hide"))
                                .put("description", "`show` to expand META bodies inline; `hide` to collapse them back to bare declarations.")))
                .put("required", new JSONArray().put("path").put("action"))
                .put("additionalProperties", false);

        JSONObject outputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("status", new JSONObject().put("type", "string").put("enum", new JSONArray().put("shown").put("hidden")))
                        .put("path", new JSONObject().put("type", "string")))
                .put("required", new JSONArray().put("status").put("path"))
                .put("additionalProperties", false);

        return new JSONObject()
                .put("name", TOOL_SET_META_VISIBILITY)
                .put("description", SET_META_VISIBILITY_DESCRIPTION)
                .put("inputSchema", inputSchema)
                .put("outputSchema", outputSchema);
    }

    // A field the central server sends as an explicit null, declared as central declares it: a type that leaves null
    // out makes a client validating structuredContent drop the whole result.
    private static JSONObject nullable(String type, String description) {
        return new JSONObject()
                .put("anyOf", new JSONArray()
                        .put(new JSONObject().put("type", type))
                        .put(new JSONObject().put("type", "null")))
                .put("description", description);
    }

    private static JSONObject buildRetrieveDocsToolDescriptor() {
        JSONObject typeProp = new JSONObject()
                // anyOf, not a bare enum: the description offers `null` as a way to
                // say "search everything", and a strict client validating against a
                // string-only enum would reject exactly that.
                .put("anyOf", new JSONArray()
                        .put(new JSONObject()
                                .put("type", "string")
                                .put("enum", new JSONArray().put("language").put("paradigm").put("how-to")))
                        .put(new JSONObject().put("type", "null")))
                .put("description", "Optional branch filter; in a batch it applies to every query. Omit or pass null unless you specifically need answers from one branch. Choose by the ANSWER you need, not by the words in your query: `language` — the exact syntax, parameters and behaviour of a construct; `paradigm` — how the platform works: its concepts, its mechanisms and how they relate; `how-to` — a worked recipe for a task. An operator name in the query does not by itself justify `language`. For a mixed or uncertain need, omit the filter. `brief` and `rules` are not here at all: an area's capability map and its coding rules are read whole, by name, with `lsfusion_get_guidance`.");
        JSONObject excludeIdsProp = new JSONObject()
                .put("type", "array")
                .put("items", new JSONObject().put("type", "string"))
                .put("description", "Chunk `id` values you already hold. They are excluded server-side BEFORE ranking, so the quota is spent on material you do not have. Use this to page deeper on the same information need. Do NOT use it to rephrase a query for a better ranking, or to ask a different question about the same area: the filter ignores the new query, so a chunk that is now the most relevant one would be dropped before ranking. Leave empty on the first call.");
        JSONObject inputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        // string OR array: one call may carry several independent
                        // needs, which is the normal shape of real traffic.
                        .put("query", new JSONObject()
                                .put("anyOf", new JSONArray()
                                        .put(new JSONObject().put("type", "string"))
                                        .put(new JSONObject().put("type", "array")
                                                .put("items", new JSONObject().put("type", "string"))
                                                .put("maxItems", 16)))
                                .put("description", "One short technical question, or a list of at most 16 DISTINCT queries for independent needs already known before this call — beyond that each one gets too small a share of one call's result budget to be worth asking, so split larger sets across calls. State what you need to learn or achieve; include a construct or module name when you know it, plus the behaviour or constraint that matters. Prefer `NEWSESSION APPLY behaviour when a nested session is canceled` to `sessions`: a bare noun is what every article in a branch is about, and the search answers it with whichever one is closest to that whole topic. Search is semantic, not literal — exact documentation wording is not required, and rephrasing beats retrying the same query. Batch only independent lookups, never alternative phrasings of one need; when one answer can determine or refine the next query, call again instead. In a batch, `type` and `exclude_ids` apply to every query, all queries share one result cap, a chunk answering two of them is returned once, and each result names the query it is credited to."))
                        .put("type", typeProp)
                        .put("article", new JSONObject()
                                .put("anyOf", new JSONArray()
                                        .put(new JSONObject().put("type", "string"))
                                        .put(new JSONObject().put("type", "array")
                                                .put("items", new JSONObject().put("type", "string"))
                                                .put("maxItems", 12)))
                                .put("description", "Name of the article to read instead of searching the whole corpus — one name, or a list of at most 12. Give it ALONE to WALK those articles from the top in DOCUMENT order; that is what you want when a chunk was on the right subject but plainly partial, because the constraint it depends on, the case it omits and the table it points at all sit elsewhere in the same article. Give it WITH `query` to SEARCH inside that set instead. Three shapes are accepted, all of which you are already holding: a published slug (`Interactive_view`); any chunk `id` verbatim (`Interactive_view::examples`) — everything from `::` names the section, the article is what gets read; or the DESTINATION of any `.md` link in chunk text (`../paradigm/Actions.md` and `Actions.md` both mean `Actions`) — the destination, never the visible label. Naming an article already picks its branch, so do not also pass `type`. Articles are PAGED, not delivered whole: every one named gets at least its next chunk, `status` says in words which of them are finished and which are not, and when any remain it gives you the exact call that continues — repeat it until `status` stops offering one."))
                        .put("exclude_ids", excludeIdsProp))
                // No `required`: either selector is enough, and demanding `query` here
                // would make an article-only call unpassable through this proxy.
                .put("additionalProperties", false);

        // Output schema matches RetrieveDocsOutput in McpToolset.kt
        JSONObject docItemSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        // `id` is deliberately NOT required — it mirrors the nullable `RemoteDocItem.id`,
                        // so a response from an older server that does not send it still decodes.
                        .put("id", new JSONObject().put("type", "string").put("description", "Stable chunk id, shaped `<article>::<section>`. Two uses, and the second is the one worth knowing: pass it in `exclude_ids` to keep this chunk out of a follow-up call, or pass it as `article` — unchanged, section and all — to read the WHOLE article this chunk came from. A chunk cannot show you the constraint it depends on, the case it omits, or the table it points at; those sit elsewhere in the same article. Reaching for the article is the cheap move there. Searching again with different wording is the expensive one."))
                        .put("source", new JSONObject().put("type", "string").put("description", "Chunk origin (e.g. documentation-language, documentation-paradigm)."))
                        .put("text", new JSONObject().put("type", "string").put("description", "Retrieved text snippet."))
                        .put("score", nullable("number", "Cosine similarity to the query. It orders THIS response and means nothing outside it: the number has no absolute scale, so comparing it against one from another call, or against a remembered figure, compares nothing. Read it as rank, not as confidence — a high score does not establish that a chunk answers the question, and a low one does not establish that the documentation lacks it. That is measured, not cautious: among chunks whose retrieval agents later reported on, the ones they called misleading did not score lower than the ones they called helpful. Whether a chunk answers your question is decided by reading it. NULL when no query was given — an article traversal has nothing to be similar to, and inventing a number would make document order look like a ranking; when it is null the list is in document order, when it is set the list is ranked by it, descending."))
                        // Like `id`, deliberately not required: an older server does not send it.
                        .put("query", nullable("string", "Which of the submitted queries this chunk answers; null when only one was submitted."))
                )
                // `id`, `query` and `score` are all absent in some shape of response,
                // so only these two are required.
                .put("required", new JSONArray().put("source").put("text"));

        JSONObject outputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("docs", new JSONObject()
                                .put("type", "array")
                                .put("items", docItemSchema)
                                .put("description", "Relevant chunks returned from the RAG store."))
                        .put("status", new JSONObject()
                                .put("type", "string")
                                .put("description", "Whether this response is the whole answer, and what to do when it is not. Always present, always a sentence, because the decision it drives — page again, or stop — is one a number leaves the reader to infer. It opens with a fixed label: COMPLETE, MORE, ARTICLE_COMPLETE, ARTICLE_PARTIAL or ARTICLE_NONE. Counts stay inside it; the log keeps them separately for us."))
                        )
                .put("required", new JSONArray().put("docs"))
                .put("additionalProperties", false);

        return new JSONObject()
                .put("name", TOOL_RETRIEVE_DOCS)
                .put("description", TOOL_RETRIEVE_DOCS_DESCRIPTION)
                .put("inputSchema", inputSchema)
                .put("outputSchema", outputSchema);
    }

    protected static JSONObject buildGetGuidanceToolDescriptor() {
        // Both parameters must be DECLARED even though the call is forwarded verbatim:
        // additionalProperties:false below makes an undeclared one unpassable by a
        // strict client, so a proxy that omits them silently offers only the
        // zero-argument call and leaves the per-area articles unreachable.
        JSONObject inputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("rules", new JSONObject()
                                .put("type", "string")
                                .put("description", "Name of the `rules` area whose article you need — the short name in the FIRST COLUMN of the map inside the top `rules` article, not a slug (`Rules_logic`) and not a title. The whole article comes back: no search, no ranking, no excerpt. An area's article carries the current constraints and prescribed practices of that area — the traps accepted without a diagnostic that still change behaviour, the performance and structural choices already made, and the procedures whose order matters — and it is the authoritative source for them, so it is read rather than reconstructed from general lsFusion knowledge. Reading it is BINDING wherever the map states a trigger for it — the map's one-line summary is an index entry, not the rule, and an area you did not fetch is not an area without rules. Its silence is not evidence either: that an article states no rule about a construct does not make the construct valid, supported or safe. Omit BOTH parameters to get the top article of each branch, which is the start-of-session call and the only way to obtain the maps."))
                        .put("brief", new JSONObject()
                                .put("type", "string")
                                .put("description", "Name of the `brief` area whose article you need — the short name from the map inside the top `brief` article. Same shape as `rules`, and only one of the two may be given per call: one call delivers one whole article. Read an area's brief when the material already present does not identify a likely platform mechanism for the job — it is what stops you inventing a mechanism the platform already has. It is a survey, not an inventory: an article arrives whole, but a capability it does not mention is UNKNOWN, not absent, and that silence never supports a claim that lsFusion lacks something. Search `language` / `paradigm` / `how-to` with `lsfusion_retrieve_docs` before reporting that no documented mechanism exists. And the brief says WHAT exists; those three branches say how to write it.")))
                .put("additionalProperties", false);

        return new JSONObject()
                .put("name", TOOL_GET_GUIDANCE)
                .put("description", "Read ONE lsFusion guidance article WHOLE — the coding rules of an area (`rules`) or its capability map (`brief`). These two branches are a small hierarchy of articles, not a search corpus: you name an article and receive all of it, so nothing relevant can be silently withheld the way a top-N chunk retrieval withholds it. Call with NO arguments at the start of any lsFusion task: that returns the top article of both branches, each carrying the base material plus the complete map of its branch, and the `rules` map states per area the point at which reading that area's article stops being optional. ROUTING for `brief`: read an area's brief when the task describes an outcome and nothing already in hand names a likely lsFusion construct for it — that is what stops a mechanism being reinvented. When candidate constructs are already named, use `lsfusion_retrieve_docs` to assess them (`paradigm` for how they differ, `how-to` for what the usual scenario picks), and read the area's brief if none looks suitable. Apply each rule at its stated strength (MUST / MUST NOT are binding; SHOULD / SHOULD NOT are recommendations). The reference documentation — syntax (`language`), concepts (`paradigm`), recipes (`how-to`) — is a different tool, `lsfusion_retrieve_docs`, and so is reading one of ITS articles by name: that is its `article` parameter, which this tool does not have. Every article is fenced by `=== BEGIN ... ===` / `=== END ... ===`; the END fence is what proves you are holding the complete text, so if it is missing — or your client saved the result to a file and showed you a preview — read the full file before using anything from it.")
                .put("inputSchema", inputSchema);
    }

    // --- report_feedback schema helpers (mirror mcp/tools/feedback.py; central validates) ---
    // The maxLength / maxItems below are central's caps on a report, and central refuses a report over one. mcp's
    // drift test compares them with central's, and the tool description with central's word for word.
    private static JSONArray feArr(String... values) {
        JSONArray a = new JSONArray();
        for (String v : values) a.put(v);
        return a;
    }

    private static JSONObject feStr(String description) {
        return new JSONObject().put("type", "string").put("description", description);
    }

    private static JSONObject feEnum(String description, JSONArray values) {
        return new JSONObject().put("type", "string").put("enum", values).put("description", description);
    }

    private static JSONObject feArrOf(JSONObject items, String description) {
        return new JSONObject().put("type", "array").put("items", items).put("description", description);
    }

    private static JSONObject buildReportFeedbackToolDescriptor() {
        JSONArray targets = feArr("how-to", "rules", "brief", "paradigm", "language",
                "code-bug", "rag-retrieval", "eval-error-message");
        JSONObject recommendation = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("primary_target", feEnum("Main artifact to change.", targets))
                        .put("secondary_targets", feArrOf(feEnum("", targets), "Other plausibly-affected artifacts.").put("maxItems", 30))
                        .put("suggested_change", feStr("Concrete suggestion (depersonalized).").put("maxLength", 4000))
                        .put("confidence", feEnum("How confident the agent is. Default: medium.", feArr("low", "medium", "high")).put("default", "medium"))
                        .put("rationale", feStr("Why, briefly.").put("maxLength", 2000)))
                .put("required", feArr("primary_target", "suggested_change"));
        JSONObject expectation = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("expected", feStr("What the agent expected (depersonalized).").put("maxLength", 2000))
                        .put("actual", feStr("What actually happened (depersonalized).").put("maxLength", 2000)))
                .put("required", feArr("expected", "actual"));
        JSONObject evalError = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("message", feStr("The error text (depersonalized).").put("maxLength", 4000))
                        .put("phase", feEnum("Where it surfaced. Default: unknown.", feArr("syntax", "semantic", "runtime", "unknown")).put("default", "unknown"))
                        .put("code_excerpt", feStr("Tiny abstracted snippet if essential — NO full source / project code.").put("maxLength", 2000))
                        .put("normalized_message", feStr("Optional normalized form (ids/literals stripped) for clustering.").put("maxLength", 2000)))
                .put("required", feArr("message"));
        JSONObject retrieveQuery = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("query", feStr("The query text.").put("maxLength", 2000))
                        .put("returned_sources", feArrOf(new JSONObject().put("type", "string"), "Doc branches/files it surfaced, if noted.").put("maxItems", 30))
                        .put("usefulness", feEnum("How useful the result was for this error.", feArr("helpful", "irrelevant", "misleading", "incomplete"))))
                .put("required", feArr("query"));
        JSONObject toolContext = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("eval_server_kind", feStr("Eval server kind.").put("maxLength", 100))
                        .put("eval_server_version", feStr("Eval server version.").put("maxLength", 100)));
        JSONObject report = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("agent_journey_id", feStr("Agent-generated id grouping this task's errors/queries.").put("maxLength", 200))
                        .put("signal_type", feEnum("What kind of reinforcement signal this is (routing hint, not the decision).",
                                feArr("doc-gap", "expectation-mismatch", "unclear-error", "missing-capability", "rag-retrieval", "other")))
                        .put("problem_summary", feStr("Short depersonalized task description.").put("maxLength", 2000))
                        .put("recommendation", recommendation)
                        .put("expectation", expectation)
                        .put("eval_errors", feArrOf(evalError, "Errors hit while running lsFusion code via eval.").put("maxItems", 50))
                        .put("retrieve_queries", feArrOf(retrieveQuery, "retrieve_docs queries tried while fixing the error.").put("maxItems", 50))
                        .put("retrieved_docs_summary", feArrOf(new JSONObject().put("type", "string"), "Short PUBLIC summaries of retrieved docs (no chunk bodies).").put("maxItems", 30))
                        .put("final_outcome", feEnum("How the task ended (guards against survivorship bias). Default: unknown.",
                                feArr("fixed", "not_fixed", "workaround", "abandoned", "unknown")).put("default", "unknown"))
                        .put("tool_context", toolContext)
                        .put("client_dedup_hint", feStr("Optional agent hint; the SERVER computes the canonical dedup_fingerprint.").put("maxLength", 200))
                        .put("lsfusion_version", feStr("lsFusion version, if known.").put("maxLength", 100))
                        .put("deployment_kind", feStr("Deployment kind, if known.").put("maxLength", 100))
                        .put("agent", feStr("Reporting agent and model, e.g. 'claude-code, claude-opus-4-5'.").put("maxLength", 100))
                        .put("n_eval_attempts", new JSONObject().put("type", "integer").put("description", "Number of eval attempts.")))
                .put("required", feArr("agent_journey_id", "signal_type", "problem_summary", "recommendation"));
        JSONObject inputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject().put("report", report))
                .put("required", feArr("report"))
                .put("additionalProperties", false);

        // Output schema matches FeedbackOutput in McpToolset.kt
        JSONObject outputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("report_id", feStr("Server-assigned id for this submission."))
                        .put("status", feEnum("Outcome.", feArr("recorded", "disabled", "rejected")))
                        .put("dedup_fingerprint", nullable("string", "Server-computed clustering fingerprint (when recorded)."))
                        .put("detail", nullable("string", "Reason when disabled/rejected.")))
                .put("required", feArr("report_id", "status"))
                .put("additionalProperties", false);

        return new JSONObject()
                .put("name", TOOL_REPORT_FEEDBACK)
                .put("description",
                        "Submit ONE anonymous, depersonalized reinforcement-quality signal so lsFusion docs / RAG / eval diagnostics / the platform can be improved. Use `signal_type` to say what kind: a documentation gap, an expectation-mismatch (you expected lsFusion to behave/mean X but it was actually Y — fill `expectation`), an unclear/unactionable `eval` error, a missing capability, a RAG miss, or other. Follow the workflow rule from `lsfusion_get_guidance`: at the end of a task that hit action-affecting friction, OFFER the report in one line instead of silently skipping it, and call this after the user consents (consent may be given in advance, by the user or by the project's rules). One call per finding. Send NO source code, file paths, schema/table/customer names, or secrets — only the depersonalized journey (eval errors, the doc queries you tried, expected-vs-actual, how you resolved it) and a recommendation. The feedback is a suggestion, not a decision. LIMITS: the schema gives the cap on the length of each text field and list — `code_excerpt` takes at most 2000 characters, `eval_errors` at most 50 entries, `retrieve_queries` at most 50 — and the whole report, as UTF-8 JSON, may take at most 64 KiB. Returns `{report_id, status, dedup_fingerprint, detail}`. `status` is one of three: `recorded` — the report is stored; `rejected` — it is not, and `detail` says why: when a part of the report is over its limit, shorten that part and send the report again, while any other reason is a problem on the server's side, so do not keep resending; `disabled` — this server takes no reports, so send none.")
                .put("inputSchema", inputSchema)
                .put("outputSchema", outputSchema);
    }

    protected static JSONObject buildFindElementsToolDescriptor() {
        // Base schema for a single (root) filter object (without `moreFilters` to avoid recursive schema).
        JSONObject filterSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("modules", new JSONObject()
                                .put("type", "string")
                                .put("description", "lsFusion module filter as CSV (comma-separated) or a list of strings, e.g. `ModuleA, ModuleB` or `[\"ModuleA\", \"ModuleB\"]`. Restricts the result only: `classes` and `relatedElements` are looked up in all of `scope`. A name that matches no lsFusion module in `scope` is an error."))
                        .put("requiredModules", new JSONObject()
                                .put("type", "boolean")
                                .put("default", true)
                                .put("description", "Include required lsFusion modules for specified lsFusion modules (only if 'modules' is provided). Default: true."))
                        .put("scope", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Scope filter (IDEA concept): omitted = project + libraries; `project` = project content only; otherwise, IDEA module names as CSV or a list of strings (not lsFusion modules, see `modules`). A name that is not an IDEA module is an error."))
                        .put("names", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Element name filter as CSV (comma-separated) or a list of strings. A word (`sum`) is a part of the element's own name, in any case; a name with its namespace (`MyNS.sum`, `MyNS.MyClass`) is the whole canonical name, of a property or an action with its signature (`MyNS.sum[MyNS.MyClass]`) or without; anything else is a Java regex found in the element's own name. For an exact name, give `MyNS.sum` or `^sum$`."))
                        .put("contains", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Element code filter as CSV or a list of strings. A word (`posted`) is a part of the code of the element or of a statement extending it, in any case; anything else is a Java regex found in that code."))
                        .put("elementTypes", new JSONObject()
                                .put("type", "string")
                                .put("description", "Element type filter as CSV or a list of strings. Allowed values: `module`, `metacode`, `class`, `property`, `action`, `form`, `navigatorElement`, `window`, `group`, `table`, `event`, `calculatedEvent`, `constraint`, `index`."))
                        .put("classes", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Class filter as CSV or a list of strings (with namespace `MyNS.MyClass` or without `MyClass`). For property/action: matches parameter classes (best-effort). Looked up in all of `scope`, whatever `modules` is. A name that matches no class in `scope` is an error."))
                        .put("relatedElements", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Related elements filter (usage-graph traversal seeds) as CSV or a list of strings. Each item is either `type:name` (named element; a property or action name may carry its signature, e.g. `property:MyNS.myProp[MyNS.A,MyNS.B]`) or `location` (unnamed element). `location` format: `<module>(<line>:<col>)`, 1-based, e.g. `MyModule(10:5)`. Looked up in all of `scope`, whatever `modules` is: with `modules`, the result is what of those modules the items use or are used by (e.g. which elements of B and C module A uses). An item that matches no element in `scope` is an error."))
                        .put("relatedDirection", new JSONObject()
                                .put("type", "string")
                                .put("default", "both")
                                .put("enum", new JSONArray().put("both").put("uses").put("used"))
                                .put("description",
                                        "Direction for ALL `relatedElements` seeds. Allowed values: `both`, `uses`, `used`. Default: `both`."))
                )
                .put("additionalProperties", false);

        // Allow nesting `moreFilters` only at the root level.
        JSONObject rootWithMoreSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject(filterSchema.getJSONObject("properties").toMap())
                        .put("moreFilters", new JSONObject()
                                .put("type", "string")
                                .put("description",
                                        "Additional filter objects of the same structure as the root, as a JSON array or its JSON text (e.g. `[{\"names\":\"Foo\", \"modules\" : \"MyModule\"},{\"names\":\"Bar\"}]`). Results are merged (OR)."))
                        .put("minSymbols", new JSONObject()
                                .put("type", "integer")
                                .put("minimum", 0)
                                .put("default", MCPSearchUtils.DEFAULT_MIN_SYMBOLS)
                                .put("description",
                                        "An uncut answer shorter than this many JSON chars has `neighbors` too, up to this length: the elements that surround the found ones in the code of their modules, the nearest first, each shortened, with `extendsTotal` for its extensions. They do not have to match the filters. 0 for none. Default: " + MCPSearchUtils.DEFAULT_MIN_SYMBOLS + "."))
                        .put("maxSymbols", new JSONObject()
                                .put("type", "integer")
                                .put("minimum", 1)
                                .put("default", MCPSearchUtils.DEFAULT_MAX_SYMBOLS)
                                .put("description", "Approximate limit of the answer's size in JSON chars (>= 1): `/*…*/` stands for code left out. With `too large - max symbols hit` in `meta`, narrow the search or raise it. Default: " + MCPSearchUtils.DEFAULT_MAX_SYMBOLS + ".")))
                .put("additionalProperties", false);

        JSONObject inputSchema = new JSONObject()
                .put("type", "object")
                .put("title", "lsFusion code search query")
                .put("description",
                        "Search lsFusion elements using AND between the provided fields at the root level. " +
                                "Use `moreFilters` for OR (merge). If no filter fields are provided, search runs without filters.")
                .put("properties", rootWithMoreSchema.getJSONObject("properties"))
                .put("additionalProperties", false);

        // Output schema matches FindElementsResult / FindElementItem in McpToolset.kt
        JSONObject codePartSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("location", new JSONObject()
                                .put("type", "string")
                                .put("description", "Element location in source. Format: `<module>(<line>:<col>)` (1-based), e.g. `MyModule(10:5)`."))
                        .put("code", new JSONObject()
                                .put("type", "string")
                                .put("description", "Element source code snippet. May be shortened depending on output size limits."))
                        .put("metacodeStack", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string"))
                                .put("description", "Stack of enclosing `META` blocks (headers), from nearest to farthest. Omitted when element is not inside `META`.")));

        JSONObject itemSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("type", new JSONObject()
                                .put("type", "string")
                                .put("description", "Element type, e.g. `property`, `class`, `action`, ..."))
                        .put("name", new JSONObject()
                                .put("type", "string")
                                .put("description", "Canonical element name (best-effort). Omitted for unnamed statements."))
                        .put("moreNames", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string"))
                                .put("description", "Additional canonical names for the same declaration (e.g. from `EXTEND`)."))
                        .put("location", new JSONObject()
                                .put("type", "string")
                                .put("description", "Location of the main statement. Format: `<module>(<line>:<col>)` (1-based)."))
                        .put("code", new JSONObject()
                                .put("type", "string")
                                .put("description", "Main statement code snippet. May be shortened depending on output size limits."))
                        .put("metacodeStack", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string"))
                                .put("description", "Stack of enclosing `META` blocks for the main statement (headers), from nearest to farthest."))
                        .put("extends", new JSONObject()
                                .put("type", "array")
                                .put("items", codePartSchema)
                                .put("description", "Extensions of the element, each with its own `location`, `code` and `metacodeStack`: the implementations of an `ABSTRACT` property or action (`+=`, `ACTION+`), `EXTEND` statements and form `DESIGN`s. Looked up in all of `scope`, also outside `modules`. Only the first ones, the same limit for each element, or none if the answer does not fit into `maxSymbols` with all of them: `extendsTotal` is then their number."))
                        .put("extendsTotal", new JSONObject()
                                .put("type", "integer")
                                .put("description", "How many extensions the element has, when `extends` does not hold them all for lack of room: raise `maxSymbols` or narrow the search to get them. `neighbors` never have `extends`: search for the element itself to get them.")));

        JSONObject outputSchema = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("items", new JSONObject()
                                .put("type", "array")
                                .put("items", itemSchema)
                                .put("description", "Found elements (each item represents one declaration plus its extensions in `extends`)."))
                        .put("neighbors", new JSONObject()
                                .put("type", "array")
                                .put("items", itemSchema)
                                .put("description", "Elements that surround the found ones in the code of their modules, the nearest first, when an uncut answer is shorter than `minSymbols`: whether or not they match the filters, each with its code shortened and, of its extensions, only their number in `extendsTotal`."))
                        .put("meta", new JSONObject()
                                .put("type", "string")
                                .put("description", "Optional single-line meta reason (e.g. `too long - timeout hit`, `too large - max symbols hit`). With `relatedElements`, `too long - timeout hit` goes on to tell how far the search got: that all directly related elements are found, or the locations of the given elements whose directly related ones are not all found."))
                        .put("errors", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string"))
                                .put("description", "List of errors encountered during search (e.g. timeouts, internal errors).")))
                .put("required", new JSONArray().put("items"));

        return new JSONObject()
                .put("name", TOOL_NAME)
                .put("description",
                        "Find and inspect lsFusion elements. Use it rather than a text search to learn which element a name is, what a property or an action takes, where an element is declared, what there is for a class or in a module, what uses an element or extends it; use a text search for the lines a text is in, a comment, or a file that is not lsFusion code. Results are prioritized (first what the given `modules` declare or extend and what `names` gives whole, then the rest; in each, the nearest first — to `relatedElements`, by the links between; of `classes`, what takes the class itself before what takes its parents —, then modules/classes > properties > actions > forms > others) and automatically truncated to a 'brief' (keeping key parts) to fit maxSymbols. Combine the filters you know in one call. If what you need is not in a complete answer, search with fewer filters or by `relatedElements`; if the call times out, or `meta` has `too long - timeout hit` (the search has " + MCPSearchUtils.TIMEOUT_SECS + " s), with narrower ones (`modules`, `requiredModules: false`, `elementTypes`). A found `ABSTRACT` property or action comes with all its implementations in `extends` (if they do not fit, only with the first ones or none, and their number in `extendsTotal`): they are looked up in all of `scope`, also outside `modules`.")
                .put("inputSchema", inputSchema)
                .put("outputSchema", outputSchema);
    }

    protected static JSONObject readJsonBody(@NotNull FullHttpRequest request) throws Exception {
        // createJsonReader() wraps the request content for us, avoiding the platform-internal io.netty.buffer API.
        try (JsonReader reader = createJsonReader(request)) {
            JsonElement element = JsonParser.parseReader(reader);
            if (element == null || element.isJsonNull()) { // empty body
                return new JSONObject();
            }
            return new JSONObject(element.toString());
        }
    }

    protected void sendJsonResponse(@NotNull ChannelHandlerContext ctx,
                                    @NotNull FullHttpRequest req,
                                    @NotNull JSONObject json) {
        // send() builds an application/json response (with Content-Length) without us touching io.netty.buffer.
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        BufferExposingByteArrayOutputStream out = new BufferExposingByteArrayOutputStream();
        out.write(bytes, 0, bytes.length);
        send(out, req, ctx);
    }
}