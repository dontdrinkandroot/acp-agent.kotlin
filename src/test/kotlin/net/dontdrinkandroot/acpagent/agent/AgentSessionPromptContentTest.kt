package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.EmbeddedResourceResource
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart.*
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.pdfBytes
import net.dontdrinkandroot.acpagent.tools.pngBytes
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Pins("prompt-content", "An empty prompt is represented explicitly")
@Pins("prompt-content", "An unusable PDF blob degrades to a placeholder")
@Pins("prompt-content", "Embedded resources are inlined, binary and audio content degrade")
@Pins("prompt-content", "Image blocks are forwarded only to image-capable models")
@Pins("prompt-content", "Resource links render as markdown links")
@Pins("prompt-content", "Text content reaches the model unchanged")
class AgentSessionPromptContentTest {

    private val imageOnly = ModelCapabilities(image = true)

    private fun text(parts: List<ResponseContentPart>): String =
        parts.filterIsInstance<InputText>().joinToString("\n") { it.text }

    private fun pdfBlob(bytes: ByteArray, uri: String = "file:///docs/spec.pdf") =
        ContentBlock.Resource(
            EmbeddedResourceResource.BlobResourceContents(
                blob = Base64.getEncoder().encodeToString(bytes),
                uri = uri,
                mimeType = "application/pdf",
            )
        )

    @Test
    fun `text only content stays a single text part`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Text("hello"), ContentBlock.Text("world")),
            capabilities = ModelCapabilities(image = true),
        )
        assertEquals("hello\nworld", text(parts))
        assertEquals(1, parts.size)
    }

    @Test
    fun `image on image-capable model becomes a data uri part`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Text("look"), ContentBlock.Image("aGVsbG8=", "image/png")),
            capabilities = imageOnly,
        )
        assertEquals(2, parts.size)
        assertEquals("look", assertIs<InputText>(parts[0]).text)
        assertEquals("data:image/png;base64,aGVsbG8=", assertIs<InputImage>(parts[1]).imageUrl)
    }

    @Test
    fun `image degrades to a placeholder when the model does not support images`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Image("aGVsbG8=", "image/png")),
            capabilities = ModelCapabilities(),
        )
        val part = assertIs<InputText>(parts.single())
        assertTrue(part.text.contains("does not support image input"), part.text)
    }

    @Test
    fun `image without data degrades to a placeholder`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Image("", "image/png")),
            capabilities = imageOnly,
        )
        assertEquals("(image omitted: no data provided)", assertIs<InputText>(parts.single()).text)
    }

    @Test
    fun `image without mime type defaults to png`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Image("aGVsbG8=", "")),
            capabilities = imageOnly,
        )
        assertEquals("data:image/png;base64,aGVsbG8=", assertIs<InputImage>(parts.single()).imageUrl)
    }

    @Test
    fun `an oversized prompt image is normalised with a tile hint`() {
        val oversized = Base64.getEncoder().encodeToString(pngBytes(1000, 5000))
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Image(oversized, "image/png")),
            capabilities = imageOnly,
        )
        val hint = assertIs<InputText>(parts.first()).text
        assertTrue(hint.contains("1000x5000"), hint)
        assertTrue(hint.contains("tile"), hint)
        val images = parts.filterIsInstance<InputImage>()
        assertEquals(3, images.size, "a 1000x5000 image is tiled into three 1000x1667 parts")
        assertTrue(images.none { it.imageUrl == "data:image/png;base64,$oversized" }, "the original image is not sent")
    }

    @Test
    fun `unrecognised image data is forwarded unchanged`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Image("aGVsbG8=", "image/png")),
            capabilities = imageOnly,
        )
        assertEquals("data:image/png;base64,aGVsbG8=", assertIs<InputImage>(parts.single()).imageUrl)
    }

    @Test
    fun `text resource is inlined with its uri`() {
        val parts = contentBlocksToInputParts(
            listOf(
                ContentBlock.Resource(
                    EmbeddedResourceResource.TextResourceContents(
                        "inlined text",
                        "file:///x.txt"
                    )
                )
            ),
            capabilities = ModelCapabilities(),
        )
        assertEquals("Resource file:///x.txt:\ninlined text", text(parts))
    }

    @Test
    fun `blob resource degrades to a placeholder`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Resource(EmbeddedResourceResource.BlobResourceContents("AAAA", "file:///x.bin"))),
            capabilities = ModelCapabilities(),
        )
        assertEquals("(binary resource file:///x.bin omitted)", assertIs<InputText>(parts.single()).text)
    }

    @Test
    fun `a pdf blob to a file-capable model becomes an input_file part`() {
        val bytes = pdfBytes(3)
        val parts = contentBlocksToInputParts(
            listOf(pdfBlob(bytes)),
            capabilities = ModelCapabilities(file = true),
        )
        val part = assertIs<InputFile>(parts.single())
        assertEquals("/docs/spec.pdf", part.filename, "the file name carries the blob URI's path")
        assertEquals(
            "data:application/pdf;base64,${Base64.getEncoder().encodeToString(bytes)}",
            part.fileData,
        )
    }

    @Test
    fun `a pdf blob to an image-only model becomes rasterised page images`() {
        val parts = contentBlocksToInputParts(
            listOf(pdfBlob(pdfBytes(3))),
            capabilities = imageOnly,
        )
        val hint = assertIs<InputText>(parts.first()).text
        assertTrue(hint.contains("3 page(s)"), hint)
        val images = parts.filterIsInstance<InputImage>()
        assertEquals(3, images.size)
        assertTrue(images.all { it.imageUrl.startsWith("data:image/") })
    }

    @Test
    fun `a pdf blob over the page cap delivers the first five pages with an omission hint`() {
        val parts = contentBlocksToInputParts(
            listOf(pdfBlob(pdfBytes(20))),
            capabilities = imageOnly,
        )
        val hint = assertIs<InputText>(parts.first()).text
        assertTrue(hint.contains("20 page(s)"), hint)
        assertTrue(hint.contains("pages 6-20 omitted"), hint)
        assertEquals(5, parts.filterIsInstance<InputImage>().size)
    }

    @Test
    fun `a pdf blob to a text-only model degrades to a placeholder naming the uri`() {
        val parts = contentBlocksToInputParts(
            listOf(pdfBlob(pdfBytes(3))),
            capabilities = ModelCapabilities(),
        )
        assertEquals("(binary resource file:///docs/spec.pdf omitted)", assertIs<InputText>(parts.single()).text)
    }

    @Test
    fun `an undeliverable pdf blob degrades to a placeholder naming uri and cause`() {
        val corrupt = Base64.getEncoder().encodeToString("%PDF-1.7 not really a pdf".toByteArray())
        val parts = contentBlocksToInputParts(
            listOf(
                ContentBlock.Resource(
                    EmbeddedResourceResource.BlobResourceContents(
                        blob = corrupt,
                        uri = "file:///docs/broken.pdf",
                        mimeType = "application/pdf",
                    )
                )
            ),
            capabilities = ModelCapabilities(file = true),
        )
        val placeholder = assertIs<InputText>(parts.single()).text
        assertTrue(placeholder.contains("file:///docs/broken.pdf"), placeholder)
        assertTrue(placeholder.contains("cannot be parsed") || placeholder.contains("not a PDF"), placeholder)
    }

    @Test
    fun `resource link is rendered as markdown link`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.ResourceLink("the file", "file:///x.txt")),
            capabilities = ModelCapabilities(),
        )
        assertEquals("[the file](file:///x.txt)", text(parts))
    }

    @Test
    fun `audio degrades to a placeholder`() {
        val parts = contentBlocksToInputParts(
            listOf(ContentBlock.Audio("AAAA", "audio/wav")),
            capabilities = ModelCapabilities(),
        )
        assertEquals("(audio content is not supported)", assertIs<InputText>(parts.single()).text)
    }

    @Test
    fun `empty prompt becomes an empty message placeholder`() {
        val parts = contentBlocksToInputParts(emptyList(), capabilities = ModelCapabilities())
        assertEquals("(empty message)", text(parts))
    }
}
