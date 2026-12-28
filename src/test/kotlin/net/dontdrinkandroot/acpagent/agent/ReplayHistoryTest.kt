package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.models.ResponseContentPart.*
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.AgentTool
import net.dontdrinkandroot.acpagent.tools.McpToolIdentity
import net.dontdrinkandroot.acpagent.tools.ToolContext
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import net.dontdrinkandroot.acpagent.tools.ToolResult
import net.dontdrinkandroot.acpagent.tools.WriteFileTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins the `session/load` replay mapping ([buildReplayUpdates]): tool results
 * must replay the outcome they had live (denied/disabled/unknown/failed ->
 * FAILED, successes -> COMPLETED) instead of the historical blanket COMPLETED.
 */
@Pins("plan-tracking", "The plan is persisted and replayed")
@Pins("session-lifecycle", "Replay reproduces the conversation and its real outcomes")
@Pins("air-extensions", "MCP tool calls are marked for Air")
@Pins("air-extensions", "The load replay ends with an Air marker")
@Pins("command-output-streaming", "The terminal channel changes presentation only")
class ReplayHistoryTest {

    private fun toolCallHistory(toolName: String) = listOf(
        userMessage("Do it"),
        functionCall("call_1", toolName, "{\"path\":\"a.txt\"}"),
        toolOutput("call_1", "result text"),
    )

    private fun updates(
        history: List<HistoryItem>,
        toolOutcomes: Map<String, String> = emptyMap(),
        plan: List<PlanEntry> = emptyList(),
        registry: ToolRegistry = ToolRegistry(),
        airClient: AirClient? = null,
    ): List<SessionUpdate> = buildReplayUpdates(history, plan, toolOutcomes, registry, airClient)

    private class McpReplayTool(override val name: String = "mcp_read") : AgentTool {
        override val description = "mcp tool"
        override val parameters: JsonObject = buildJsonObject { }
        override val kind: ToolKind = ToolKind.OTHER
        override val mutating: Boolean = true
        override val mcpIdentity = McpToolIdentity("notes", "read_notes")
        override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult = ToolResult("")
    }

    @Test
    fun `an Air MCP tool call replays with the MCP mark`() {
        val registry = ToolRegistry().apply { register(McpReplayTool()) }

        val updates = updates(
            toolCallHistory("mcp_read"),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
            registry = registry,
            airClient = AirClient(emptySet()),
        )

        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("mcp", buildJsonObject {
                            put("server", "notes")
                            put("tool", "read_notes")
                        })
                    })
                })
                put("is_mcp_tool_call", true)
            },
            updates.filterIsInstance<SessionUpdate.ToolCall>().single()._meta,
        )
    }

    @Test
    fun `a replayed MCP tool call carries no mark without the Air declaration`() {
        val registry = ToolRegistry().apply { register(McpReplayTool()) }

        val updates = updates(toolCallHistory("mcp_read"), registry = registry)

        assertNull(updates.filterIsInstance<SessionUpdate.ToolCall>().single()._meta)
    }

    @Test
    fun `an Air client that declared loadReplayEnd gets the end marker without a title`() {
        val marker = assertNotNull(airLoadReplayEndUpdate(AirClient(setOf("loadReplayEnd"))))

        assertNull(marker.title, "a non-null title would overwrite the client's value")
        assertNull(marker.updatedAt)
        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("loadReplayEnd", true)
                    })
                })
            },
            marker._meta,
        )
    }

    @Test
    fun `no loadReplayEnd marker without the declaration or without Air`() {
        assertNull(airLoadReplayEndUpdate(null))
        assertNull(airLoadReplayEndUpdate(AirClient(emptySet())))
        assertNull(airLoadReplayEndUpdate(AirClient(setOf("diffPatch"))))
    }

    @Test
    fun `a replayed command call renders its recorded result without terminal output`() {
        val updates = updates(
            toolCallHistory("bash"),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        val update = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single()
        assertNull(update._meta, "chunks are never replayed and a record stores no terminal id")
        assertEquals(
            listOf(ToolCallContent.Content(ContentBlock.Text("result text"))),
            update.content,
            "the replay renders the recorded result text in content, with no terminal content",
        )
    }

    @Test
    fun `persisted failed outcome replays as FAILED with the denial text`() {
        val updates = updates(
            toolCallHistory("bash"),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_FAILED),
        )

        val update = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single()
        assertEquals(ToolCallId("call_1"), update.toolCallId)
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertEquals(
            "result text",
            (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content
                as ContentBlock.Text).text,
        )
    }

    @Test
    fun `an item kept verbatim by the lossless parse replays like its typed counterpart`() {
        // Replay is driven by the item's meaning through the shared content-part
        // walker, so the prompt's text and its image both replay whichever variant
        // the lossless parse kept.
        val imagePrompt = historyItemFromWire(
            buildJsonObject {
                put("type", "message")
                put("role", "user")
                put(
                    "content",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "input_text"); put("text", "look at this") })
                        add(
                            buildJsonObject {
                                put("type", "input_image")
                                put("image_url", "data:image/png;base64,AAAA")
                            }
                        )
                    },
                )
            }
        )
        val multimodalResult = historyItemFromWire(
            buildJsonObject {
                put("type", "function_call_output")
                put("call_id", "call_1")
                put("output", buildJsonArray { add(buildJsonObject { put("type", "input_text"); put("text", "x") }) })
            }
        )

        val updates = updates(
            listOf(imagePrompt, functionCall("call_1", "bash", "{}"), multimodalResult),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        assertEquals(
            listOf("look at this"),
            updates.filterIsInstance<SessionUpdate.UserMessageChunk>()
                .mapNotNull { (it.content as? ContentBlock.Text)?.text },
        )
        assertEquals(
            listOf("AAAA"),
            updates.filterIsInstance<SessionUpdate.UserMessageChunk>()
                .mapNotNull { (it.content as? ContentBlock.Image)?.data },
            "the prompt image replays as an image block",
        )
        val result = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single()
        assertEquals(ToolCallId("call_1"), result.toolCallId, "the captured result still pairs and replays")
        assertEquals(ToolCallStatus.COMPLETED, result.status)
    }

    @Test
    fun `persisted completed outcome replays as COMPLETED`() {
        val updates = updates(
            toolCallHistory("write_file"),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        assertEquals(ToolCallStatus.COMPLETED, updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().status)
    }

    @Test
    fun `legacy record without outcomes replays COMPLETED fail-open`() {
        val updates = updates(toolCallHistory("write_file"))

        assertEquals(ToolCallStatus.COMPLETED, updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().status)
    }

    @Test
    fun `unknown outcome value falls back to COMPLETED`() {
        val updates = updates(
            toolCallHistory("write_file"),
            toolOutcomes = mapOf("call_1" to "bogus-value"),
        )

        assertEquals(ToolCallStatus.COMPLETED, updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().status)
    }

    @Test
    fun `assistant tool call intro carries fallback title for an unknown tool`() {
        val updates = updates(toolCallHistory("no_such_tool"))

        val intro = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
        assertEquals("no_such_tool", intro.title)
        assertEquals(ToolKind.OTHER, intro.kind)
        assertEquals(ToolCallStatus.PENDING, intro.status)
    }

    @Test
    fun `known tool intro carries title, kind and locations`() {
        val updates = updates(
            toolCallHistory("write_file"),
            registry = ToolRegistry().apply { register(WriteFileTool()) },
        )

        val intro = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
        assertTrue(intro.title.contains("write_file"), "expected an argument-bearing title, got ${intro.title}")
        assertEquals(ToolKind.EDIT, intro.kind)
        assertEquals(listOf(ToolCallLocation("a.txt")), intro.locations)
    }

    @Test
    fun `user and agent text replay as message chunks`() {
        val updates = updates(
            listOf(
                userMessage("hello"),
                assistantMessage("hi there"),
            ),
        )

        assertEquals(1, updates.filterIsInstance<SessionUpdate.UserMessageChunk>().size)
        assertEquals(1, updates.filterIsInstance<SessionUpdate.AgentMessageChunk>().size)
    }

    @Test
    fun `plan replays after the history`() {
        val plan = listOf(PlanEntry(content = "Investigate", priority = PlanEntryPriority.HIGH, status = PlanEntryStatus.PENDING))
        val updates = updates(
            listOf(userMessage("hello")),
            plan = plan,
        )

        assertEquals(plan, updates.filterIsInstance<SessionUpdate.PlanUpdate>().single().entries)
        assertTrue(updates.last() is SessionUpdate.PlanUpdate, "the plan update must come after the history")
    }

    @Test
    fun `every replayed chunk carries a message id`() {
        val updates = updates(
            listOf(
                userMessage("hello"),
                assistantMessage("reply"),
            ),
        )

        val chunks = updates.mapNotNull { chunk ->
            when (chunk) {
                is SessionUpdate.UserMessageChunk -> chunk.messageId
                is SessionUpdate.AgentMessageChunk -> chunk.messageId
                else -> null
            }
        }
        assertEquals(2, chunks.size, "both text chunks replay as message chunks carrying a messageId")
    }

    @Test
    fun `a media tool result replays with its image block`() {
        val output = HistoryItem.ToolOutput(
            callId = "call_1",
            output = "Image /x.png: 10x10",
            media = listOf(ToolMedia.Image("AAAA", "image/png")),
        )
        val updates = updates(
            listOf(functionCall("call_1", "read_image", "{}"), output),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        val content = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().content.orEmpty()
            .filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals("Image /x.png: 10x10", (content[0] as ContentBlock.Text).text)
        val image = content[1] as ContentBlock.Image
        assertEquals("AAAA", image.data)
        assertEquals("image/png", image.mimeType)
    }

    @Test
    fun `a natively delivered pdf result replays as a resource link`() {
        val output = HistoryItem.ToolOutput(
            callId = "call_1",
            output = "PDF /docs/spec.pdf: 1 page(s)",
            media = listOf(ToolMedia.File("/docs/spec.pdf", "application/pdf", "AAAA")),
        )
        val updates = updates(
            listOf(functionCall("call_1", "read_pdf", "{}"), output),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        val content = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().content.orEmpty()
            .filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals(2, content.size, "text plus the link, never the file bytes")
        val link = content[1] as ContentBlock.ResourceLink
        assertEquals("spec.pdf", link.name)
        assertEquals("file:///docs/spec.pdf", link.uri)
        assertEquals("application/pdf", link.mimeType)
    }

    @Test
    fun `a prompt image replays with its image block sharing one message id`() {
        val prompt = HistoryItem.UserMessage(
            listOf(InputText("look"), InputImage("data:image/png;base64,AAAA"))
        )
        val chunks = updates(listOf(prompt)).filterIsInstance<SessionUpdate.UserMessageChunk>()

        assertEquals(2, chunks.size, "text and image chunk")
        assertEquals("look", (chunks[0].content as ContentBlock.Text).text)
        assertEquals("AAAA", (chunks[1].content as ContentBlock.Image).data)
        assertEquals(1, chunks.map { it.messageId }.distinct().size, "one message id across the chunks")
    }

    @Test
    fun `a prompt pdf replays as a resource link`() {
        val prompt = HistoryItem.UserMessage(
            listOf(
                InputText("read"),
                InputFile("/docs/spec.pdf", "data:application/pdf;base64,AAAA"),
            )
        )
        val chunks = updates(listOf(prompt)).filterIsInstance<SessionUpdate.UserMessageChunk>()

        assertEquals(2, chunks.size)
        assertEquals("read", (chunks[0].content as ContentBlock.Text).text)
        val link = chunks[1].content as ContentBlock.ResourceLink
        assertEquals("spec.pdf", link.name)
        assertEquals("file:///docs/spec.pdf", link.uri)
        assertEquals("application/pdf", link.mimeType)
    }

    @Test
    fun `an image over the display budget is omitted with a count note`() {
        val threeMiB = "A".repeat(3 shl 20)
        val output = HistoryItem.ToolOutput(
            callId = "call_1",
            output = "two frames",
            media = listOf(
                ToolMedia.Image(threeMiB, "image/png"),
                ToolMedia.Image(threeMiB, "image/png"),
            ),
        )
        val updates = updates(
            listOf(functionCall("call_1", "read_image", "{}"), output),
            toolOutcomes = mapOf("call_1" to TOOL_OUTCOME_COMPLETED),
        )

        val content = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().single().content.orEmpty()
            .filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals(3, content.size, "text, the fitting image and the count note")
        assertTrue(content[1] is ContentBlock.Image)
        assertEquals(
            "1 further image(s) not shown: display budget exceeded",
            (content[2] as ContentBlock.Text).text,
        )
    }
}
