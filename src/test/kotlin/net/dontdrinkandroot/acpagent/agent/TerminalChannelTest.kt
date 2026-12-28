package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ToolCallId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals

@Pins("command-output-streaming", "A client declares the terminal channel")
class TerminalChannelTest {

    /** A client capability `_meta` as the client sent it, with the given raw key values. */
    private fun meta(vararg entries: Pair<String, Any?>): JsonObject = buildJsonObject {
        entries.forEach { (key, value) ->
            when (value) {
                is Boolean -> put(key, value)
                is Number -> put(key, value)
                is String -> put(key, value)
                null -> put(key, JsonNull)
                else -> error("unsupported value $value")
            }
        }
    }

    @Test
    fun `the delta key declares the delta channel`() {
        assertEquals(TerminalChannel.OUTPUT_DELTA, parseTerminalChannel(meta("terminal_output_delta" to true)))
    }

    @Test
    fun `the plain key declares the plain channel alone`() {
        assertEquals(TerminalChannel.OUTPUT, parseTerminalChannel(meta("terminal_output" to true)))
    }

    @Test
    fun `both keys select the delta form`() {
        assertEquals(
            TerminalChannel.OUTPUT_DELTA,
            parseTerminalChannel(meta("terminal_output" to true, "terminal_output_delta" to true)),
        )
    }

    @Test
    fun `neither key means no channel`() {
        assertEquals(TerminalChannel.NONE, parseTerminalChannel(null))
        assertEquals(TerminalChannel.NONE, parseTerminalChannel(meta()))
        assertEquals(TerminalChannel.NONE, parseTerminalChannel(meta("terminal_output" to false)))
    }

    @Test
    fun `a non-boolean value counts as absent`() {
        for (value in listOf<Any?>("true", 1, 0, null)) {
            assertEquals(
                TerminalChannel.NONE,
                parseTerminalChannel(meta("terminal_output_delta" to value, "terminal_output" to value)),
                "value $value must not declare a channel",
            )
        }
        assertEquals(
            TerminalChannel.OUTPUT,
            parseTerminalChannel(meta("terminal_output_delta" to "true", "terminal_output" to true)),
            "a malformed delta key falls through to the plain key",
        )
    }

    @Test
    fun `the meta builders name the terminal and the declared output key`() {
        val id = ToolCallId("call_1")
        assertEquals(
            buildJsonObject {
                put("terminal_info", buildJsonObject {
                    put("terminal_id", "call_1")
                    put("cwd", "/project")
                })
            },
            terminalInfoMeta(id, "/project"),
        )
        assertEquals(
            buildJsonObject {
                put("terminal_output_delta", buildJsonObject {
                    put("terminal_id", "call_1")
                    put("data", "line\n")
                })
            },
            terminalOutputMeta(TerminalChannel.OUTPUT_DELTA, id, "line\n"),
        )
        assertEquals(
            buildJsonObject {
                put("terminal_output", buildJsonObject {
                    put("terminal_id", "call_1")
                    put("data", "line\n")
                })
            },
            terminalOutputMeta(TerminalChannel.OUTPUT, id, "line\n"),
        )
        assertEquals(
            buildJsonObject {
                put("terminal_exit", buildJsonObject {
                    put("terminal_id", "call_1")
                    put("exit_code", 3)
                    put("signal", JsonNull)
                })
            },
            terminalExitMeta(id, 3),
        )
        assertEquals(
            buildJsonObject {
                put("terminal_exit", buildJsonObject {
                    put("terminal_id", "call_1")
                    put("exit_code", JsonNull)
                    put("signal", JsonNull)
                })
            },
            terminalExitMeta(id, null),
        )
    }
}
