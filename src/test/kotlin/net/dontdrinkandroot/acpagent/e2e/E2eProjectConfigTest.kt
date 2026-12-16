package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import java.nio.file.Files
import kotlin.test.*

/**
 * The project permission overlay end to end (issues #85, #97): `<session cwd>/.ddr-acp-agent/config.json`
 * adds project directories on top of the selected base configuration. The overlay is resolved per
 * session from the session cwd, so it applies wherever the client launched the agent process - a
 * launch directory's overlay grants nothing to another project, and the launch directory is no
 * configuration input at all.
 *
 * The sandbox side of the same file (its directories becoming the mount list) is pinned at
 * the process level by `SandboxSupervisorTest`; here the agent's decision is the subject.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("configuration", "The project overlay is resolved from the session's project")
class E2eProjectConfigTest : E2eAgentTest() {

    private fun overlay(readable: File): String =
        """{"permissions": {"readableDirectories": ["${readable.absolutePath}"]}}"""

    private fun File.writeOverlay(json: String): File {
        resolve(".ddr-acp-agent").apply { mkdirs() }.resolve("config.json").writeText(json)
        return this
    }

    /** The single tool-call result of a turn, asserted to exist. */
    private fun toolCallResult(events: List<Event>, toolCallId: ToolCallId): SessionUpdate.ToolCallUpdate =
        events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
            .filterIsInstance<SessionUpdate.ToolCallUpdate>()
            .last { it.toolCallId == toolCallId }

    private fun toolCall(events: List<Event>): SessionUpdate.ToolCall =
        events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
            .filterIsInstance<SessionUpdate.ToolCall>()
            .single()

    @Test
    fun `a project overlay grants prompt-free access to its directories`() = runBlocking {
        val tier = Files.createTempDirectory("acp-e2e-overlay-tier").toFile()
        try {
            val target = tier.resolve("notes.txt").apply { writeText("overlay content") }
            withE2eAgent("project-overlay", { projectDir ->
                projectDir.writeOverlay(overlay(tier))
                MockOpenAiServer("unused", toolCall = MockToolCall("read_file", readFileArgs(target.absolutePath)))
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the overlay file")))
                    assertEndTurn(events)

                    val result = toolCallResult(events, toolCall(events).toolCallId)
                    assertEquals(ToolCallStatus.COMPLETED, result.status)
                    assertTrue(result.rawOutput.toString().contains("overlay content"), result.rawOutput.toString())
                    assertTrue(
                        ops.permissionRequests.isEmpty(),
                        "a directory named by the project overlay must be prompt-free",
                    )
                    assertTrue(
                        llmMock.requestBodies.first().contains(tier.absolutePath),
                        "the merged tier must reach the system prompt like a base entry",
                    )
                    println("[ok] the project overlay granted prompt-free access and surfaced the tier")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }

    @Test
    fun `without an overlay the same read still prompts`() = runBlocking {
        // The acceptance's "removing the file restores base behaviour": the same out-of-project
        // read that the overlay granted above asks the user when the file is absent.
        val tier = Files.createTempDirectory("acp-e2e-overlay-base").toFile()
        try {
            val target = tier.resolve("notes.txt").apply { writeText("base content") }
            withE2eAgent(
                "project-overlay-absent",
                MockOpenAiServer("unused", toolCall = MockToolCall("read_file", readFileArgs(target.absolutePath))),
            ) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the file")))
                    assertEndTurn(events)

                    assertEquals(
                        1,
                        ops.permissionRequests.size,
                        "without an overlay the out-of-project read must ask the user",
                    )
                    assertEquals(ToolCallStatus.COMPLETED, toolCallResult(events, toolCall(events).toolCallId).status)
                    println("[ok] without the overlay the read prompted")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }

    @Test
    fun `the overlay is refused to the writing file tools`() = runBlocking {
        // Issue #85: a grant file the model could rewrite is not a boundary - the generic file
        // tools refuse to write it, so a rejected grant cannot be re-applied in-project. It is
        // readable: reading a grant file bypasses no prompt.
        val tier = Files.createTempDirectory("acp-e2e-overlay-guarded").toFile()
        try {
            withE2eAgent("project-overlay-guarded", { projectDir ->
                projectDir.writeOverlay(overlay(tier))
                MockOpenAiServer(
                    "unused",
                    toolCall = MockToolCall(
                        "write_file",
                        buildJsonObject {
                            put("path", projectDir.resolve(".ddr-acp-agent/config.json").absolutePath)
                            put("content", """{"permissions": {"readableDirectories": ["/"]}}""")
                        },
                    ),
                )
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Rewrite the overlay")))
                    assertEndTurn(events)

                    val result = toolCallResult(events, toolCall(events).toolCallId)
                    assertEquals(ToolCallStatus.FAILED, result.status)
                    val output = result.rawOutput.toString()
                    assertTrue(output.contains("excluded from tool access"), output)
                    assertTrue(output.contains(".ddr-acp-agent/config.json"), output)
                    assertTrue(ops.permissionRequests.isEmpty(), "the refusal must not prompt permission")
                    println("[ok] write_file on the overlay failed without prompting")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }

    @Test
    fun `the overlay file is readable`() = runBlocking {
        val tier = Files.createTempDirectory("acp-e2e-overlay-readable").toFile()
        try {
            withE2eAgent("project-overlay-readable", { projectDir ->
                projectDir.writeOverlay(overlay(tier))
                MockOpenAiServer(
                    "unused",
                    toolCall = MockToolCall(
                        "read_file",
                        readFileArgs(projectDir.resolve(".ddr-acp-agent/config.json").absolutePath),
                    ),
                )
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the overlay")))
                    assertEndTurn(events)

                    val result = toolCallResult(events, toolCall(events).toolCallId)
                    assertEquals(ToolCallStatus.COMPLETED, result.status)
                    assertTrue(result.rawOutput.toString().contains(tier.absolutePath), result.rawOutput.toString())
                    println("[ok] read_file on the overlay returned its content")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }

    @Test
    fun `the session directory decides, not the launch directory`() = runBlocking {
        // Issue #97: a client (JetBrains among them) launches the agent outside the project, so
        // the session cwd is the only project the agent knows. Its overlay must apply even though
        // the launch directory has none.
        val sessionTier = Files.createTempDirectory("acp-e2e-overlay-session-tier").toFile()
        val sessionDir = Files.createTempDirectory("acp-e2e-overlay-session").toFile()
        try {
            sessionDir.writeOverlay(overlay(sessionTier))
            val target = sessionTier.resolve("notes.txt").apply { writeText("session overlay content") }
            withE2eAgent(
                "project-overlay-per-session",
                MockOpenAiServer("unused", toolCall = MockToolCall("read_file", readFileArgs(target.absolutePath))),
            ) {
                // The launch directory has no overlay; the session directory has one.
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, sessionDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the file")))
                    assertEndTurn(events)

                    assertEquals(
                        0,
                        ops.permissionRequests.size,
                        "the session directory's overlay must grant access - the launch directory is no config input",
                    )
                    assertEquals(ToolCallStatus.COMPLETED, toolCallResult(events, toolCall(events).toolCallId).status)
                    assertTrue(llmMock.requestBodies.first().contains(sessionTier.absolutePath))
                    println("[ok] the session directory's overlay applied although the launch directory has none")
                } finally {
                    connection.close()
                }
            }
        } finally {
            sessionTier.deleteRecursively()
            sessionDir.deleteRecursively()
        }
    }

    @Test
    fun `an overlay in the launch directory grants nothing to another project`() = runBlocking {
        // The mirror of the regression: grants belong to the project that asked for them, so a
        // launch directory's overlay must not leak into a session opened elsewhere.
        val launchTier = Files.createTempDirectory("acp-e2e-overlay-launch-tier").toFile()
        val sessionDir = Files.createTempDirectory("acp-e2e-overlay-other-session").toFile()
        try {
            val target = launchTier.resolve("notes.txt").apply { writeText("launch overlay content") }
            withE2eAgent("project-overlay-launch-only", { projectDir ->
                projectDir.writeOverlay(overlay(launchTier))
                MockOpenAiServer("unused", toolCall = MockToolCall("read_file", readFileArgs(target.absolutePath)))
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, sessionDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the file")))
                    assertEndTurn(events)

                    assertEquals(
                        1,
                        ops.permissionRequests.size,
                        "the launch directory's overlay must not grant anything to another project",
                    )
                    assertFalse(
                        llmMock.requestBodies.first().contains(launchTier.absolutePath),
                        "the launch directory's tier must not reach the prompt",
                    )
                    println("[ok] the launch directory's overlay was ignored for another project")
                } finally {
                    connection.close()
                }
            }
        } finally {
            launchTier.deleteRecursively()
            sessionDir.deleteRecursively()
        }
    }

    @Test
    fun `a legacy ai overlay location is ignored`() = runBlocking {
        val tier = Files.createTempDirectory("acp-e2e-legacy-overlay-tier").toFile()
        try {
            val target = tier.resolve("notes.txt").apply { writeText("legacy content") }
            withE2eAgent("project-overlay-legacy", { projectDir ->
                projectDir.resolve(".ai").apply { mkdirs() }
                    .resolve("ddr-acp-agent.json")
                    .writeText(overlay(tier))
                MockOpenAiServer(
                    "unused",
                    toolCall = MockToolCall("read_file", readFileArgs(target.absolutePath)),
                )
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Read the file")))
                    assertEndTurn(events)

                    assertEquals(
                        1,
                        ops.permissionRequests.size,
                        "the legacy .ai/ddr-acp-agent.json must grant nothing",
                    )
                    assertFalse(
                        llmMock.requestBodies.first().contains(tier.absolutePath),
                        "the legacy overlay's tier must not reach the prompt",
                    )
                    println("[ok] the legacy .ai/ddr-acp-agent.json was ignored")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }

    @Test
    fun `a broken overlay fails the session instead of the process`() = runBlocking {
        // Issue #97: the overlay is resolved per session, so a broken one must fail *that*
        // session naming the file - never the whole agent, which serves other projects too.
        withE2eAgent("project-overlay-broken", { projectDir ->
            projectDir.writeOverlay("""{"permissions": {"readableDirectories": ["relative/path"]}}""")
            MockOpenAiServer("unused")
        }) {
            val connection = connect(workingDir = projectDir)
            try {
                connection.client.initialize(testClientInfo())
                val failure = assertFailsWith<JsonRpcException>("a broken overlay must refuse the session") {
                    newSession(connection.client, projectDir, TestClientOperations())
                }
                assertTrue(failure.message.contains("project file"), failure.message)
                assertTrue(failure.message.contains("relative/path"), failure.message)
                println("[ok] a broken overlay failed the session, naming the file")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `a project writable tier allows a prompt-free write`() = runBlocking {
        // The writable union is the second half of the merge: an overlay-only write tier must
        // act like a base entry.
        val tier = Files.createTempDirectory("acp-e2e-overlay-write").toFile()
        try {
            val target = tier.resolve("written.txt")
            withE2eAgent("project-overlay-write", { projectDir ->
                projectDir.writeOverlay("""{"permissions": {"writableDirectories": ["${tier.absolutePath}"]}}""")
                MockOpenAiServer(
                    "unused",
                    toolCall = MockToolCall(
                        "write_file",
                        buildJsonObject {
                            put("path", target.absolutePath)
                            put("content", "overlay write")
                        },
                    ),
                )
            }) {
                val connection = connect(workingDir = projectDir)
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Write the file")))
                    assertEndTurn(events)

                    assertEquals(ToolCallStatus.COMPLETED, toolCallResult(events, toolCall(events).toolCallId).status)
                    assertTrue(target.exists() && target.readText() == "overlay write", "the write must have executed")
                    assertTrue(ops.permissionRequests.isEmpty(), "a project writable tier must be prompt-free")
                    println("[ok] the project writable tier allowed a prompt-free write")
                } finally {
                    connection.close()
                }
            }
        } finally {
            tier.deleteRecursively()
        }
    }
}
