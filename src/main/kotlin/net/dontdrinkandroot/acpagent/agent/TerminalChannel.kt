package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ToolCallId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * How the client wants command output delivered over ACP (the JetBrains/Zed terminal channel).
 * The client declares it once in `initialize` via `clientCapabilities._meta`:
 * `terminal_output_delta: true` (JetBrains Air) or `terminal_output: true` (Zed convention);
 * both set selects the delta form. [NONE] means the command tools keep their plain wire shape.
 */
internal enum class TerminalChannel(val outputKey: String) {
    NONE(""),
    OUTPUT("terminal_output"),
    OUTPUT_DELTA("terminal_output_delta"),
}

/**
 * Parses the client's `initialize` capability `_meta` into the [TerminalChannel] choice. Only a
 * boolean `true` declares a key; a non-boolean or missing value counts as absent.
 */
internal fun parseTerminalChannel(meta: JsonElement?): TerminalChannel {
    val capabilities = meta as? JsonObject ?: return TerminalChannel.NONE
    if (capabilities.isTrue("terminal_output_delta")) return TerminalChannel.OUTPUT_DELTA
    if (capabilities.isTrue("terminal_output")) return TerminalChannel.OUTPUT
    return TerminalChannel.NONE
}

private fun JsonObject.isTrue(key: String): Boolean =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull || it.isString }?.booleanOrNull == true

/**
 * The `_meta` of a command tool-call announcement: `terminal_info` names the terminal (the tool
 * call id) and the session cwd. Only sent when the client declared a terminal channel.
 */
internal fun terminalInfoMeta(terminalId: ToolCallId, cwd: String): JsonObject = buildJsonObject {
    put("terminal_info", buildJsonObject {
        put("terminal_id", terminalId.value)
        put("cwd", cwd)
    })
}

/**
 * The `_meta` of one output chunk update, in the key the client declared ([TerminalChannel.outputKey]).
 */
internal fun terminalOutputMeta(channel: TerminalChannel, terminalId: ToolCallId, data: String): JsonObject =
    buildJsonObject {
        put(channel.outputKey, buildJsonObject {
            put("terminal_id", terminalId.value)
            put("data", data)
        })
    }

/**
 * The `_meta` closing a command call's terminal: the exit code (null when the command was killed
 * by the timeout) and `signal: null` (the agent always reports an exit code or a timeout).
 */
internal fun terminalExitMeta(terminalId: ToolCallId, exitCode: Int?): JsonObject = buildJsonObject {
    put("terminal_exit", buildJsonObject {
        put("terminal_id", terminalId.value)
        put("exit_code", exitCode?.let(::JsonPrimitive) ?: JsonNull)
        put("signal", JsonNull)
    })
}
