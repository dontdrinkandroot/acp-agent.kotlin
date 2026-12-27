package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.pdfBytes
import net.dontdrinkandroot.acpagent.tools.pngBytes
import java.nio.file.Files
import java.util.*
import kotlin.test.*

/**
 * Black-box wire pins for the media tools: the multimodal `function_call_output.output`
 * array, the `input_file` + `file-parser/native` plugin pin, the raster fallback and the
 * capability refusals - and a reload replaying tool-result and prompt media.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("media-tools", "A tool result can carry media to the model")
@Pins("media-tools", "read_image reads a local image and refuses non-vision models")
@Pins("media-tools", "read_pdf delivers a PDF natively, by local rasterisation, or refuses")
@Pins("session-lifecycle", "Replay reproduces the conversation and its real outcomes")
class E2eMediaToolsTest : E2eAgentTest() {

    private fun toolCallUpdates(events: List<Event>): List<SessionUpdate.ToolCallUpdate> =
        events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.ToolCallUpdate>()

    private fun toolOutputItem(body: JsonObject): JsonObject =
        body["input"]!!.jsonArray.map { it.jsonObject }
            .last { it["type"]?.jsonPrimitive?.content == "function_call_output" }

    @Test
    fun `read_image delivers an input_image part and media replays on load`() = runBlocking {
        var sessionId: SessionId? = null
        withE2eAgent("media-image", { projectDir ->
            Files.write(projectDir.toPath().resolve("pixel.png"), pngBytes(40, 30))
            MockOpenAiServer(
                "unused",
                imageSupport = true,
                toolCalls = listOf(MockToolCall("read_image", pathArgs("pixel.png")), null),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, projectDir, TestClientOperations())
                sessionId = session.sessionId
                val promptImage = Base64.getEncoder().encodeToString(pngBytes(20, 10))
                val events = collectPrompt(
                    session,
                    listOf(ContentBlock.Text("Look at this"), ContentBlock.Image(promptImage, "image/png")),
                )
                assertEndTurn(events)

                val completion = toolCallUpdates(events).last()
                assertEquals(ToolCallStatus.COMPLETED, completion.status)
                val blocks = completion.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>().map { it.content }
                assertTrue(blocks.any { it is ContentBlock.Image }, "the completion update carries the image block")
                assertTrue(completion.rawOutput.toString().contains("Image "), "rawOutput stays the plain result text")

                val body = llmMock.parseChatBody(llmMock.requestBodies[1])
                val output = toolOutputItem(body)["output"]
                assertTrue(output is JsonArray, "the tool output is the multimodal array")
                val imagePart = output.map { it.jsonObject }
                    .single { it["type"]?.jsonPrimitive?.content == "input_image" }
                assertTrue(
                    imagePart["image_url"]!!.jsonPrimitive.content.startsWith("data:image/png;base64,"),
                    "the image part carries a data URI",
                )
                assertNull(llmMock.requestPlugins(1), "an image-only request carries no plugins member")
                println("[ok] read_image yields an input_image part and the client block")
            } finally {
                connection.close()
            }

            val requestsAfterPrompt = llmMock.requestCount.get()
            val second = connect()
            try {
                second.client.initialize(testClientInfo())
                val loadOps = TestClientOperations()
                second.client.loadSession(
                    assertNotNull(sessionId),
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    loadOps,
                )
                assertEquals(
                    requestsAfterPrompt,
                    llmMock.requestCount.get(),
                    "session/load must replay without calling the LLM",
                )
                val userChunks = loadOps.notifications.filterIsInstance<SessionUpdate.UserMessageChunk>()
                val texts = userChunks.mapNotNull { (it.content as? ContentBlock.Text)?.text }
                assertEquals(listOf("Look at this"), texts)
                val userImages = userChunks.mapNotNull { it.content as? ContentBlock.Image }
                assertEquals(1, userImages.size, "the prompt image replays as an image block")
                assertEquals(
                    1,
                    userChunks.map { it.messageId }.distinct().size,
                    "the prompt's text and image chunks share one message id",
                )
                val replayed = loadOps.notifications.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .last { update -> update.toolCallId.value == "call_read_image" }
                val replayedBlocks = replayed.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>().map { it.content }
                assertTrue(replayedBlocks.any { it is ContentBlock.Image }, "the tool image replays on load")
                println("[ok] session/load replays the prompt image and the tool-result image block")
            } finally {
                second.close()
            }
        }
    }

    @Test
    fun `read_pdf on a file model sends an input_file part and the native plugin`() = runBlocking {
        withE2eAgent("media-pdf-native", { projectDir ->
            Files.write(projectDir.toPath().resolve("doc.pdf"), pdfBytes(2))
            MockOpenAiServer(
                "unused",
                fileSupport = true,
                toolCalls = listOf(MockToolCall("read_pdf", pathArgs("doc.pdf")), null),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, projectDir, TestClientOperations())
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read doc.pdf")))
                assertEndTurn(events)

                val completion = toolCallUpdates(events).last()
                assertEquals(ToolCallStatus.COMPLETED, completion.status)
                val blocks = completion.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>().map { it.content }
                val link = blocks.filterIsInstance<ContentBlock.ResourceLink>().single()
                assertEquals("doc.pdf", link.name)
                assertEquals("application/pdf", link.mimeType)
                assertTrue(link.uri.startsWith("file:///"), link.uri)

                val body = llmMock.parseChatBody(llmMock.requestBodies[1])
                val output = toolOutputItem(body)["output"] as JsonArray
                val filePart = output.map { it.jsonObject }
                    .single { it["type"]?.jsonPrimitive?.content == "input_file" }
                assertEquals("${projectDir.absolutePath}/doc.pdf", filePart["filename"]?.jsonPrimitive?.content)
                assertTrue(
                    filePart["file_data"]!!.jsonPrimitive.content.startsWith("data:application/pdf;base64,"),
                    "the file part carries a data URI",
                )
                val plugins = assertNotNull(llmMock.requestPlugins(1), "the request pins the PDF engine")
                assertEquals(1, plugins.size, "exactly one plugin entry")
                val plugin = plugins.single().jsonObject
                assertEquals("file-parser", plugin["id"]?.jsonPrimitive?.content)
                assertEquals("native", plugin["pdf"]?.jsonObject?.get("engine")?.jsonPrimitive?.content)
                println("[ok] read_pdf native: input_file part plus the native file-parser plugin")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `read_pdf on an image-only model rasterises page images without the plugin`() = runBlocking {
        withE2eAgent("media-pdf-raster", { projectDir ->
            Files.write(projectDir.toPath().resolve("doc.pdf"), pdfBytes(2))
            MockOpenAiServer(
                "unused",
                imageSupport = true,
                toolCalls = listOf(MockToolCall("read_pdf", pathArgs("doc.pdf")), null),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, projectDir, TestClientOperations())
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read doc.pdf")))
                assertEndTurn(events)

                val completion = toolCallUpdates(events).last()
                assertEquals(ToolCallStatus.COMPLETED, completion.status)
                val imageBlocks = completion.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>().map { it.content }
                    .filterIsInstance<ContentBlock.Image>()
                assertEquals(2, imageBlocks.size, "two pages become two image blocks")

                val body = llmMock.parseChatBody(llmMock.requestBodies[1])
                val output = toolOutputItem(body)["output"] as JsonArray
                val imageParts = output.map { it.jsonObject }
                    .filter { it["type"]?.jsonPrimitive?.content == "input_image" }
                assertEquals(2, imageParts.size, "two pages become two input_image parts")
                assertTrue(output.none { it.jsonObject["type"]?.jsonPrimitive?.content == "input_file" })
                assertNull(llmMock.requestPlugins(1), "a rasterised request carries no plugins member")
                println("[ok] read_pdf raster fallback: page images, no input_file, no plugin")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `a text-only model gets the capability refusal and no media request`() = runBlocking {
        withE2eAgent("media-refusal", { projectDir ->
            Files.write(projectDir.toPath().resolve("pixel.png"), pngBytes(40, 30))
            MockOpenAiServer(
                "unused",
                toolCalls = listOf(MockToolCall("read_image", pathArgs("pixel.png")), null),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, projectDir, TestClientOperations())
                val events = collectPrompt(session, listOf(ContentBlock.Text("Look at pixel.png")))
                assertEndTurn(events)

                val completion = toolCallUpdates(events).last()
                assertEquals(ToolCallStatus.FAILED, completion.status)
                val text = (completion.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text).text
                assertTrue(text.contains("test-model"), text)
                assertTrue(text.contains("does not accept image input"), text)

                val body = llmMock.requestBodies[1]
                val output = toolOutputItem(llmMock.parseChatBody(body))["output"] ?: error("no output member")
                assertTrue(output.jsonPrimitive.isString, "a refused media result stays the plain string output")
                assertTrue(output.jsonPrimitive.content.contains("does not accept image input"))
                assertTrue(!body.contains("input_image"), "no image part reaches a text-only model")
                assertTrue(!body.contains("\"plugins\""), "no plugins member on a media-free request")
                println("[ok] text-only refusal: plain string output, no media part, no plugin")
            } finally {
                connection.close()
            }
        }
    }
}
