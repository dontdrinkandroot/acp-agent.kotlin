package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Black-box file-access exclusions (the fixed default rule set, including the
 * env-local secret rule that spares the dev/test overrides, issue #70):
 * direct-target tool calls on an excluded file fail loudly without reading it
 * (no client fs proxy round trip, no permission prompt), and listings/searches
 * hide excluded entries instead of surfacing their existence.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("configuration", "The project overlay is resolved from the session's project")
@Pins("file-tools", "Excluded files are unreachable through the file tools")
@Pins("file-tools", "Listing and searching bound their results and hide excluded files")
@Pins("system-prompt", "Excluded files are announced with their escape hatch")
class E2eExcludedFilesTest : E2eAgentTest() {

    @Test
    fun `e2e read_file on an excluded env local file fails without reading it`() = runBlocking {
        withE2eAgent("excluded-read", { projectDir ->
            projectDir.resolve(".env.local").writeText("SECRET_KEY=super-secret-value")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "read_file",
                    buildJsonObject { put("path", projectDir.resolve(".env.local").absolutePath); put("limit", 100) },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(
                    testClientInfo(
                        capabilities = ClientCapabilities(
                            fs = FileSystemCapability(
                                readTextFile = true,
                                writeTextFile = true
                            )
                        ),
                    )
                )
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the env file")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                assertEquals("read_file", toolCall.title)
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.toolCallId == toolCall.toolCallId }
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.FAILED, resultUpdates.last().status)
                val output = resultUpdates.last().rawOutput.toString()
                assertTrue(output.contains("excluded from tool access"), output)
                assertFalse(output.contains("super-secret-value"), "the refusal must not leak the content: $output")
                assertTrue(ops.permissionRequests.isEmpty(), "the refusal must not prompt permission")
                assertTrue(ops.fsReadCalls.isEmpty(), "the refusal must not round-trip through the client fs")
                println("[ok] read_file on .env.local failed without reading or prompting")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e read_file reads a dev env override`() = runBlocking {
        withE2eAgent("excluded-env-dev", { projectDir ->
            projectDir.resolve(".env.dev.local").writeText("DEV_ONLY=dev-value")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "read_file",
                    buildJsonObject {
                        put("path", projectDir.resolve(".env.dev.local").absolutePath)
                        put("limit", 100)
                    },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the dev env file")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val result = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .last { it.toolCallId == toolCall.toolCallId }
                assertEquals(ToolCallStatus.COMPLETED, result.status, "dev read failed: ${result.rawOutput}")
                assertTrue(result.rawOutput.toString().contains("dev-value"), result.rawOutput.toString())
                assertTrue(ops.permissionRequests.isEmpty(), "a cwd read must stay prompt-free")
                println("[ok] read_file read .env.dev.local")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e read_file refuses a prod env override`() = runBlocking {
        withE2eAgent("excluded-env-prod", { projectDir ->
            projectDir.resolve(".env.prod.local").writeText("PROD_SECRET=prod-value")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "read_file",
                    buildJsonObject {
                        put("path", projectDir.resolve(".env.prod.local").absolutePath)
                        put("limit", 100)
                    },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the prod env file")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val result = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .last { it.toolCallId == toolCall.toolCallId }
                assertEquals(ToolCallStatus.FAILED, result.status)
                val output = result.rawOutput.toString()
                assertTrue(output.contains("excluded from tool access"), output)
                assertFalse(output.contains("prod-value"), "the refusal must not leak the content: $output")
                assertTrue(ops.permissionRequests.isEmpty(), "the refusal must not prompt permission")
                assertTrue(ops.fsReadCalls.isEmpty(), "the refusal must not round-trip through the client fs")
                println("[ok] read_file refused .env.prod.local")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e a saved aiignore governs and the rule read bypasses the client proxy`() = runBlocking {
        // A rule file is a policy input, not a tool target: the saved file on
        // local disk decides even when the client offers an fs proxy (which may
        // see unsaved buffers), and the policy's own read costs no round trip.
        withE2eAgent("excluded-aiignore", { projectDir ->
            projectDir.resolve(".aiignore").writeText("secret.txt\n")
            projectDir.resolve("secret.txt").writeText("SECRET_KEY=super-secret-value")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "read_file",
                    buildJsonObject {
                        put("path", projectDir.resolve("secret.txt").absolutePath)
                        put("limit", 2000)
                    },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(
                    testClientInfo(
                        capabilities = ClientCapabilities(
                            fs = FileSystemCapability(readTextFile = true, writeTextFile = true),
                        ),
                    ),
                )
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the secret")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val result = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .last { it.toolCallId == toolCall.toolCallId }
                assertEquals(ToolCallStatus.FAILED, result.status)
                val output = result.rawOutput.toString()
                assertTrue(output.contains("exclusion rule 'secret.txt' from '.aiignore'"), output)
                assertFalse(output.contains("super-secret-value"), output)
                assertTrue(
                    ops.fsReadCalls.isEmpty(),
                    "the rule read must bypass the client fs proxy: ${ops.fsReadCalls}"
                )
                println("[ok] the saved .aiignore governed without a proxy round trip")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e list_dir hides excluded entries`() = runBlocking {
        withE2eAgent("excluded-list", { projectDir ->
            projectDir.resolve(".env.local").writeText("SECRET_KEY=super-secret-value")
            projectDir.resolve("readme.md").writeText("visible")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "list_dir",
                    buildJsonObject { put("path", projectDir.absolutePath) },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("List the project")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.toolCallId == toolCall.toolCallId }
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                val output = resultUpdates.last().rawOutput.toString()
                assertTrue(output.contains("readme.md"), output)
                assertFalse(output.contains(".env.local"), "the listing must hide the excluded entry: $output")
                assertFalse(output.contains("super-secret-value"), output)
                assertTrue(ops.permissionRequests.isEmpty(), "in-project list_dir must not ask permission")
                println("[ok] list_dir hid the .env.local entry")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e list_dir shows the run configuration file`() = runBlocking {
        // Flip of the "hidden" case: the policy files are readable, so only
        // writing them is refused - a refusal or a broken line stays quotable.
        withE2eAgent("excluded-run-json", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("run.json").writeText("""{"test":{"command":"echo hello"}}""")
            policyDir.resolve("notes.txt").writeText("visible")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "list_dir",
                    buildJsonObject { put("path", policyDir.absolutePath) },
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("List the policy directory")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.toolCallId == toolCall.toolCallId }
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                val output = resultUpdates.last().rawOutput.toString()
                assertTrue(output.contains("notes.txt"), output)
                assertTrue(output.contains("run.json"), "the listing must show the readable policy file: $output")
                println("[ok] list_dir showed the .ddr-acp-agent/run.json entry")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e write_file on an arbitrary policy directory entry is refused`() = runBlocking {
        withE2eAgent("excluded-policy-dir", { projectDir ->
            val policyDir = projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }
            policyDir.resolve("notes.txt").writeText("original")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall(
                    "write_file",
                    buildJsonObject {
                        put("path", policyDir.resolve("notes.txt").absolutePath)
                        put("content", "changed")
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
                val events = collectPrompt(session, listOf(ContentBlock.Text("Rewrite the note")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.toolCallId == toolCall.toolCallId }
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.FAILED, resultUpdates.last().status)
                val output = resultUpdates.last().rawOutput.toString()
                assertTrue(output.contains("excluded from tool access"), output)
                assertTrue(output.contains("exclusion rule '.ddr-acp-agent/'"), output)
                assertEquals("original", projectDir.resolve(".ddr-acp-agent/notes.txt").readText())
                assertTrue(ops.permissionRequests.isEmpty(), "the refusal must not prompt permission")
                println("[ok] write_file on an arbitrary .ddr-acp-agent/ entry was refused")
            } finally {
                connection.close()
            }
        }
    }
}
