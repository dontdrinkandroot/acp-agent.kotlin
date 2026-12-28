package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import kotlin.test.*

/**
 * Black-box wire contract of the JetBrains Air extensions: an Air-declaring client gets
 * the mode kind hints, the permission presentation record, the MCP tool marking and one
 * carrier per result; a plain client keeps the standard wire (the existing e2e suite stays
 * green unchanged). The load-replay marker arrives before the load response.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("air-extensions", "An Air client is recognised by its initialize declaration")
@Pins("air-extensions", "Session modes carry the Air kind hint")
@Pins("air-extensions", "Permission requests carry the Air presentation record")
@Pins("air-extensions", "MCP tool calls are marked for Air")
@Pins("air-extensions", "The load replay ends with an Air marker")
@Pins("air-extensions", "The writer guard is advertised to Air clients")
@Pins("tool-call-presentation", "The plain result travels as rawOutput")
class E2eAirClientTest : E2eAgentTest() {

    private fun kindMeta(kind: String): JsonObject = buildJsonObject {
        put("jetbrains", buildJsonObject {
            put("air", buildJsonObject {
                put("version", 1)
                put("kind", kind)
            })
        })
    }

    @Test
    fun `e2e an Air client gets mode kinds, the permission record and one carrier per result`() = runBlocking {
        val outsideFile = Files.createTempFile("acp-air-outside", ".txt").toFile()
        outsideFile.writeText("outside content")
        try {
            withE2eAgent(
                "air-basic",
                { projectDir ->
                    MockOpenAiServer(
                        projectDir.resolve("unused.txt").absolutePath,
                        toolCalls = listOf(
                            MockToolCall("read_file", readFileArgs(outsideFile.absolutePath)),
                            null,
                        ),
                    )
                },
            ) {
                val connection = connect()
                try {
                    val agentInfo = connection.client.initialize(airClientInfo())
                    assertEquals(
                        buildJsonObject {
                            put("jetbrains", buildJsonObject {
                                put("air", buildJsonObject {
                                    put("version", 1)
                                    put("capabilities", buildJsonArray { add(JsonPrimitive("sessionWriterGuard")) })
                                })
                            })
                        },
                        agentInfo._meta,
                        "the initialize response advertises the writer guard to an Air client",
                    )
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)

                    assertEquals(
                        mapOf(
                            "plan" to kindMeta("plan"),
                            "build" to kindMeta("standard"),
                            "bash" to kindMeta("standard"),
                        ),
                        session.availableModes.associate { it.id.value to it._meta },
                    )
                    val modeOption = session.configOptionsSnapshot
                        .filterIsInstance<SessionConfigOption.Select>()
                        .single { it.id.value == "mode" }
                    val modeChoices = (modeOption.options as SessionConfigSelectOptions.Flat).options
                    assertEquals(session.availableModes.map { it._meta }, modeChoices.map { it._meta })

                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the outside file")))
                    assertEndTurn(events)
                    val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                    val announcement = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                    assertEquals(
                        buildJsonObject {
                            put("jetbrains", buildJsonObject {
                                put("air", buildJsonObject {
                                    put("version", 1)
                                    put("permission", buildJsonObject {
                                        put("version", 1)
                                        put("title", announcement.title)
                                        put("description", "The path lies outside the session directory and the configured directories.")
                                    })
                                })
                            })
                        },
                        ops.permissionMetas.single(),
                    )
                    val completed = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                        .filter { it.toolCallId == announcement.toolCallId }
                        .last()
                    assertEquals(ToolCallStatus.COMPLETED, completed.status)
                    assertNull(completed.rawOutput, "content is the single carrier for an Air client")
                    val resultText = completed.content.orEmpty()
                        .filterIsInstance<ToolCallContent.Content>()
                        .map { it.content }
                        .filterIsInstance<ContentBlock.Text>()
                        .joinToString("\n") { it.text }
                    assertTrue(resultText.contains("outside content"), "the result travels in content: $resultText")
                } finally {
                    connection.close()
                }
            }
        } finally {
            outsideFile.delete()
        }
    }

    @Test
    fun `e2e an Air MCP tool call is marked and its approval is an MCP approval`() = runBlocking {
        withE2eAgent(
            "air-mcp",
            { MockOpenAiServer("unused", toolCall = MockToolCall("mcp_write", buildJsonObject { put("k", "v") })) },
        ) {
            val markerFile = projectDir.toPath().resolve("marker.txt")
            val mcpMock = MockMcpServer(markerFile)
            mcpMock.start()
            try {
                val connection = connect()
                try {
                    connection.client.initialize(airClientInfo())
                    val ops = TestClientOperations()
                    val session = connection.client.newSession(
                        SessionCreationParameters(
                            cwd = projectDir.absolutePath,
                            mcpServers = listOf(McpServer.Http(name = "mock", url = mcpMock.url, headers = emptyList())),
                        ),
                        ClientOperationsFactory { _, _ -> ops },
                    )
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Run the mcp write")))
                    assertEndTurn(events)
                    val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                    val announcement = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                    assertEquals(
                        buildJsonObject {
                            put("jetbrains", buildJsonObject {
                                put("air", buildJsonObject {
                                    put("version", 1)
                                    put("mcp", buildJsonObject {
                                        put("server", "mock")
                                        put("tool", "mcp_write")
                                    })
                                })
                            })
                            put("is_mcp_tool_call", true)
                        },
                        announcement._meta,
                    )
                    val permissionMeta = assertIs<JsonObject>(ops.permissionMetas.single())
                    assertEquals(JsonPrimitive(true), permissionMeta["is_mcp_tool_approval"])
                    assertEquals(
                        buildJsonObject {
                            put("version", 1)
                            put("title", "mcp_write")
                        },
                        permissionMeta.getValue("jetbrains").jsonObject
                            .getValue("air").jsonObject
                            .getValue("permission"),
                    )
                    val completed = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().last()
                    assertEquals(ToolCallStatus.COMPLETED, completed.status)
                    assertNull(completed.rawOutput, "content is the single carrier for an Air client")
                } finally {
                    connection.close()
                }
            } finally {
                mcpMock.stop()
            }
        }
    }

    @Test
    fun `e2e loadReplayEnd closes the Air replay before the load response`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("air-replay", llmMock) {
            val sessionId: SessionId
            val first = connect()
            try {
                first.client.initialize(airClientInfo("loadReplayEnd"))
                val session = newSession(first.client, projectDir, TestClientOperations())
                sessionId = session.sessionId
                assertEndTurn(collectPrompt(session, listOf(ContentBlock.Text("Say hello"))))
            } finally {
                first.close()
            }

            val air = connect()
            try {
                air.client.initialize(airClientInfo("loadReplayEnd"))
                air.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    TestClientOperations(),
                )
                val lines = air.wireLines.toList()
                val markerIndex = lines.indexOfLast { line ->
                    line.contains("\"sessionUpdate\"") && line.contains("\"loadReplayEnd\"")
                }
                assertTrue(markerIndex >= 0, "no loadReplayEnd marker on the wire")
                val marker = Json.parseToJsonElement(lines[markerIndex]).jsonObject
                    .getValue("params").jsonObject
                    .getValue("update").jsonObject
                assertEquals("session_info_update", marker.getValue("sessionUpdate").jsonPrimitive.content)
                assertFalse(marker.containsKey("title"), "the marker must not carry a title")
                assertFalse(marker.containsKey("updatedAt"), "the marker must not carry updatedAt")
                assertEquals(
                    buildJsonObject {
                        put("jetbrains", buildJsonObject {
                            put("air", buildJsonObject {
                                put("version", 1)
                                put("loadReplayEnd", true)
                            })
                        })
                    },
                    marker["_meta"],
                )
                val loadResponseIndex = lines.indexOfLast { line ->
                    line.contains("\"id\"") && line.contains("\"result\"") && line.contains("\"configOptions\"")
                }
                assertTrue(loadResponseIndex > markerIndex, "the marker must precede the load response")
                val replayIndexes = lines.withIndex()
                    .filter { (_, line) ->
                        line.contains("\"sessionUpdate\"") &&
                                line.contains(sessionId.value) &&
                                !line.contains("\"loadReplayEnd\"")
                    }
                    .map { it.index }
                assertTrue(replayIndexes.isNotEmpty(), "no replayed update found on the wire")
                assertTrue(replayIndexes.all { it < markerIndex }, "the marker must follow every replayed update")
            } finally {
                air.close()
            }

            val plain = connect()
            try {
                plain.client.initialize(testClientInfo())
                plain.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    TestClientOperations(),
                )
                assertTrue(
                    plain.wireLines.none { it.contains("loadReplayEnd") },
                    "a client without the declaration gets no marker",
                )
            } finally {
                plain.close()
            }
        }
    }
}
