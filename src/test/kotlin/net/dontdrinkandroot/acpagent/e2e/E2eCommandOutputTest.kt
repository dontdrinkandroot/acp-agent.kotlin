package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import kotlin.test.*

/**
 * Black-box wire contract of the command terminal channel: a client that declared
 * `clientCapabilities._meta.terminal_output_delta: true` gets the terminal announcement, live
 * output chunks in the delta key and a closing `terminal_exit` with the exit code; a client
 * without the declaration keeps the plain wire (the existing e2e suite stays green unchanged).
 * The session record keeps the bounded result text and no streamed chunk.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("command-output-streaming", "A client declares the terminal channel")
@Pins("command-output-streaming", "A command call announces its terminal")
@Pins("command-output-streaming", "Output streams while the command runs")
@Pins("command-output-streaming", "The terminal closes with its exit code")
@Pins("command-output-streaming", "The terminal channel changes presentation only")
class E2eCommandOutputTest : E2eAgentTest() {

    private val streamedCommand = "printf 'first-line\\n'; sleep 0.2; printf 'last-line\\n'"

    private fun chunkUpdates(updates: List<SessionUpdate>, key: String): List<SessionUpdate.ToolCallUpdate> =
        updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
            .filter { update -> (update._meta as? JsonObject)?.containsKey(key) == true }

    @Test
    fun `e2e a bash call streams on the terminal channel and closes with the exit code`() = runBlocking {
        val llmMock = MockOpenAiServer(
            "unused",
            toolCalls = listOf(
                MockToolCall("bash", buildJsonObject { put("command", streamedCommand) }),
                null,
            ),
        )
        withE2eAgent("command-stream", llmMock) {
            val connection = connect()
            try {
                connection.client.initialize(terminalChannelClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("bash"))

                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the command")))
                assertEndTurn(events)
                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val announcement = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val terminalId = announcement.toolCallId.value
                assertEquals(listOf(ToolCallContent.Terminal(terminalId)), announcement.content)
                assertEquals(
                    buildJsonObject {
                        put("terminal_info", buildJsonObject {
                            put("terminal_id", terminalId)
                            put("cwd", projectDir.absolutePath)
                        })
                    },
                    announcement._meta,
                )

                val chunks = chunkUpdates(updates, "terminal_output_delta")
                assertTrue(chunks.isNotEmpty(), "expected at least one live output chunk before the closing update")
                val streamed = chunks.joinToString("") { chunk ->
                    (chunk._meta as JsonObject).getValue("terminal_output_delta").jsonObject
                        .getValue("data").jsonPrimitive.content
                }
                assertTrue(streamed.contains("first-line"), "streamed: $streamed")
                assertTrue(streamed.contains("last-line"), "streamed: $streamed")
                for (chunk in chunks) {
                    assertEquals(terminalId, (chunk._meta as JsonObject).getValue("terminal_output_delta").jsonObject
                        .getValue("terminal_id").jsonPrimitive.content)
                    assertNull(chunk.status, "a chunk is no status update")
                    assertNull(chunk.content, "a chunk carries no content")
                    assertNull(chunk.rawOutput, "a chunk carries no rawOutput")
                }
                assertTrue(
                    updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().none { it._meta.toString().contains("\"terminal_output\":") },
                    "the delta client never receives the plain output key",
                )

                val closing = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().last()
                assertEquals(ToolCallStatus.COMPLETED, closing.status)
                assertNull(closing.content, "the streamed output is not repeated in content")
                assertNull(closing.rawOutput, "the streamed output is not repeated in rawOutput")
                assertEquals(
                    buildJsonObject {
                        put("terminal_exit", buildJsonObject {
                            put("terminal_id", terminalId)
                            put("exit_code", 0)
                            put("signal", JsonNull)
                        })
                    },
                    closing._meta,
                )
                val updateIndexes = updates.withIndex().filter { it.value is SessionUpdate.ToolCallUpdate }
                val responseIndex = events.indexOfFirst { it is Event.PromptResponseEvent }
                assertTrue(
                    updateIndexes.first { it.value == closing }.index < responseIndex,
                    "the closing update must arrive before the prompt response",
                )

                val record = sessionsStoreDir.resolve("${session.sessionId.value}.json")
                val raw = Files.readString(record)
                assertTrue(raw.contains("first-line"), "the record holds the bounded result text")
                assertFalse(
                    raw.contains("\"terminal_"),
                    "the record stores no terminal metadata or streamed chunk structure",
                )
                println("[ok] bash streamed ${chunks.size} chunk(s) on terminal_output_delta and closed with exit_code 0")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e a client without a declaration gets no terminal metadata`() = runBlocking {
        val llmMock = MockOpenAiServer(
            "unused",
            toolCalls = listOf(
                MockToolCall("bash", buildJsonObject { put("command", "printf 'plain\\n'") }),
                null,
            ),
        )
        withE2eAgent("command-plain", llmMock) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("bash"))

                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the command")))
                assertEndTurn(events)
                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val announcement = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                assertTrue(announcement.content.isEmpty(), "no terminal content without a declaration")
                assertNull(announcement._meta, "no terminal_info without a declaration")
                val toolUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertEquals(1, toolUpdates.size, "no chunk updates on the plain wire")
                val completion = toolUpdates.single()
                assertNull(completion._meta, "no terminal metadata without a declaration")
                assertEquals(ToolCallStatus.COMPLETED, completion.status)
                assertTrue(
                    completion.content.orEmpty().filterIsInstance<ToolCallContent.Content>()
                        .any { (it.content as ContentBlock.Text).text.contains("plain") },
                    "the result text stays in content",
                )
                println("[ok] a plain client keeps the unchanged command tool wire")
            } finally {
                connection.close()
            }
        }
    }
}
