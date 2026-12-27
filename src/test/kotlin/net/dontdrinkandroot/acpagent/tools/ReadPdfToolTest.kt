package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.agent.PermissionDecision
import net.dontdrinkandroot.acpagent.agent.PermissionPolicy
import net.dontdrinkandroot.acpagent.agent.permissionDecision
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.util.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("media-tools", "read_pdf delivers a PDF natively, by local rasterisation, or refuses")
@Pins("media-tools", "PDF page selection bounds the rasterised delivery")
@Pins("media-tools", "Oversized, encrypted or corrupt PDFs fail naming the path")
@Pins("media-tools", "The media tools share the file tools' path policy and are read-only")
class ReadPdfToolTest {

    private val tool = ReadPdfTool()

    private val fileModel = ModelCapabilities(image = false, file = true, modelId = "test/file-model")
    private val vision = ModelCapabilities(image = true, file = false, modelId = "test/vision-model")
    private val textOnly = ModelCapabilities(modelId = "test/text-model")

    private fun context(
        cwd: String,
        capabilities: ModelCapabilities,
        client: com.agentclientprotocol.common.ClientSessionOperations? = null,
    ) = testContext(
        cwd = cwd,
        modelCapabilities = { capabilities },
        client = client,
    )

    private fun read(path: String, pages: String? = null) = buildJsonObject {
        put("path", path)
        pages?.let { put("pages", it) }
    }

    @Test
    fun `schema pins the path and optional pages parameters`() {
        assertEquals(
            """{"type":"object","properties":{"path":{"type":"string","description":"PDF file path, absolute or relative to the working directory."},"pages":{"type":"string","description":"Pages to rasterise (1-based numbers and ranges such as 1-3,5; at most 5 per call, default the first 5). Applies to rasterised delivery only."}},"required":["path"]}""",
            llmWireJson.encodeToString(tool.parameters),
        )
    }

    @Test
    fun `tool is a read-only path tool offered in every mode`() {
        assertEquals("read_pdf", tool.name)
        assertEquals(com.agentclientprotocol.model.ToolKind.READ, tool.kind)
        assertFalse(tool.mutating)
        assertTrue(tool.modes.isEmpty())
        assertEquals("doc.pdf", tool.targetPath(read("doc.pdf")))
        assertEquals("read_pdf(path: doc.pdf)", tool.title(read("doc.pdf")))
    }

    @Test
    fun `a file-capable model gets the PDF natively as the whole file`() = runBlocking {
        val dir = tmpDir()
        val bytes = pdfBytes(3)
        Files.write(Path.of("$dir/doc.pdf"), bytes)
        val result = tool.execute(read("doc.pdf"), context(dir, fileModel))
        assertFalse(result.isError, result.text)
        val media = result.media.single() as ToolMedia.File
        assertEquals("$dir/doc.pdf", media.filename)
        assertEquals("application/pdf", media.mimeType)
        assertEquals(Base64.getEncoder().encodeToString(bytes), media.data)
        assertTrue(result.text.contains("3 page(s)"), result.text)
        assertTrue(result.text.contains("page selection applies to rasterised delivery only"), result.text)
    }

    @Test
    fun `the native path ignores a page selection`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(3))
        val result = tool.execute(read("doc.pdf", "1"), context(dir, fileModel))
        assertFalse(result.isError, result.text)
        assertTrue(result.media.single() is ToolMedia.File)
        assertTrue(result.text.contains("page selection applies to rasterised delivery only"), result.text)
    }

    @Test
    fun `an image-only model gets rasterised page images`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(3))
        val result = tool.execute(read("doc.pdf"), context(dir, vision))
        assertFalse(result.isError, result.text)
        assertEquals(3, result.media.size)
        assertTrue(result.media.all { it is ToolMedia.Image })
        assertTrue(result.text.contains("3 page(s)"), result.text)
    }

    @Test
    fun `a model with neither modality is refused`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(3))
        val result = tool.execute(read("doc.pdf"), context(dir, textOnly))
        assertTrue(result.isError)
        assertTrue(result.text.contains("test/text-model"), result.text)
        assertTrue(result.text.contains("neither file nor image input"), result.text)
        assertTrue(result.media.isEmpty())
    }

    @Test
    fun `a non-PDF is refused naming the path and the expected format`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), "plain text".toByteArray())
        val result = tool.execute(read("doc.pdf"), context(dir, fileModel))
        assertTrue(result.isError)
        assertTrue(result.text.contains("$dir/doc.pdf"), result.text)
        assertTrue(result.text.contains("%PDF-"), result.text)
    }

    @Test
    fun `an excluded path is refused without reading`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/.env.production.local"), pdfBytes(1))
        val result = tool.execute(read(".env.production.local"), context(dir, fileModel))
        assertTrue(result.isError)
        assertTrue(result.text.contains(".env.production.local"), result.text)
        assertTrue(result.media.isEmpty())
    }

    @Test
    fun `the default raster delivery is the first five pages with an omission hint`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(20))
        val result = tool.execute(read("doc.pdf"), context(dir, vision))
        assertFalse(result.isError, result.text)
        assertEquals(5, result.media.size)
        assertTrue(result.text.contains("20 page(s)"), result.text)
        assertTrue(result.text.contains("pages 6-20 omitted"), result.text)
    }

    @Test
    fun `an explicit selection delivers exactly those pages`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(20))
        val result = tool.execute(read("doc.pdf", "3-5,8"), context(dir, vision))
        assertFalse(result.isError, result.text)
        assertEquals(4, result.media.size)
        assertTrue(result.text.contains("page 3 of 20"), result.text)
        assertTrue(result.text.contains("page 8 of 20"), result.text)
    }

    @Test
    fun `a selection beyond the document or over the limit is refused`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(3))
        val beyond = tool.execute(read("doc.pdf", "9"), context(dir, vision))
        assertTrue(beyond.isError)
        assertTrue(beyond.text.contains("3 page(s)"), beyond.text)
        val withinLimit = tool.execute(read("doc.pdf", "1-3"), context(dir, vision))
        assertFalse(withinLimit.isError, withinLimit.text)
        Files.write(Path.of("$dir/doc6.pdf"), pdfBytes(6))
        val overLimit = tool.execute(read("doc6.pdf", "1-6"), context(dir, vision))
        assertTrue(overLimit.isError)
        assertTrue(overLimit.text.contains("at most 5"), overLimit.text)
    }

    @Test
    fun `a split page counts as one of the five pages`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/tall.pdf"), pdfBytes(1, 100f, 2000f))
        val result = tool.execute(read("tall.pdf"), context(dir, vision))
        assertFalse(result.isError, result.text)
        assertEquals(2, result.media.size, "the page yields its strips as image parts")
        assertFalse(result.text.contains("omitted"), result.text)
        assertTrue(result.text.contains("2 strips"), result.text)
    }

    @Test
    fun `an encrypted PDF is refused naming the path`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/locked.pdf"), encryptedPdfBytes())
        val result = tool.execute(read("locked.pdf"), context(dir, vision))
        assertTrue(result.isError)
        assertTrue(result.text.contains("$dir/locked.pdf"), result.text)
        assertTrue(result.text.contains("encrypted"), result.text)
    }

    @Test
    fun `a corrupt PDF is refused naming the path and cause`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/broken.pdf"), "%PDF-1.7 broken".toByteArray())
        val result = tool.execute(read("broken.pdf"), context(dir, vision))
        assertTrue(result.isError)
        assertTrue(result.text.contains("$dir/broken.pdf"), result.text)
        assertTrue(result.text.contains("cannot be parsed"), result.text)
    }

    @Test
    fun `a PDF over the native cap is refused naming the cap`() = runBlocking {
        val dir = tmpDir()
        sparsePdfFile("$dir/huge.pdf", PDF_NATIVE_CAP_BYTES + 1)
        val result = tool.execute(read("huge.pdf"), context(dir, fileModel))
        assertTrue(result.isError)
        assertTrue(result.text.contains("$dir/huge.pdf"), result.text)
        assertTrue(result.text.contains("10 MiB"), result.text)
    }

    @Test
    fun `a PDF over the raster source cap is refused naming the cap`() = runBlocking {
        val dir = tmpDir()
        sparsePdfFile("$dir/enormous.pdf", PDF_RASTER_SOURCE_CAP_BYTES + 1)
        val result = tool.execute(read("enormous.pdf"), context(dir, vision))
        assertTrue(result.isError)
        assertTrue(result.text.contains("$dir/enormous.pdf"), result.text)
        assertTrue(result.text.contains("50 MiB"), result.text)
    }

    @Test
    fun `a media read runs without permission under the readable tier`() {
        val dir = tmpDir()
        val readable = "$dir/shared"
        val policy = PermissionPolicy(readableDirectories = listOf(readable))
        assertEquals(PermissionDecision.ALLOW, permissionDecision(dir, tool, read("$readable/doc.pdf"), policy))
        assertEquals(PermissionDecision.PROMPT, permissionDecision(dir, tool, read("/elsewhere/doc.pdf"), policy))
    }

    @Test
    fun `the client filesystem proxy is never called`() = runBlocking {
        val dir = tmpDir()
        Files.write(Path.of("$dir/doc.pdf"), pdfBytes(1))
        val client = RecordingFsClient()
        val result = tool.execute(read("doc.pdf"), context(dir, fileModel, client = client))
        assertFalse(result.isError, result.text)
        assertTrue(client.readCalls.isEmpty(), "media reads stay local: ${client.readCalls}")
    }
}
