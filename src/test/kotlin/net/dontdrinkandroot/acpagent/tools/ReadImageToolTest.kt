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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("media-tools", "read_image reads a local image and refuses non-vision models")
@Pins("media-tools", "The media tools share the file tools' path policy and are read-only")
class ReadImageToolTest {

    private val tool = ReadImageTool()

    private val vision = ModelCapabilities(image = true, file = false, modelId = "test/vision-model")
    private val textOnly = ModelCapabilities(modelId = "test/text-model")

    private fun context(
        cwd: String,
        capabilities: ModelCapabilities = vision,
        client: com.agentclientprotocol.common.ClientSessionOperations? = null,
        exclusions: FileAccessExclusions = testExclusions(cwd),
    ) = testContext(
        cwd = cwd,
        fileExclusions = exclusions,
        modelCapabilities = { capabilities },
        client = client,
    )

    private fun read(path: String) = buildJsonObject { put("path", path) }

    @Test
    fun `schema pins the single path parameter`() {
        assertEquals(
            """{"type":"object","properties":{"path":{"type":"string","description":"Image file path, absolute or relative to the working directory."}},"required":["path"]}""",
            llmWireJson.encodeToString(tool.parameters),
        )
    }

    @Test
    fun `tool is a read-only path tool offered in every mode`() {
        assertEquals("read_image", tool.name)
        assertEquals(com.agentclientprotocol.model.ToolKind.READ, tool.kind)
        assertFalse(tool.mutating)
        assertTrue(tool.modes.isEmpty(), "offered in every mode including plan")
        assertEquals("x.png", tool.targetPath(buildJsonObject { put("path", "x.png") }))
        assertEquals("read_image(path: x.png)", tool.title(read("x.png")))
    }

    @Test
    fun `an image reaches an image-capable model with a dimensions hint`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/pixel.png"), pngBytes(40, 30))
        val result = tool.execute(read("pixel.png"), context(dir))
        assertFalse(result.isError, result.text)
        val image = result.media.single() as ToolMedia.Image
        assertEquals("image/png", image.mimeType)
        assertTrue(result.text.contains("$dir/pixel.png"), result.text)
        assertTrue(result.text.contains("40x30"), result.text)
    }

    @Test
    fun `the default capability set refuses`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/pixel.png"), pngBytes(40, 30))
        val result = tool.execute(read("pixel.png"), testContext(dir))
        assertTrue(result.isError)
        assertTrue(result.text.contains("does not accept image input"), result.text)
        assertTrue(result.media.isEmpty())
    }

    @Test
    fun `a non-vision model is refused naming the model, without delivering media`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/pixel.png"), pngBytes(40, 30))
        val result = tool.execute(read("pixel.png"), context(dir, capabilities = textOnly))
        assertTrue(result.isError)
        assertTrue(result.text.contains("test/text-model"), result.text)
        assertTrue(result.text.contains("does not accept image input"), result.text)
        assertTrue(result.media.isEmpty(), "no media is delivered")
    }

    @Test
    fun `the format comes from the content not the extension`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/actually-png.txt"), pngBytes(10, 10))
        Files.write(java.nio.file.Path.of("$dir/actually-text.png"), "hello".toByteArray())
        val ok = tool.execute(read("actually-png.txt"), context(dir))
        assertFalse(ok.isError, ok.text)
        assertEquals("image/png", ok.media.single().mimeType)
        val refused = tool.execute(read("actually-text.png"), context(dir))
        assertTrue(refused.isError)
        assertTrue(refused.text.contains("PNG, JPEG, GIF or WebP"), refused.text)
    }

    @Test
    fun `a missing or non-regular file fails naming the path`() = runBlocking {
        val dir = tmpDir()
        Files.createDirectory(java.nio.file.Path.of("$dir/sub"))
        val missing = tool.execute(read("$dir/nope.png"), context(dir))
        assertTrue(missing.isError)
        assertTrue(missing.text.contains("$dir/nope.png"), missing.text)
        val directory = tool.execute(read("$dir/sub"), context(dir))
        assertTrue(directory.isError)
        assertTrue(directory.text.contains("$dir/sub"), directory.text)
        assertTrue(directory.text.contains("regular file"), directory.text)
    }

    @Test
    fun `an excluded path is refused without reading`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/.env.local"), pngBytes(10, 10))
        val result = tool.execute(read(".env.local"), context(dir))
        assertTrue(result.isError)
        assertTrue(result.text.contains(".env.local"), result.text)
        assertTrue(result.media.isEmpty())
    }

    @Test
    fun `a media read runs without permission under the readable tier`() {
        val dir = tmpDir()
        val readable = "$dir/shared"
        val policy = PermissionPolicy(readableDirectories = listOf(readable))
        assertEquals(
            PermissionDecision.ALLOW,
            permissionDecision(dir, tool, read("$readable/pixel.png"), policy),
        )
        assertEquals(
            PermissionDecision.ALLOW,
            permissionDecision(dir, tool, read("$dir/pixel.png"), policy),
        )
        assertEquals(
            PermissionDecision.PROMPT,
            permissionDecision(dir, tool, read("/elsewhere/pixel.png"), policy),
        )
    }

    @Test
    fun `the tool runs in plan mode without mutation`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/pixel.png"), pngBytes(10, 10))
        val result = tool.execute(read("pixel.png"), context(dir))
        assertFalse(result.isError, result.text)
        assertTrue(tool.modes.isEmpty(), "no mode list means offered in plan mode too")
    }

    @Test
    fun `the client filesystem proxy is never called`() = runBlocking {
        val dir = tmpDir()
        Files.write(java.nio.file.Path.of("$dir/pixel.png"), pngBytes(10, 10))
        val client = RecordingFsClient()
        val result = tool.execute(read("pixel.png"), context(dir, client = client))
        assertFalse(result.isError, result.text)
        assertTrue(client.readCalls.isEmpty(), "media reads stay local: ${client.readCalls}")
    }
}
