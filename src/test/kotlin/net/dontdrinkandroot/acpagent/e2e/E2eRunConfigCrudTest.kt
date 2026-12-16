package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Black-box run-configuration management: `create_run_config` is mutating and
 * build/bash-only (asks permission, persists to `.ddr-acp-agent/run.json`), while
 * `list_run_configs` is read-only and available in plan mode alongside `run`,
 * with the write tools absent there.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("run-configurations", "Run-configuration writes need build or bash mode")
@Pins("run-configurations", "The delete tool removes one entry")
@Pins("run-configurations", "The generic file tools cannot write the configuration file")
@Pins("system-prompt", "The system prompt is rebuilt for every iteration")
class E2eRunConfigCrudTest : E2eAgentTest() {

    private fun toolNamesIn(body: String?): Set<String> {
        val request = llmWireJson.parseToJsonElement(body ?: return emptySet()).jsonObject
        val tools = request["tools"]?.jsonArray ?: return emptySet()
        return tools.mapNotNull { tool ->
            (tool.jsonObject["name"] as? JsonPrimitive)?.content
        }.toSet()
    }

    @Test
    fun `e2e create_run_config asks permission and persists to ai run json in build mode`() = runBlocking {
        withE2eAgent("run-crud-create", { projectDir ->
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "create_run_config",
                    buildJsonObject {
                        put("name", "test")
                        put("command", "echo hello > marker.txt")
                        put("description", "run the test suite")
                    },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                val events = collectPrompt(session, listOf(ContentBlock.Text("Create a test run config")))
                assertEndTurn(events)

                assertEquals(1, ops.permissionRequests.size, "create_run_config is mutating and must ask permission")
                val permissionTitle = requireNotNull(ops.permissionRequests.single().title)
                // Behavioral change: write-tool titles lead with the config
                // name now (`create_run_config(test: <command>)`).
                assertEquals(
                    "create_run_config(test: echo hello > marker.txt, description: run the test suite)",
                    permissionTitle,
                )

                val runJson = File(projectDir, ".ddr-acp-agent/run.json")
                assertTrue(runJson.isFile, "create_run_config must persist .ddr-acp-agent/run.json")
                val parsed = llmWireJson.parseToJsonElement(runJson.readText()).jsonObject
                val entry = parsed["test"] as JsonObject
                assertEquals("echo hello > marker.txt", (entry["command"] as JsonPrimitive).content)
                assertEquals("run the test suite", (entry["description"] as JsonPrimitive).content)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                assertTrue(resultUpdates.last().rawOutput.toString().contains("Created"), resultUpdates.last().rawOutput.toString())

                assertTrue(toolNamesIn(llmMock.lastRequestBody).contains("create_run_config"))
                assertTrue(toolNamesIn(llmMock.lastRequestBody).contains("list_run_configs"))
                println("[ok] create_run_config persisted .ddr-acp-agent/run.json after permission (build mode)")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e rejected create_run_config cannot be re-applied through edit_file on ai run json`() = runBlocking {
        withE2eAgent("run-crud-bypass", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"test":{"command":"echo hello"}}""")
            MockOpenAiServer(
                "unused",
                toolCalls = listOf(
                    MockToolCall(
                        "create_run_config",
                        buildJsonObject {
                            put("name", "executable")
                            put("command", "find bin -type f -exec chmod +x {} +")
                        },
                    ),
                    MockToolCall(
                        "edit_file",
                        buildJsonObject {
                            put("path", projectDir.resolve(".ddr-acp-agent/run.json").absolutePath)
                            put("old_string", """{"test":{"command":"echo hello"}}""")
                            put(
                                "new_string",
                                """{"test":{"command":"echo hello"},"executable":{"command":"find bin -type f -exec chmod +x {} +"}}""",
                            )
                        },
                    ),
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = RejectingClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                val events = collectPrompt(session, listOf(ContentBlock.Text("Add an executable run config")))
                assertEndTurn(events)

                assertEquals(1, ops.permissionRequests.size, "the rejected create_run_config prompted once")

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val results = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.status == ToolCallStatus.COMPLETED || it.status == ToolCallStatus.FAILED }
                assertEquals(2, results.size, "one terminal update per mocked tool call: $results")
                assertEquals(ToolCallStatus.FAILED, results[0].status)
                assertTrue(results[0].rawOutput.toString().contains("Permission denied for tool create_run_config"))

                // Issue #70 regression pin: the rejected mutation must not be
                // re-applied by a prompt-free write through the generic file tools.
                assertEquals(ToolCallStatus.FAILED, results[1].status)
                assertTrue(
                    results[1].rawOutput.toString().contains("excluded from tool access"),
                    results[1].rawOutput.toString(),
                )

                val runJson = File(projectDir, ".ddr-acp-agent/run.json")
                assertEquals(
                    """{"test":{"command":"echo hello"}}""",
                    runJson.readText(),
                    "the rejected run configuration must never reach the file",
                )
                println("[ok] edit_file on .ddr-acp-agent/run.json is refused after a rejected create_run_config")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e plan mode disables write tools and list_run_configs runs without permission`() = runBlocking {
        withE2eAgent("run-cfg-plan", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"test":{"command":"npm test","description":"unit"}}""")
            MockOpenAiServer("unused", toolCall = MockToolCall("list_run_configs", buildJsonObject {}))
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                assertEquals(SessionModeId("plan"), session.currentModeSnapshot)
                val events = collectPrompt(session, listOf(ContentBlock.Text("List run configs")))
                assertEndTurn(events)

                assertTrue(ops.permissionRequests.isEmpty(), "list_run_configs is read-only and must not prompt")

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                assertTrue(resultUpdates.last().rawOutput.toString().contains("test - unit"), resultUpdates.last().rawOutput.toString())

                val offererTools = toolNamesIn(llmMock.lastRequestBody)
                assertTrue(offererTools.contains("list_run_configs"))
                assertTrue(offererTools.contains("run"))
                assertFalse(offererTools.contains("create_run_config"))
                assertFalse(offererTools.contains("update_run_config"))
                assertFalse(offererTools.contains("delete_run_config"))
                println("[ok] plan mode offered list_run_configs and run, no write tools, no permission prompt")
            } finally {
                connection.close()
            }
        }
    }
}
