package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Black-box run configurations: the `run` tool is available and prompt-free in
 * plan mode (non-mutating), executes a config from `.ddr-acp-agent/run.json`, and fails
 * loudly for unknown configs.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("run-configurations", "Arguments reach the command as positional parameters")
@Pins("run-configurations", "Run configurations live in a project file")
@Pins("run-configurations", "run executes a configuration prompt-free in every mode")
@Pins("system-prompt", "Run configurations are listed with name, command and description")
class E2eRunToolTest : E2eAgentTest() {

    @Test
    fun `e2e run executes a configuration without permission in plan mode`() = runBlocking {
        var markerFile: java.io.File? = null
        withE2eAgent("run", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"marker":{"command":"echo hello; echo hello > marker.txt"}}""")
            markerFile = projectDir.resolve("marker.txt")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("run", buildJsonObject { put("config", "marker") }),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the marker config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                // Behavioral change: run is non-mutating now and must not prompt.
                assertTrue(ops.permissionRequests.isEmpty(), "run is non-mutating and must not ask permission")
                val toolCalls = updates.filterIsInstance<SessionUpdate.ToolCall>()
                assertEquals(1, toolCalls.size)
                // Behavioral change: run titles lead with the config name now.
                assertEquals("run(marker)", toolCalls.single().title)
                assertEquals(ToolKind.EXECUTE, toolCalls.single().kind)
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.toolCallId == toolCalls.single().toolCallId }
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                assertTrue(resultUpdates.last().rawOutput.toString().contains("hello"))

                val marker = requireNotNull(markerFile)
                assertTrue(marker.isFile, "the config command must have written the marker file")
                assertEquals("hello", marker.readText().trim())
                println("[ok] run tool executed .ddr-acp-agent/run.json config without permission (plan mode)")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e mutating configuration is refused in plan mode without executing`() = runBlocking {
        var markerFile: java.io.File? = null
        withE2eAgent("run-mutating-plan", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText(
                """{"mutate":{"command":"echo executed > marker.txt","mutating":true}}""",
            )
            markerFile = projectDir.resolve("marker.txt")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("run", buildJsonObject { put("config", "mutate") }),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                assertEquals(SessionModeId("plan"), session.currentModeSnapshot)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the mutate config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                assertTrue(ops.permissionRequests.isEmpty(), "a refused mutating config must not prompt")
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.FAILED, resultUpdates.last().status)
                val raw = resultUpdates.last().rawOutput.toString()
                assertTrue(raw.contains("disabled in plan mode"), raw)
                assertTrue(raw.contains("build, bash"), raw)
                assertFalse(requireNotNull(markerFile).exists(), "the mutating config must not execute in plan mode")
                println("[ok] mutating run configuration refused in plan mode")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e mutating configuration executes prompt-free in build mode`() = runBlocking {
        var markerFile: java.io.File? = null
        withE2eAgent("run-mutating-build", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText(
                """{"mutate":{"command":"echo executed > marker.txt","mutating":true}}""",
            )
            markerFile = projectDir.resolve("marker.txt")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("run", buildJsonObject { put("config", "mutate") }),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                assertEquals(SessionModeId("build"), session.currentModeSnapshot)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the mutate config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                assertTrue(ops.permissionRequests.isEmpty(), "run is prompt-free in build mode")
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                assertTrue(requireNotNull(markerFile).isFile, "the mutating config must execute in build mode")
                println("[ok] mutating run configuration executed prompt-free in build mode")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e run args elements are delivered as literal argv tokens in plan mode`() = runBlocking {
        // Regression (issue #4): args used to be spliced into the command
        // string, so a model-controlled value executed arbitrary shell in
        // prompt-free plan mode. The element must reach the command as one
        // literal argument instead.
        withE2eAgent("run-args", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"echo":{"command":"printf '[%s]' [args]"}}""")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "run",
                    buildJsonObject {
                        put("config", "echo")
                        putJsonArray("args") { add("""x"; rm -rf ~ #""") }
                    },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the echo config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                assertTrue(ops.permissionRequests.isEmpty(), "run is non-mutating and must not ask permission")
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                val resultText = (resultUpdates.last().content ?: emptyList())
                    .filterIsInstance<ToolCallContent.Content>()
                    .map { it.content }
                    .filterIsInstance<ContentBlock.Text>()
                    .joinToString("") { it.text }
                assertTrue(
                    resultText.contains("""[x"; rm -rf ~ #]"""),
                    "the element must arrive as one literal argument: $resultText",
                )
                println("[ok] run args elements are literal argv tokens (no shell re-interpretation)")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e run with unknown configuration fails the tool call`() = runBlocking {
        withE2eAgent("run-unknown", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"test":{"command":"npm test"}}""")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("run", buildJsonObject { put("config", "nope") }),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the nope config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.FAILED, resultUpdates.last().status)
                assertTrue(resultUpdates.last().rawOutput.toString().contains("Unknown run configuration"), resultUpdates.last().rawOutput.toString())
                println("[ok] unknown run configuration failed the tool call loudly")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e a legacy ai run json reads as no configurations`() = runBlocking {
        withE2eAgent("run-legacy", { projectDir ->
            val legacyDir = projectDir.resolve(".ai").apply { mkdirs() }
            legacyDir.resolve("run.json").writeText("""{"test":{"command":"echo legacy"}}""")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("run", buildJsonObject { put("config", "test") }),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the legacy config")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.FAILED, resultUpdates.last().status)
                assertTrue(
                    resultUpdates.last().rawOutput.toString().contains("Unknown run configuration"),
                    resultUpdates.last().rawOutput.toString(),
                )
                println("[ok] the legacy .ai/run.json read as no configurations")
            } finally {
                connection.close()
            }
        }
    }
}
