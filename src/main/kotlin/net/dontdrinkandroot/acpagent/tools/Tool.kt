package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.config.AgentsMdBudget
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities

/** Total budget of a title's argument part, the `...` marker included. */
private const val MAX_TITLE_ARGUMENTS_LENGTH = 100

/** The kept prefix: the budget minus the three characters of the `...` marker. */
private const val MAX_TITLE_ARGUMENTS_KEEP = MAX_TITLE_ARGUMENTS_LENGTH - 3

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

private fun String.truncateForTitle(): String = cappedAt(MAX_TITLE_ARGUMENTS_KEEP)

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
 * A tool call whose arguments do not decode, carrying the user-facing error
 * text. [requiredString] and friends raise it so a tool body reads as
 * straight-line decoding; the tool boundary turns it back into the failed
 * [ToolResult] the hand-written `?: return ToolResult(argError)` preamble used
 * to build, keeping the argument error texts and their precedence (arguments
 * are validated before any policy check) in one place.
 */
internal class InvalidToolArguments(public override val message: String) : Exception(message)

/**
 * Runs a tool body as a safe [ToolResult] conversion: a cancelled turn
 * (`session/cancel`) must abort the call, so [CancellationException] is
 * rethrown (a swallowed cancellation would surface as a bogus failed tool
 * result and continue the turn); [InvalidToolArguments] becomes its plain
 * error text (no failure label - the call was malformed, not the operation);
 * every other failure becomes an error [ToolResult] carrying the exception
 * message. All tools execute through this (directly or via
 * `runShellCommand`), so the cancellation contract holds structurally instead
 * of per-tool catch clause.
 */
internal suspend inline fun executeSafely(failureLabel: String, body: suspend () -> ToolResult): ToolResult = try {
    body()
} catch (e: CancellationException) {
    throw e
} catch (e: InvalidToolArguments) {
    ToolResult(e.message, true)
} catch (e: Exception) {
    ToolResult("$failureLabel: ${e.message}", true)
}

/**
 * The boundary of a tool whose decode and policy prologue must stay **outside**
 * [executeSafely]: a malformed call is the plain argument error, while a policy
 * failure (a broken `.aiignore`) still propagates as the exception the
 * executor turns into the model-facing error - the policy read is a
 * precondition, not the operation. Tools without such a prologue call
 * [executeSafely] directly, which reports a decode failure the same way.
 */
internal suspend inline fun toolCall(body: suspend () -> ToolResult): ToolResult = try {
    body()
} catch (e: InvalidToolArguments) {
    ToolResult(e.message, true)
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

/** The type name the integer-argument errors state (`'limit' must be an integer`). */
internal const val INTEGER_ARG = "an integer"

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

/**
 * Reads a required string argument, raising [InvalidToolArguments] with the
 * [argError] text for a missing key, an explicit null or a wrong type: the
 * concise form of `stringArg(name) ?: return ToolResult(argError(name), true)`
 * for a tool body that reports through [executeSafely]. The distinct texts for
 * "missing" and "explicit null" survive, because [argError] inspects the raw
 * value.
 */
internal fun JsonObject.requiredString(name: String): String =
    stringArg(name) ?: throw InvalidToolArguments(argError(name))

/**
 * Rejects an optional argument that is present but an explicit JSON null, so a
 * tool that would otherwise substitute a default (e.g. the session cwd)
 * reports the malformed call instead of silently coercing the null.
 */
internal fun JsonObject.rejectNull(name: String, type: String = "a string") {
    if (isNullArg(name)) throw InvalidToolArguments(argError(name, type))
}

/**
 * Reads an optional string argument, rejecting an explicit JSON null instead of
 * letting the caller substitute a default for it: the default is for an
 * argument the model left out, not for one it set to null.
 */
internal fun JsonObject.optionalString(name: String): String? {
    rejectNull(name)
    return stringArg(name)
}

/**
 * Reads an optional boolean argument: absent reads as null (the default),
 * while an explicit null or any non-boolean value is rejected as
 * [InvalidToolArguments] instead of being coerced.
 */
internal fun JsonObject.optionalBoolean(name: String): Boolean? {
    if (this[name] == null) return null
    rejectNull(name, "a boolean")
    return (this[name] as? JsonPrimitive)
        ?.takeIf { !it.isString }
        ?.booleanOrNull
        ?: throw InvalidToolArguments(argError(name, "a boolean"))
}

public data class ToolResult(
    val text: String,
    val isError: Boolean = false,
    val diffs: List<ToolResultDiff> = emptyList(),
    /** Media delivered beside the text; an empty list keeps the text-only wire shape. */
    val media: List<ToolMedia> = emptyList(),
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
     * The spawn seam of `bash`/`run` ([CommandRunner]): the direct runner when the inner
     * sandbox is disabled, the session-bound sandboxed runner otherwise. Required like
     * [fileExclusions] - a construction path that forgot it must not silently spawn
     * an unsandboxed command.
     */
    internal val commandRunner: CommandRunner,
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
    /**
     * The governing mode of the turn (captured at turn start): `run` uses it
     * to refuse mutating configurations in plan mode. Defaults to build for
     * direct tool invocations that have no session mode.
     */
    val mode: SessionModeId = MODE_BUILD,
    /**
     * The selected model's input modalities (image/file), read when the tool runs -
     * a lambda because the model can change between iterations. Fail-closed default:
     * a construction path without model info refuses media instead of sending it to
     * a model it cannot vouch for.
     */
    val modelCapabilities: () -> ModelCapabilities = { ModelCapabilities() },
    /**
     * The live-output sink of the command tool call currently executing; `ToolCallExecutor` binds
     * it per call via [withCommandOutput]. Presentation only: null (a call outside the executor)
     * streams nothing.
     */
    internal val commandOutput: CommandOutputSink? = null,
) {

    /** A copy of this context with [sink] bound as the command call's live-output sink. */
    internal fun withCommandOutput(sink: CommandOutputSink): ToolContext = ToolContext(
        cwd = cwd,
        client = client,
        clientCapabilities = clientCapabilities,
        sessionId = sessionId,
        updatePlan = updatePlan,
        fileStore = fileStore,
        bashTimeoutSeconds = bashTimeoutSeconds,
        commandRunner = commandRunner,
        fileExclusions = fileExclusions,
        webFetchAllowPrivate = webFetchAllowPrivate,
        agentsMdBudget = agentsMdBudget,
        modeStatusText = modeStatusText,
        mode = mode,
        modelCapabilities = modelCapabilities,
        commandOutput = sink,
    )
}

/**
 * The MCP identity of a tool bridged from an MCP server: the configured
 * server name and the server-side tool name, both verbatim. Carried by
 * [AgentTool.mcpIdentity] so the executor can mark an MCP call for a
 * JetBrains Air client; a local tool has none.
 */
public data class McpToolIdentity(val server: String, val tool: String)

public interface AgentTool {
    public val name: String
    public val description: String
    public val parameters: JsonObject
    public val kind: ToolKind
    public val mutating: Boolean

    /** Set only for tools bridged from an MCP server; a local tool leaves it null. */
    public val mcpIdentity: McpToolIdentity? get() = null

    /**
     * True for the command tools (`bash`, `run`): a call of such a tool announces a terminal on a
     * client that declared a terminal channel. Marked explicitly instead of derived from
     * [ToolKind.EXECUTE], because MCP tools carry arbitrary kinds and must never open a terminal.
     */
    public val isCommandTool: Boolean get() = false

    /**
     * The modes the tool is offered in; empty means every mode. A mutating tool
     * defaults to [BUILD_AND_BASH_MODES], so "a mode that may modify the
     * filesystem is withheld in plan mode" holds structurally instead of per
     * tool; a mutating tool that must run in every mode (an MCP tool) says so
     * explicitly.
     */
    public val modes: List<SessionModeId>
        get() = if (mutating) BUILD_AND_BASH_MODES else emptyList()

    /**
     * The filesystem target of the tool, derived from its arguments, or null
     * when the tool is not path-scoped. Drives the in-project / out-of-project
     * permission decision. The default is the `path` argument every
     * path-scoped tool takes.
     */
    public fun targetPath(arguments: JsonObject): String? = arguments.stringArg("path")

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
