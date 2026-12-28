package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.SessionModeId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.tools.MODE_PLAN
import net.dontdrinkandroot.acpagent.tools.McpToolIdentity

/**
 * A JetBrains Air client, recognised from its `initialize` declaration
 * (`clientCapabilities._meta.jetbrains.air`, `docs/air-extensions.md` in
 * `agentclientprotocol/codex-acp` and `agentclientprotocol/claude-agent-acp`).
 * Every Air-only `_meta.jetbrains.air` key goes to such a client only; every
 * other client keeps the standard ACP wire. [capabilities] are the extension
 * names the client declared - opt-in extensions are active only when listed.
 */
internal data class AirClient(val capabilities: Set<String>) {
    fun declares(capability: String): Boolean = capability in capabilities
}

/** The only extension this agent gates on the client's capability list so far. */
internal const val AIR_CAPABILITY_LOAD_REPLAY_END = "loadReplayEnd"

/**
 * Parses the `initialize` client `_meta` into an [AirClient], or null when the
 * client is not JetBrains Air. Air requires `_meta.jetbrains.air` to be an
 * object whose `version` is an integer of at least 1; the `capabilities` list
 * is a string array (missing or non-array declares none, unknown names are
 * kept but never queried). A malformed declaration is not Air.
 */
internal fun parseAirClient(meta: JsonElement?): AirClient? {
    val declaration = meta
        ?.asJsonObjectOrNull()
        ?.get("jetbrains")
        ?.asJsonObjectOrNull()
        ?.get("air")
        ?.asJsonObjectOrNull()
        ?: return null
    val version = (declaration["version"] as? JsonPrimitive)
        ?.takeUnless { it is JsonNull || it.isString }
        ?.longOrNull
        ?: return null
    if (version < 1) return null
    val capabilities = (declaration["capabilities"] as? JsonArray)
        .orEmpty()
        .mapNotNull { element -> (element as? JsonPrimitive)?.takeIf { it.isString }?.content }
        .toSet()
    return AirClient(capabilities)
}

/**
 * The one builder of an Air `_meta` payload: `jetbrains.air` with `version: 1`
 * and the extension's keys, beside the given sibling top-level `_meta` keys
 * (`is_mcp_tool_call`, `is_mcp_tool_approval`). Every Air payload site calls
 * it, so the version and the nesting cannot drift between them.
 */
internal fun airMeta(
    vararg siblingKeys: Pair<String, JsonElement>,
    payload: JsonObjectBuilder.() -> Unit = {},
): JsonObject = buildJsonObject {
    put("jetbrains", buildJsonObject {
        put("air", buildJsonObject {
            put("version", 1)
            payload()
        })
    })
    siblingKeys.forEach { (key, value) -> put(key, value) }
}

/** The Air kind hint of a session mode: `plan` for plan mode, `standard` for build and bash. */
internal fun airModeKind(mode: SessionModeId): String = when (mode) {
    MODE_PLAN -> "plan"
    else -> "standard"
}

/**
 * The reason an out-of-project path prompt carries: the path lies outside the
 * session directory and the configured directories, which is exactly the
 * `PROMPT` outcome of the path-permission decision for a path-scoped tool.
 */
internal const val AIR_PATH_PROMPT_DESCRIPTION =
    "The path lies outside the session directory and the configured directories."

/**
 * The `_meta` of a permission request for an Air client: the presentation
 * record with the tool call's announced title as heading and, for a path
 * prompt, the reason; an MCP call's request additionally carries the approval
 * mark beside the namespace. Null for a non-Air client.
 */
internal fun airPermissionMeta(
    airClient: AirClient?,
    title: String,
    pathPrompt: Boolean,
    mcpApproval: Boolean,
): JsonObject? = airClient?.let {
    val siblings = if (mcpApproval) {
        arrayOf<Pair<String, JsonElement>>("is_mcp_tool_approval" to JsonPrimitive(true))
    } else {
        emptyArray()
    }
    airMeta(*siblings) {
        put("permission", buildJsonObject {
            put("version", 1)
            put("title", title)
            if (pathPrompt) put("description", AIR_PATH_PROMPT_DESCRIPTION)
        })
    }
}

/**
 * The `_meta` of an MCP tool-call announcement for an Air client: the call is
 * marked and names its server and server-side tool. Null for a local tool or a
 * non-Air client.
 */
internal fun airMcpToolCallMeta(airClient: AirClient?, identity: McpToolIdentity?): JsonObject? =
    if (airClient == null || identity == null) null else airMeta("is_mcp_tool_call" to JsonPrimitive(true)) {
        put("mcp", buildJsonObject {
            put("server", identity.server)
            put("tool", identity.tool)
        })
    }

private fun JsonElement.asJsonObjectOrNull(): JsonObject? = this as? JsonObject
