package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import com.agentclientprotocol.rpc.ACPJson
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.dontdrinkandroot.acpagent.tools.*
import java.security.MessageDigest

private val logger = KotlinLogging.logger {}

/**
 * One permission option offered in `session/request_permission`: the wire id,
 * the display name and the kind. The kind carries the semantics - an
 * `ALLOW_*` option permits the call, a `REJECT_*` option denies it, and the
 * `*_ALWAYS` kinds additionally arm the session's permanent decision - so the
 * decision never depends on the id spelling.
 */
private class PermissionChoice(
    val id: String,
    val name: String,
    val kind: PermissionOptionKind,
) {
    /** True for the two allowing kinds (once and always). */
    val allows: Boolean
        get() = kind == PermissionOptionKind.ALLOW_ONCE || kind == PermissionOptionKind.ALLOW_ALWAYS

    fun toPermissionOption(): PermissionOption = PermissionOption(PermissionOptionId(id), name, kind)
}

private val PERMISSION_OPTIONS = listOf(
    PermissionChoice("allow_once", "Allow Once", PermissionOptionKind.ALLOW_ONCE),
    PermissionChoice("allow_always", "Allow Always", PermissionOptionKind.ALLOW_ALWAYS),
    PermissionChoice("reject_once", "Reject Once", PermissionOptionKind.REJECT_ONCE),
    PermissionChoice("reject_always", "Reject Always", PermissionOptionKind.REJECT_ALWAYS),
)

/**
 * The outcome of the permission stage for one tool call: allowed to run,
 * refused by the user (or by a cancellation of the prompt), or refused by the
 * configured policy without a prompt at all.
 */
internal enum class PermissionOutcome { ALLOWED, DENIED, REFUSED_BY_POLICY }

/**
 * Executes one streamed tool call: mode gating (a tool disabled in the current
 * mode is refused before permission or execution), unknown-tool handling, the
 * path-aware permission decision, execution and the tool-call updates emitted
 * to the client. All outcomes (failure, denial, result) are appended to the
 * history so the model sees them on the next iteration.
 */
@OptIn(UnstableApi::class)
internal class ToolCallExecutor(
    private val toolRegistry: ToolRegistry,
    private val state: SessionState,
    /**
     * The session's path-access tiers (`permissions.*` plus the prepared
     * scratch directory): read-only path tools are prompt-free under the
     * readable tier, mutating ones under the writable tier, and paths in
     * neither follow `permissions.unlistedPaths`.
     */
    private val permissionPolicy: PermissionPolicy = PermissionPolicy(),
    /** The Air declaration parsed from `initialize`; null for any other client, which gets no Air metadata. */
    private val airClient: AirClient? = null,
) {

    /**
     * The last *executed* call as raw wire data (tool name + the argument JSON
     * string exactly as streamed) together with its model-visible outcome
     * (error flag + result text; the client-side diff is deliberately excluded)
     * and the streak of consecutive executions that produced that exact call
     * with that exact outcome. Turn-scoped: cleared by [onTurnStart] at every
     * prompt start, so repeating an identical call in a later turn is always
     * allowed. Denial paths (disabled/unknown tool, permission denied, the
     * repeat refusal itself) never set it - a denied call made no observable
     * change a repeat could be blind to.
     *
     * Intermediate degenerate-loop guard for issue #39: a single identical
     * repeat still executes (a retry can legitimately reveal a new result -
     * flaky command, changed state), but once the identical call has produced
     * the identical outcome twice in a row, the next identical call is refused
     * with an error that names the repetition instead of running for a third
     * copy of the same output. Deliberately conservative: the raw string is
     * compared verbatim, so a formatting variant of the same parsed arguments
     * (spacing, key order) is NOT refused - and the alternating two-variant
     * cycle from the #39 session stays unguarded (the full per-signature fix
     * tracks that issue).
     */
    private var lastExecution: RepeatExecution? = null

    /**
     * Discards the repeat guard's turn state. Called once per prompt turn
     * before the loop, so state cannot leak between turns: the guard only
     * ever compares calls within the turn it was armed for, whatever the
     * previous turn did (including a cancelled one) is discarded here.
     */
    fun onTurnStart() {
        lastExecution = null
    }

    /**
     * Runs one tool call against the given mode and [toolContext] (whose
     * client drives the permission prompts). Turn-scoped: the repeat guard
     * compares each call against the previously *executed* call of this turn
     * (see [lastExecution]); no other per-call state is held on the
     * instance, so the same executor can serve any session thread.
     */
    suspend fun execute(
        mode: SessionModeId,
        toolContext: ToolContext,
        emitter: FlowCollector<Event>,
        call: StreamToolCall,
    ) {
        val toolCallId = ToolCallId(call.id)

        toolRegistry.disabledInMode(call.name, mode)?.let { disabled ->
            val msg = disabledToolMessage(disabled, mode)
            emitDenied(
                emitter = emitter,
                toolCallId = toolCallId,
                title = "Disabled in current mode",
                message = msg,
            )
            return
        }

        val tool = toolRegistry.get(call.name)
        if (tool == null) {
            val msg = "Error: unknown tool \"${call.name}\""
            emitDenied(
                emitter = emitter,
                toolCallId = toolCallId,
                title = "Unknown tool",
                message = msg,
            )
            return
        }

        val arguments = parseArguments(call.arguments)

        val signature = RepeatSignature(call.name, call.arguments)
        val last = lastExecution
        if (last != null && last.signature == signature && last.identicalResultStreak >= 2) {
            emitDenied(
                emitter = emitter,
                toolCallId = toolCallId,
                title = "Repeated tool call",
                message = repeatedCallMessage(call.name, call.arguments),
            )
            return
        }

        val title = tool.title(arguments) ?: tool.name
        // A command tool call on a client that declared a terminal channel opens its terminal
        // with the announcement; any other call keeps the plain announcement.
        val channel = parseTerminalChannel(toolContext.clientCapabilities._meta)
        val commandTerminal = tool.isCommandTool && channel != TerminalChannel.NONE
        emitter.emit(
            Event.SessionUpdateEvent(
                SessionUpdate.ToolCall(
                    toolCallId = toolCallId,
                    title = title,
                    kind = tool.kind,
                    status = ToolCallStatus.IN_PROGRESS,
                    content = if (commandTerminal) listOf(ToolCallContent.Terminal(toolCallId.value)) else emptyList(),
                    locations = toolLocations(tool, arguments),
                    rawInput = arguments,
                    _meta = if (commandTerminal) {
                        terminalInfoMeta(toolCallId, toolContext.cwd)
                    } else {
                        airMcpToolCallMeta(airClient, tool.mcpIdentity)
                    },
                )
            )
        )

        val permission = resolvePermission(tool, toolCallId, arguments, title, toolContext)
        if (permission != PermissionOutcome.ALLOWED) {
            val msg = if (permission == PermissionOutcome.REFUSED_BY_POLICY) {
                unlistedPathRefusal(tool, arguments)
            } else {
                "Permission denied for tool ${tool.name}"
            }
            emitDenied(
                emitter = emitter,
                toolCallId = toolCallId,
                title = title,
                message = msg,
                rawOutput = plainResultRawOutput(msg),
            )
            return
        }

        val sink = if (commandTerminal) {
            CommandOutputSink { chunk -> emitTerminalChunk(emitter, toolCallId, channel, chunk) }
        } else {
            null
        }
        val callContext = sink?.let { toolContext.withCommandOutput(it) } ?: toolContext
        val result = executeSafely("Tool ${tool.name} failed") {
            tool.execute(arguments, callContext)
        }

        // A started command terminal closes with the exit code and does not repeat its streamed
        // output; every other call reports the result in content (and rawOutput).
        val closedSink = sink?.takeIf { it.started }
        emitter.emit(
            Event.SessionUpdateEvent(
                SessionUpdate.ToolCallUpdate(
                    toolCallId = toolCallId,
                    title = title,
                    status = if (result.isError) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                    content = if (closedSink == null) toolCallContent(result) else null,
                    rawOutput = if (closedSink == null) plainResultRawOutput(result.text) else null,
                    _meta = closedSink?.let { terminalExitMeta(toolCallId, it.exitCode) },
                )
            )
        )
        state.appendToolResult(call.id, result.text, result.isError, result.media)
        state.persist()
        val outcome = RepeatOutcome(result.isError, result.text, mediaDigest(result.media))
        lastExecution = if (last != null && last.signature == signature && last.outcome == outcome) {
            last.copy(identicalResultStreak = last.identicalResultStreak + 1)
        } else {
            RepeatExecution(signature, outcome, identicalResultStreak = 1)
        }
    }

    /** One live output chunk of a command call, in the key the client declared. */
    private suspend fun emitTerminalChunk(
        emitter: FlowCollector<Event>,
        toolCallId: ToolCallId,
        channel: TerminalChannel,
        chunk: String,
    ) {
        emitter.emit(
            Event.SessionUpdateEvent(
                SessionUpdate.ToolCallUpdate(
                    toolCallId = toolCallId,
                    _meta = terminalOutputMeta(channel, toolCallId, chunk),
                )
            )
        )
    }

    private suspend fun emitDenied(
        emitter: FlowCollector<Event>,
        toolCallId: ToolCallId,
        title: String,
        message: String,
        rawOutput: JsonPrimitive? = null,
    ) {
        emitter.emit(
            Event.SessionUpdateEvent(
                SessionUpdate.ToolCallUpdate(
                    toolCallId = toolCallId,
                    title = title,
                    kind = ToolKind.OTHER,
                    status = ToolCallStatus.FAILED,
                    content = listOf(ToolCallContent.Content(ContentBlock.Text(message))),
                    rawOutput = rawOutput,
                )
            )
        )
        state.appendToolResult(toolCallId.value, message, isError = true)
        state.persist()
    }

    private suspend fun resolvePermission(
        tool: AgentTool,
        toolCallId: ToolCallId,
        arguments: JsonObject,
        title: String,
        toolContext: ToolContext,
    ): PermissionOutcome {
        when (permissionDecision(toolContext.cwd, tool, arguments, permissionPolicy)) {
            PermissionDecision.ALLOW -> return PermissionOutcome.ALLOWED
            PermissionDecision.DENY -> return PermissionOutcome.REFUSED_BY_POLICY
            PermissionDecision.PROMPT -> Unit
        }
        val client = toolContext.client ?: return PermissionOutcome.ALLOWED
        state.permissionDecisionFor(tool.name)?.let { granted ->
            return if (granted) PermissionOutcome.ALLOWED else PermissionOutcome.DENIED
        }
        val options = PERMISSION_OPTIONS.map { option -> option.toPermissionOption() }
        val update = SessionUpdate.ToolCallUpdate(
            toolCallId = toolCallId,
            title = title,
            kind = tool.kind,
            status = ToolCallStatus.IN_PROGRESS,
            locations = toolLocations(tool, arguments),
            rawInput = arguments,
        )
        val permissionMeta = airPermissionMeta(
            airClient = airClient,
            title = title,
            pathPrompt = tool.targetPaths(arguments).isNotEmpty(),
            mcpApproval = tool.mcpIdentity != null,
        )
        return try {
            val response = client.requestPermissions(toolCall = update, permissions = options, _meta = permissionMeta)
            when (val outcome = response.outcome) {
                is RequestPermissionOutcome.Selected -> {
                    val chosen = PERMISSION_OPTIONS.firstOrNull { it.id == outcome.optionId.value }
                    if (chosen == null) {
                        // A client must echo one of the offered ids; anything else is a
                        // protocol violation and must not be guessed into an allow.
                        logger.warn {
                            "permission request for tool \"${tool.name}\" answered with unknown option " +
                                    "\"${outcome.optionId.value}\"; treating it as a denial"
                        }
                    }
                    when (chosen?.kind) {
                        PermissionOptionKind.ALLOW_ALWAYS -> state.grantAlways(tool.name)
                        PermissionOptionKind.REJECT_ALWAYS -> state.rejectAlways(tool.name)
                        else -> Unit
                    }
                    if (chosen?.allows == true) PermissionOutcome.ALLOWED else PermissionOutcome.DENIED
                }

                is RequestPermissionOutcome.Cancelled -> PermissionOutcome.DENIED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Fail-closed (a broken permission channel must not allow the tool),
            // but never silently: the user and the model both see only a plain
            // "Permission denied", so the real cause is visible on stderr only.
            logger.warn(e) {
                "permission request for tool \"${tool.name}\" failed; treating it as a denial"
            }
            PermissionOutcome.DENIED
        }
    }

    private fun disabledToolMessage(tool: AgentTool, mode: SessionModeId): String {
        val modes = tool.modes.joinToString(", ") { it.value }
        return "Error: tool \"${tool.name}\" is disabled in ${mode.value} mode (it is only available in: $modes) " +
                "and was not executed. It may have been available earlier in this conversation while a different mode " +
                "was active, but it is not available now. Do not attempt it again; ask the user to switch to one " +
                "of those modes to apply this action."
    }

    private fun toolCallContent(result: ToolResult): List<ToolCallContent> = buildList {
        add(ToolCallContent.Content(ContentBlock.Text(result.text)))
        mediaDisplayBlocks(result.media).forEach { add(ToolCallContent.Content(it)) }
        result.diffs.forEach { add(ToolCallContent.Diff(it.path, it.newText, it.oldText)) }
    }

    /**
     * The plain result as `rawOutput` beside the `content` block; omitted for a
     * JetBrains Air client, whose contract keeps one carrier per result
     * (`content` only).
     */
    private fun plainResultRawOutput(text: String): JsonPrimitive? =
        if (airClient == null) JsonPrimitive(text) else null

    /**
     * The model-facing refusal text: states the fact, identifies the repeated
     * call verbatim (raw arguments, exactly as the model emitted them) and
     * redirects to real progress. The verbatim arguments are the payload the
     * model itself wrote, so no formatting is lost on the way back.
     */
    private fun repeatedCallMessage(toolName: String, rawArguments: String): String =
        "Error: repeated tool call - \"$toolName\" with arguments $rawArguments has already been executed twice " +
                "in this turn and produced the same result both times; that result is already in the conversation. " +
                "A third identical call cannot yield new information. Do not repeat this call; instead " +
                "use different arguments (e.g. read a different range) or proceed with the task."

    /**
     * The repeat guard's state: the last executed call's [signature], its
     * model-visible [outcome] and the number of consecutive executions that
     * produced exactly this call with exactly this outcome. A streak of 2
     * means the call already ran twice with identical results, so the next
     * identical call is refused.
     */
    private data class RepeatExecution(
        val signature: RepeatSignature,
        val outcome: RepeatOutcome,
        val identicalResultStreak: Int,
    )

    /**
     * The model-visible result the repeat guard compares: the error flag, the
     * result text and a digest over the delivered media (media type plus a
     * SHA-256 of the base64 data per item) - two screenshots with the same text
     * but different pixels are not "identical". The client-facing diff is
     * excluded - it varies with pre-existing file content even when the
     * model-visible result is identical.
     */
    private data class RepeatOutcome(
        val isError: Boolean,
        val text: String,
        val mediaDigest: List<String> = emptyList(),
    )

    /**
     * The repeat guard's comparison key: the tool name plus the raw argument
     * string exactly as streamed. A data class so a call matches only when
     * both parts are byte-identical.
     */
    private data class RepeatSignature(val toolName: String, val rawArguments: String)
}

/** The repeat guard's digest over the delivered media: media type plus SHA-256 of the data, in order. */
private fun mediaDigest(media: List<ToolMedia>): List<String> {
    if (media.isEmpty()) return emptyList()
    val digest = MessageDigest.getInstance("SHA-256")
    return media.map { item ->
        val hash = digest.digest(item.data.toByteArray()).joinToString("") { "%02x".format(it) }
        "${item.mimeType}:$hash"
    }
}

/**
 * Parses a tool-call argument JSON string into an object. Malformed or
 * non-object arguments degrade to `{"arguments": "<raw>"}` so a bad call still
 * produces a tool error instead of crashing the turn. `ToolCallExecutor`
 * parses exactly once per call and passes the object to title, permission and
 * execution alike, so the arguments a permission decision approved are
 * structurally the arguments the tool receives.
 */
internal fun parseArguments(arguments: String): JsonObject {
    return runCatching { ACPJson.parseToJsonElement(arguments) as? JsonObject }
        .getOrNull()
        ?: buildJsonObject { put("arguments", JsonPrimitive(arguments)) }
}

/**
 * File locations of a path-scoped tool call, driving the client's
 * "follow the agent" surface (tool_call creation, permission prompts and
 * load replay all carry them).
 */
internal fun toolLocations(tool: AgentTool, arguments: JsonObject): List<ToolCallLocation> =
    tool.targetPaths(arguments).map { ToolCallLocation(it) }
