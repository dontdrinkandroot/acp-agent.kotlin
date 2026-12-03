package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.config.AgentsMdBudget

private const val MAX_TITLE_ARGUMENTS_LENGTH = 100
private const val MAX_TITLE_ARGUMENTS_KEEP = 97

/**
 * Formats a tool-call title for the `run` tool: `run(config)` or
 * `run(config: arg1 arg2)`. The config name always leads and is never truncated
 * (it identifies *what* runs); only the args part is capped at
 * [MAX_TITLE_ARGUMENTS_LENGTH] so long args cannot push the name out of the
 * title. Order-independent: reads named keys instead of the JSON insertion
 * order the model chose.
 */
public fun formatRunToolTitle(config: String?, args: List<String>?): String = when {
    config == null -> "run"
    args.isNullOrEmpty() || args.all { it.isBlank() } -> "run($config)"
    else -> "run($config: ${args.joinToString(" ").flattenForTitle().truncateForTitle()})"
}

/**
 * Formats a tool-call title for the run-config write tools:
 * `create_run_config(name)` / `create_run_config(name: command, ...)`. The
 * config name always leads and is never truncated; the optional command and
 * description follow, each capped at [MAX_TITLE_ARGUMENTS_LENGTH].
 * Order-independent.
 */
public fun formatRunConfigToolTitle(toolName: String, name: String, command: String?, description: String?): String =
    buildString {
        append(toolName).append('(').append(name)
        command?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.flattenForTitle().truncateForTitle()) }
        description?.takeIf { it.isNotBlank() }?.let { append(", description: ").append(it.flattenForTitle().truncateForTitle()) }
        append(')')
    }

private fun String.truncateForTitle(): String =
    if (length > MAX_TITLE_ARGUMENTS_LENGTH) take(MAX_TITLE_ARGUMENTS_KEEP) + "..." else this

/**
 * Formats a human-readable tool-call title as `name(key: value, ...)` for
 * permission prompts and tool-call progress. Values are shown unquoted, blank
 * values are skipped and each value part is capped at
 * [MAX_TITLE_ARGUMENTS_LENGTH] characters.
 *
 * The JetBrains ACP client renders only the `title` of a tool call in its
 * permission prompts (the `rawInput` wire field is not displayed), so tools
 * with meaningful arguments should use this via [AgentTool.title]. Clients
 * that do render `rawInput` (e.g. Zed) are unaffected.
 */
public fun formatToolTitle(name: String, arguments: JsonObject): String {
    val rendered = arguments.mapNotNull { (key, value) ->
        val content = value.primitiveContentOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        "$key: ${content.flattenForTitle().truncateForTitle()}"
    }
    val joined = rendered.joinToString(", ")
    return if (joined.isEmpty()) name else "$name($joined)"
}

private fun JsonElement.primitiveContentOrNull(): String? = when (this) {
    is JsonPrimitive -> if (this is JsonNull) null else content
    else -> null
}

/**
 * Permission prompts and progress render the title on a single line; embedded
 * newlines (multi-line shell commands, file contents) are flattened to
 * spaces so the title stays one line.
 */
private fun String.flattenForTitle(): String =
    replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')

/**
 * Runs a tool body as a safe [ToolResult] conversion: a cancelled turn
 * (`session/cancel`) must abort the call, so [CancellationException] is
 * rethrown (a swallowed cancellation would surface as a bogus failed tool
 * result and continue the turn); every other failure becomes an error
 * [ToolResult] carrying the exception message. All tools execute through this
 * (directly or via `runShellCommand`), so the cancellation contract holds
 * structurally instead of per-tool catch clause.
 */
internal suspend inline fun executeSafely(failureLabel: String, body: suspend () -> ToolResult): ToolResult = try {
    body()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    ToolResult("$failureLabel: ${e.message}", true)
}

/**
 * Reads a string tool argument. Returns null when the key is absent, holds an
 * explicit JSON null, or is not a JSON primitive - combine with [argError] to
 * render the matching error. Kept non-throwing so [AgentTool.targetPath] and
 * [AgentTool.title] can use it for malformed arguments, too.
 */
public fun JsonObject.stringArg(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

/**
 * Reads an integer tool argument; null when absent, an explicit JSON null, or
 * not a number.
 */
public fun JsonObject.longArg(name: String): Long? =
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull

/**
 * The user-facing error for a [stringArg]/[longArg] result of null: missing
 * key, explicit null, or wrong type.
 */
public fun JsonObject.argError(name: String, type: String = "a string"): String =
    when (this[name]) {
        null -> "Missing '$name'"
        is JsonNull -> "'$name' must not be null"
        else -> "'$name' must be $type"
    }

/**
 * Reads a string-array tool argument; null when the key is absent or holds an
 * explicit JSON null. Elements that are not strings (numbers, booleans,
 * objects, null elements) are rejected with null so the caller renders
 * [argError] - the same strictness as [stringArg]/[longArg] for scalars.
 */
public fun JsonObject.stringListArg(name: String): List<String>? {
    val value = this[name]
    if (value == null || value is JsonNull) return null
    if (value !is JsonArray) return null
    return value.map { element ->
        (element as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content ?: return null
    }
}

/**
 * True when the argument is present but an explicit JSON null. Optional
 * arguments whose null value would otherwise be silently coerced (e.g. into
 * the string "null") are rejected with this check.
 */
public fun JsonObject.isNullArg(name: String): Boolean = this[name] is JsonNull

public data class ToolResult(
    val text: String,
    val isError: Boolean = false,
    val diffs: List<ToolResultDiff> = emptyList(),
)

/**
 * One file-change payload of a [ToolResult], emitted as a
 * `ToolCallContent.Diff` content block on the completed tool-call update so
 * clients can render the modification without relying on the client fs proxy.
 * `oldText` is null for new files.
 */
public data class ToolResultDiff(
    val path: String,
    val newText: String,
    val oldText: String? = null,
)

internal val MODE_PLAN = SessionModeId("plan")
internal val MODE_BUILD = SessionModeId("build")
internal val MODE_BASH = SessionModeId("bash")

/**
 * The session modes, in the order the client sees them (plan, build, bash).
 * The membership check for persisted/legacy mode ids uses this list so the
 * valid set is defined exactly once.
 */
internal val ALL_MODES = listOf(MODE_PLAN, MODE_BUILD, MODE_BASH)

/**
 * Modes that may mutate the filesystem: write/edit/move/delete tools are
 * filtered to these by [ToolRegistry] and withheld in plan mode.
 */
internal val BUILD_AND_BASH_MODES = listOf(MODE_BUILD, MODE_BASH)

public class ToolContext internal constructor(
    val cwd: String,
    val client: ClientSessionOperations?,
    val clientCapabilities: ClientCapabilities,
    val sessionId: SessionId,
    val updatePlan: suspend (List<PlanEntry>) -> Unit = {},
    internal val fileStore: FileStore = LocalFileStore(),
    internal val bashTimeoutSeconds: Int = 600,
    /**
     * The file-access exclusion policy of this turn ([FileAccessExclusions]:
     * the code floor plus the `.aiignore` chain): a direct target an axis
     * excludes is refused, listings/searches hide matches. No default - a
     * construction path that forgot the policy would silently fall back to a
     * different rule set.
     */
    internal val fileExclusions: FileAccessExclusions,
    /**
     * When true, `web_fetch` may reach non-public hosts (loopback, link-local,
     * private, CGNAT, IPv6 unique-local, multicast, ...)
     * (config `tools.webFetch.allowPrivate`). Default false: the SSRF guard
     * blocks them so a prompt cannot probe internal networks.
     */
    internal val webFetchAllowPrivate: Boolean = false,
    /**
     * The AGENTS.md budget the `check_agents_md_budget` tool compares against
     * (config `tools.agentsMdBudget`, layered defaults -> base file -> project
     * overlay). It gates nothing - the tool only reports.
     */
    internal val agentsMdBudget: AgentsMdBudget = AgentsMdBudget(),
    /**
     * The mode status text of the turn-captured governing mode ("Mode: plan.
     * Read-only: ... Available tools: ...") - the same text the modal status
     * messages carry. Served by the `get_current_mode` tool; a lambda so the
     * value is read at execution time, not request-assembly time.
     */
    val modeStatusText: () -> String = { "" },
)

public interface AgentTool {
    public val name: String
    public val description: String
    public val parameters: JsonObject
    public val kind: ToolKind
    public val mutating: Boolean

    public val modes: List<SessionModeId>
        get() = emptyList()

    /**
     * The filesystem target of the tool, derived from its arguments, or null
     * when the tool is not path-scoped. Drives the in-project / out-of-project
     * permission decision.
     */
    public fun targetPath(arguments: JsonObject): String? = null

    /**
     * All filesystem targets of the tool, derived from its arguments, or empty
     * when the tool is not path-scoped. Drives the in-project / out-of-project
     * permission decision (every target must lie inside the session cwd) and
     * the client's follow-along locations. Defaults to [targetPath] when
     * present; tools touching several paths (e.g. move) override this.
     */
    public fun targetPaths(arguments: JsonObject): List<String> =
        targetPath(arguments)?.let { listOf(it) } ?: emptyList()

    /**
     * A human-readable title for a tool call, defaulting to the tool name.
     * The JetBrains ACP client renders only this field in permission prompts
     * (`rawInput` is not displayed), so tools with meaningful arguments should
     * return a short `name(key: value, ...)` summary via [formatToolTitle].
     * Returns null to fall back to the bare tool name; when JetBrains starts
     * rendering `rawInput` the overrides can be dropped and the call sites
     * revert to `tool.name` unchanged.
     */
    public fun title(arguments: JsonObject): String? = null

    public suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult
}
