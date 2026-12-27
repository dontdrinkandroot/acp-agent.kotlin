package net.dontdrinkandroot.acpagent.agent

import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The multimodal tool-result channel on the wire: `function_call_output.output` is a
 * plain string for a text-only result (byte-identical to the text-only contract) and an
 * array of `input_text` + `input_image`/`input_file` parts when media is present.
 */
@Pins("media-tools", "A tool result can carry media to the model")
class HistoryMediaTest {

    @Test
    fun `a text-only tool output stays the plain string`() {
        val item = HistoryItem.ToolOutput("call_1", "done")
        assertEquals(
            """{"type":"function_call_output","call_id":"call_1","output":"done"}""",
            item.toWire().toString(),
        )
    }

    @Test
    fun `a tool output with media becomes an array of input content parts`() {
        val item = HistoryItem.ToolOutput(
            callId = "call_1",
            output = "text",
            media = listOf(
                ToolMedia.Image(data = "AAAA", mimeType = "image/png"),
                ToolMedia.File(filename = "/tmp/doc.pdf", mimeType = "application/pdf", data = "BBBB"),
            ),
        )
        assertEquals(
            """{"type":"function_call_output","call_id":"call_1","output":[""" +
                    """{"type":"input_text","text":"text"},""" +
                    """{"type":"input_image","image_url":"data:image/png;base64,AAAA"},""" +
                    """{"type":"input_file","filename":"/tmp/doc.pdf","file_data":"data:application/pdf;base64,BBBB"}]}""",
            item.toWire().toString(),
        )
    }

    @Test
    fun `an array output re-types from the record and re-encodes byte-identically`() {
        val item = HistoryItem.ToolOutput(
            callId = "call_1",
            output = "text",
            media = listOf(
                ToolMedia.Image(data = "AAAA", mimeType = "image/png"),
                ToolMedia.File(filename = "/tmp/doc.pdf", mimeType = "application/pdf", data = "BBBB"),
            ),
        )
        val restored = historyItemFromWire(item.toWire())
        assertEquals(item, restored, "the typed array output is re-typed losslessly")
        assertEquals(item.toWire(), restored.toWire())
    }

    @Test
    fun `an array output with an unmodeled part stays captured and replays verbatim`() {
        val raw = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "call_1")
            put(
                "output",
                buildJsonArray {
                    add(buildJsonObject { put("type", "input_text"); put("text", "text") })
                    add(buildJsonObject { put("type", "input_audio"); put("data", "AAAA") })
                }
            )
        }
        val restored = historyItemFromWire(raw)
        assertIs<HistoryItem.Captured>(restored)
        assertEquals(raw, restored.toWire())
    }

    @Test
    fun `an array output with several text parts stays captured`() {
        val raw = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "call_1")
            put(
                "output",
                buildJsonArray {
                    add(buildJsonObject { put("type", "input_text"); put("text", "one") })
                    add(buildJsonObject { put("type", "input_text"); put("text", "two") })
                    add(buildJsonObject { put("type", "input_image"); put("image_url", "data:image/png;base64,AAAA") })
                }
            )
        }
        assertIs<HistoryItem.Captured>(historyItemFromWire(raw))
    }

    @Test
    fun `a prompt message with media stays captured and round-trips verbatim`() {
        val raw = buildJsonObject {
            put("type", "message")
            put("role", "user")
            put(
                "content",
                JsonArray(
                    listOf(
                        buildJsonObject { put("type", "input_text"); put("text", "look") },
                        buildJsonObject { put("type", "input_image"); put("image_url", "data:image/png;base64,AAAA") },
                    )
                )
            )
        }
        val restored = historyItemFromWire(raw)
        assertIs<HistoryItem.Captured>(restored, "the typed user message models text parts only")
        assertEquals(raw, restored.toWire())
    }

    @Test
    fun `an item with an unknown content part stays captured`() {
        val raw = buildJsonObject {
            put("type", "message")
            put("role", "user")
            put(
                "content",
                buildJsonArray {
                    add(buildJsonObject { put("type", "input_text"); put("text", "look") })
                    add(buildJsonObject { put("type", "input_future"); put("x", JsonPrimitive(1)) })
                }
            )
        }
        assertIs<HistoryItem.Captured>(historyItemFromWire(raw))
        assertTrue(raw.toString().contains("input_future"))
    }
}
