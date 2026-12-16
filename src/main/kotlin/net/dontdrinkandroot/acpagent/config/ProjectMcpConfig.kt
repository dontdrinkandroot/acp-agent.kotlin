package net.dontdrinkandroot.acpagent.config

import com.agentclientprotocol.model.EnvVariable
import com.agentclientprotocol.model.HttpHeader
import com.agentclientprotocol.model.McpServer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** The project-local MCP server declaration. */
internal const val PROJECT_MCP_FILE: String = "mcp.json"

/** The MCP declaration's cwd-relative path. */
internal const val PROJECT_MCP_RELATIVE_PATH: String = "$PROJECT_CONFIG_DIR/$PROJECT_MCP_FILE"

/** The declaration as read: the file it came from plus its parsed servers. */
internal data class ProjectMcpSource(
    val file: Path,
    val servers: List<McpServer>,
)

/**
 * Parses `<cwd>/.ddr-acp-agent/mcp.json` without touching the filesystem.
 *
 * The file mirrors the client's `mcpServers` declaration in a typed, name-keyed map, plus the
 * optional `$schema` editor directive. It is strict at every level: a checked-in typo must fail
 * the session instead of silently dropping a server. Values stay literal - no environment
 * expansion is applied to commands, arguments, URLs, headers or environment entries.
 */
internal fun parseProjectMcpConfig(text: String): List<McpServer> {
    val root = try {
        Json.parseToJsonElement(text)
    } catch (e: SerializationException) {
        throw IllegalArgumentException("not valid JSON: ${e.message}", e)
    }
    val rootObject = root as? JsonObject
        ?: throw IllegalArgumentException("top level must be a JSON object")
    rootObject.requireEditorDirective()
    rootObject.keys.forEach { key ->
        if (key == "mcpServers" || key == SCHEMA_DIRECTIVE) return@forEach
        throw IllegalArgumentException(
            "unknown key '$key': an MCP file may only carry an mcpServers group and the " +
                    "$SCHEMA_DIRECTIVE directive"
        )
    }
    val serversValue = rootObject["mcpServers"]
        ?: throw IllegalArgumentException("mcpServers is required")
    val serversObject = serversValue as? JsonObject
        ?: throw IllegalArgumentException("mcpServers must be an object")
    return serversObject.map { (name, entry) -> parseServer(name, entry) }
}

private fun parseServer(name: String, element: JsonElement): McpServer {
    if (name.isBlank()) throw IllegalArgumentException("mcpServers must not contain a blank server name")
    val path = "mcpServers.$name"
    val entry = element as? JsonObject ?: throw IllegalArgumentException("$path must be an object")
    val type = entry.requiredStringValue(path, "type")
    if (type !in PROJECT_MCP_SERVER_TYPES) {
        throw IllegalArgumentException(
            "$path.type must be one of ${PROJECT_MCP_SERVER_TYPES.joinToString(", ")}, got '$type'"
        )
    }
    val allowedKeys = when (type) {
        "stdio" -> PROJECT_MCP_STDIO_KEYS
        else -> PROJECT_MCP_HTTP_KEYS
    }
    entry.keys.forEach { key ->
        if (key !in allowedKeys) {
            throw IllegalArgumentException(
                "unknown key '${qualified(path, key)}': allowed keys for '$type' are " +
                        allowedKeys.joinToString(", ")
            )
        }
    }
    return when (type) {
        "stdio" -> {
            val command = entry.requiredNonBlankStringValue(path, "command")
            val args = entry.optionalStringArray(path, "args") ?: emptyList()
            val env = entry.optionalStringMap(path, "env")
                ?.map { (envName, value) -> EnvVariable(envName, value) }
                ?: emptyList()
            McpServer.Stdio(name = name, command = command, args = args, env = env)
        }

        "http" -> McpServer.Http(
            name = name,
            url = entry.requiredNonBlankStringValue(path, "url"),
            headers = entry.optionalHeaders(path),
        )

        else -> McpServer.Sse(
            name = name,
            url = entry.requiredNonBlankStringValue(path, "url"),
            headers = entry.optionalHeaders(path),
        )
    }
}

private fun JsonObject.optionalHeaders(path: String): List<HttpHeader> =
    optionalStringMap(path, "headers")
        ?.map { (name, value) -> HttpHeader(name, value) }
        ?: emptyList()

private fun JsonObject.requiredStringValue(path: String, key: String): String {
    if (!containsKey(key)) throw IllegalArgumentException("${qualified(path, key)} is required")
    return stringValue(path, key) ?: throw IllegalArgumentException("${qualified(path, key)} must be a string")
}

private fun JsonObject.requiredNonBlankStringValue(path: String, key: String): String =
    requiredStringValue(path, key).also {
        if (it.isBlank()) throw IllegalArgumentException("${qualified(path, key)} must not be blank")
    }

private fun JsonObject.optionalStringArray(path: String, key: String): List<String>? {
    val value = this[key] ?: return null
    if (value is JsonNull) return null
    val array = value as? JsonArray
        ?: throw IllegalArgumentException("${qualified(path, key)} must be an array of strings")
    return array.mapIndexed { index, item ->
        (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw IllegalArgumentException("${qualified(path, key)}[$index] must be a string")
    }
}

private fun JsonObject.optionalStringMap(path: String, key: String): Map<String, String>? {
    val value = this[key] ?: return null
    if (value is JsonNull) return null
    val map = value as? JsonObject
        ?: throw IllegalArgumentException("${qualified(path, key)} must be an object of strings")
    return map.mapValues { (mapKey, element) ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw IllegalArgumentException("${qualified(path, key)}.$mapKey must be a string")
    }
}

/** The server types the project declaration accepts. */
internal val PROJECT_MCP_SERVER_TYPES: Set<String> = setOf("stdio", "http", "sse")

/** The keys a `stdio` server entry may carry. */
internal val PROJECT_MCP_STDIO_KEYS: Set<String> = setOf("type", "command", "args", "env")

/** The keys an `http` or `sse` server entry may carry. */
internal val PROJECT_MCP_HTTP_KEYS: Set<String> = setOf("type", "url", "headers")

/**
 * Reads the project MCP declaration from [cwd]. A missing file means "no change" (`null`);
 * everything else fails loudly and names the file, so a broken declaration fails only the
 * session that asked for it.
 */
internal fun readProjectMcpConfig(cwd: Path): ProjectMcpSource? {
    val file = cwd.resolve(PROJECT_CONFIG_DIR).resolve(PROJECT_MCP_FILE)
    if (!Files.exists(file)) return null
    require(Files.isRegularFile(file)) { "project MCP file '$file' is not a regular file" }
    val text = runCatching { File(file.toString()).readText() }
        .getOrElse { failure ->
            throw IllegalArgumentException("project MCP file '$file' cannot be read: ${failure.message}", failure)
        }
    val servers = try {
        parseProjectMcpConfig(text)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("project MCP file '$file': ${e.message}", e)
    }
    return ProjectMcpSource(file = file, servers = servers)
}
