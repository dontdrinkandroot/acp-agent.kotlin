package net.dontdrinkandroot.acpagent.agent

import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.llm.*
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart.*
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The request projection degrades media parts for a model without the matching modality:
 * an `input_image` or `input_file` becomes an `input_text` placeholder (in user messages
 * and tool outputs alike), the item's text always stays, and a capable model gets the
 * media untouched.
 */
@Pins("media-tools", "Media in the model input degrades to a placeholder without the matching modality")
class MediaProjectionTest {

    private val imageOnly = ModelCapabilities(image = true)
    private val fileOnly = ModelCapabilities(file = true)

    private val imageToolOutput = HistoryItem.ToolOutput(
        callId = "call_1",
        output = "Image /x.png: 10x10",
        media = listOf(ToolMedia.Image("AAAA", "image/png")),
    )
    private val fileToolOutput = HistoryItem.ToolOutput(
        callId = "call_1",
        output = "PDF /x.pdf: 1 page(s)",
        media = listOf(ToolMedia.File("/x.pdf", "application/pdf", "BBBB")),
    )
    private val imagePrompt = HistoryItem.UserMessage(
        listOf(InputText("look"), InputImage("data:image/png;base64,AAAA"))
    )
    private val filePrompt = HistoryItem.UserMessage(
        listOf(InputText("read"), InputFile("/x.pdf", "data:application/pdf;base64,BBBB"))
    )

    @Test
    fun `a history image is omitted for a text-only model`() {
        val parts = imageToolOutput.toWire().degradeMediaFor(ModelCapabilities()).contentParts()
        assertEquals(listOf("input_text", "input_text"), parts.map { it.partType() })
        assertEquals("Image /x.png: 10x10", parts[0].stringMember("text"))
        assertEquals(
            "(image omitted: the selected model does not support image input)",
            parts[1].stringMember("text"),
        )
        assertFalse(parts.any { it.isInputImagePart() })
    }

    @Test
    fun `a history file is omitted for a model without file input`() {
        val parts = fileToolOutput.toWire().degradeMediaFor(imageOnly).contentParts()
        assertEquals(listOf("input_text", "input_text"), parts.map { it.partType() })
        assertEquals("PDF /x.pdf: 1 page(s)", parts[0].stringMember("text"))
        assertEquals(
            "(file omitted: the selected model does not support file input)",
            parts[1].stringMember("text"),
        )
        assertFalse(parts.any { it.isInputFilePart() })
    }

    @Test
    fun `a user message image degrades too`() {
        val parts = imagePrompt.toWire().degradeMediaFor(ModelCapabilities()).contentParts()
        assertEquals(listOf("input_text", "input_text"), parts.map { it.partType() })
        assertEquals("look", parts[0].stringMember("text"))
        assertTrue(parts[1].stringMember("text")!!.contains("image omitted"))
    }

    @Test
    fun `a user message file degrades too`() {
        val parts = filePrompt.toWire().degradeMediaFor(imageOnly).contentParts()
        assertEquals(listOf("input_text", "input_text"), parts.map { it.partType() })
        assertEquals("read", parts[0].stringMember("text"))
        assertTrue(parts[1].stringMember("text")!!.contains("file omitted"))
    }

    @Test
    fun `the items text survives the degradation in order`() {
        val parts = imageToolOutput.toWire().degradeMediaFor(ModelCapabilities()).contentParts()
        assertEquals(
            listOf("Image /x.png: 10x10", "(image omitted: the selected model does not support image input)"),
            parts.map { it.stringMember("text") },
        )
    }

    @Test
    fun `a supported model gets the media untouched`() {
        val imageWire = imageToolOutput.toWire()
        assertEquals(imageWire, imageWire.degradeMediaFor(imageOnly))
        val fileWire = fileToolOutput.toWire()
        assertEquals(fileWire, fileWire.degradeMediaFor(fileOnly))
        val prompt = imagePrompt.toWire()
        assertEquals(prompt, prompt.degradeMediaFor(imageOnly))
    }

    @Test
    fun `a model with image but no file keeps images and degrades files`() {
        val degraded: JsonObject = fileToolOutput.toWire().degradeMediaFor(imageOnly)
        assertTrue(degraded.contentParts().all { it.partType() == "input_text" })
    }
}
