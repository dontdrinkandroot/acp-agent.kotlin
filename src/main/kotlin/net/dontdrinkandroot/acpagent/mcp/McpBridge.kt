package net.dontdrinkandroot.acpagent.mcp

import com.agentclientprotocol.model.SessionModeId
import com.agentclientprotocol.model.ToolKind
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.BuildInfo
import net.dontdrinkandroot.acpagent.tools.AgentTool
import net.dontdrinkandroot.acpagent.tools.McpToolIdentity
import net.dontdrinkandroot.acpagent.tools.ToolContext
import net.dontdrinkandroot.acpagent.tools.ToolResult

public class McpServerConnection(
    val name: String,
    private val client: Client,
    private val onClose: (suspend () -> Unit)? = null,
) {
    public suspend fun listTools(): List<Tool> {
        val result = client.listTools()
        return result.tools
    }

    public suspend fun callTool(toolName: String, arguments: JsonObject): McpCallResult {
        val argMap = arguments.toJsonValueMap()
        val result = client.callTool(name = toolName, arguments = argMap)
        val content = result.content.filterIsInstance<TextContent>()
            .joinToString("\n") { it.text }
        return McpCallResult(content, result.isError == true)
    }

    public suspend fun close() {
        client.close()
        onClose?.invoke()
    }
}

public data class McpCallResult(
    val text: String,
    val isError: Boolean
)

/**
 * An [AgentTool] backed by a single MCP tool. The server's behavior
 * annotations ([Tool.annotations]) drive the display and, when
 * [trustAnnotations] is set, the permission decision: `readOnlyHint: true`
 * marks the tool non-mutating so it runs without a permission prompt, while
 * absent/unset hints keep the pessimistic default (mutating, always prompts).
 * Annotations are untrusted hints per the MCP spec - trusting them is an
 * explicit operator decision (`mcp.trustAnnotations`, default enabled).
 */
public class McpTool(
    private val server: McpServerConnection,
    private val tool: Tool,
    private val trustAnnotations: Boolean,
) : AgentTool {
    override val name = tool.name
    override val description = tool.description ?: "MCP tool '${tool.name}' from server '${server.name}'"
    override val kind: ToolKind = annotationsKind(tool, trustAnnotations)
    override val mutating: Boolean = !(trustAnnotations && tool.annotations?.readOnlyHint == true)
    override val mcpIdentity: McpToolIdentity = McpToolIdentity(server.name, tool.name)

    /**
     * Deliberately independent of [mutating]: a server tool is gated by the
     * permission decision alone, exactly like `bash`'s own semantics, not by
     * the local file tools' mode gate.
     */
    override val modes: List<SessionModeId> = emptyList()

    /**
     * Never path-scoped: a server schema is arbitrary, so a `path` member says
     * nothing about what the tool touches. Treating one as the agent's target
     * would let an MCP call slip past the permission prompt by naming a path
     * inside the project.
     */
    override fun targetPath(arguments: JsonObject): String? = null

    /**
     * The server's input schema, serialized verbatim via the SDK's own
     * [McpJson] (encodeDefaults on, explicitNulls off), so `required`, `$defs`
     * and `$schema` round-trip losslessly - the LLM must know which MCP
     * arguments are mandatory. The SDK pins `type = "object"` (@EncodeDefault),
     * so the wire shape always carries it.
     */
    override val parameters: JsonObject = McpJson.encodeToJsonElement(tool.inputSchema).jsonObject

    /**
     * The server-provided display name, when annotated; null (bare tool name)
     * otherwise. MCP tool names are frequently prefixed machine names
     * (`mcp__github__create_issue`), so the annotation carries real value in
     * permission prompts - the JetBrains client renders only the title.
     */
    override fun title(arguments: JsonObject): String? = when {
        trustAnnotations -> tool.annotations?.title?.takeIf { it.isNotBlank() }
        else -> null
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        val result = server.callTool(name, arguments)
        return ToolResult(result.text, result.isError)
    }
}

/**
 * Maps the server's behavior hints onto an ACP tool kind for display only.
 * A mutating tool that may be destructive (`destructiveHint != false`, the
 * spec default) shows as [ToolKind.DELETE]; a mutating additive tool as
 * [ToolKind.EDIT]; a read-only tool as [ToolKind.OTHER] (the agent has no
 * evidence about what it reads). Untrusted or absent hints degrade to
 * [ToolKind.OTHER].
 */
private fun annotationsKind(tool: Tool, trustAnnotations: Boolean): ToolKind {
    if (!trustAnnotations) return ToolKind.OTHER
    val annotations = tool.annotations ?: return ToolKind.OTHER
    if (annotations.readOnlyHint == true) return ToolKind.OTHER
    return if (annotations.destructiveHint == false) ToolKind.EDIT else ToolKind.DELETE
}

public fun JsonObject.toJsonValueMap(): Map<String, Any?> = buildMap {
    for ((key, value) in this@toJsonValueMap) {
        put(key, value.toAny())
    }
}

private fun JsonElement.toAny(): Any? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> when {
        isString -> content
        else -> contentOrNull?.let { content ->
            content.toBooleanStrictOrNull()
                ?: content.toIntOrNull()
                ?: content.toDoubleOrNull()
                ?: content
        }
    }

    is JsonObject -> toJsonValueMap()
    is JsonArray -> map { it.toAny() }
}

public fun createMcpClientInfo(): Implementation = Implementation(name = "acp-agent", version = BuildInfo.version)
