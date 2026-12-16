package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.JsonRpcException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Black-box coverage of the project MCP declaration (`<cwd>/.ddr-acp-agent/mcp.json`): the file
 * adds servers to the client's `session/new` list, is resolved from the session cwd, keeps fixed
 * precedence and fails only its own session when malformed.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("mcp-consumption", "Servers come from the client's session request and the project file")
@Pins("mcp-consumption", "The project MCP file is resolved from the session's project")
@Pins("mcp-consumption", "Project servers never displace client servers or tools")
@Pins("mcp-consumption", "A failing server fails open")
class E2eProjectMcpTest : E2eAgentTest() {

    private fun writeProjectMcp(projectDir: File, vararg servers: Pair<String, JsonObject>) {
        val declaration = buildJsonObject {
            put("mcpServers", buildJsonObject {
                servers.forEach { (name, entry) -> put(name, entry) }
            })
        }
        writeRawProjectMcp(projectDir, declaration.toString())
    }

    private fun writeRawProjectMcp(projectDir: File, json: String) {
        val directory = projectDir.toPath().resolve(".ddr-acp-agent")
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("mcp.json"), json)
    }

    private fun stdioEntry(
        markerFile: File,
        extraEnv: Map<String, String> = emptyMap(),
    ): JsonObject = buildJsonObject {
        put("type", "stdio")
        put("command", javaBinary)
        put("args", buildJsonArray {
            add("-cp")
            add(testClasspath)
            add(StdioMcpMockServer::class.java.name)
        })
        putJsonObject("env") {
            put("MOCK_MCP_MARKER", markerFile.absolutePath)
            extraEnv.forEach { (name, value) -> put(name, value) }
        }
    }

    private fun stdioServer(
        name: String,
        markerFile: File,
        extraEnv: Map<String, String> = emptyMap(),
    ): McpServer.Stdio = McpServer.Stdio(
        name = name,
        command = javaBinary,
        args = listOf("-cp", testClasspath, StdioMcpMockServer::class.java.name),
        env = listOf(EnvVariable("MOCK_MCP_MARKER", markerFile.absolutePath)) +
                extraEnv.map { (name, value) -> EnvVariable(name, value) },
    )

    private suspend fun awaitProbe(markerFile: File): List<String> {
        awaitUntil(10_000) {
            markerFile.isFile && markerFile.readLines().any { it.startsWith("pid=") }
        }
        return markerFile.readLines()
    }

    @Test
    fun `e2e project mcp server is added and runs in the session cwd`() = runBlocking {
        withE2eAgent(
            "project-mcp-add",
            { MockOpenAiServer("unused", toolCall = MockToolCall("mcp_read", buildJsonObject { })) },
        ) {
            val markerFile = projectDir.toPath().resolve("marker.txt").toFile()
            writeProjectMcp(
                projectDir,
                "project-mock" to stdioEntry(markerFile, mapOf("MOCK_MCP_PROBE" to "1")),
            )
            val launchDir = Files.createTempDirectory("acp-agent-e2e-launch-cwd").toFile()
            val process = startAgent(llmMock.port, stateHome, workingDir = launchDir)
            val connection = connectProcess(process)
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = connection.client.newSession(
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    ClientOperationsFactory { _, _ -> ops },
                )
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the notes")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
                assertEquals(ToolCallStatus.COMPLETED, resultUpdates.last().status)
                assertTrue(
                    resultUpdates.last().rawOutput.toString().contains("notes content"),
                    "the project server's mcp_read must have answered: ${resultUpdates.last().rawOutput}",
                )
                val probe = awaitProbe(markerFile)
                assertEquals(
                    projectDir.canonicalPath,
                    probe.single { it.startsWith("cwd=") }.removePrefix("cwd="),
                    "a project stdio server must run in the session cwd, not the launch directory",
                )
                assertTrue(
                    "agent_env_sentinel=absent" in probe,
                    "a project stdio server must not inherit the agent's environment: $probe",
                )
                println("[ok] the project MCP server was added and ran in the session cwd")
            } finally {
                connection.close()
                launchDir.deleteRecursively()
            }
        }
    }

    @Test
    fun `e2e client and project mcp servers combine and the client tool wins a collision`() = runBlocking {
        withE2eAgent(
            "project-mcp-collision",
            { MockOpenAiServer("unused", toolCall = MockToolCall("mcp_write", buildJsonObject { put("k", "v") })) },
        ) {
            val clientMarker = projectDir.toPath().resolve("client-marker.txt").toFile()
            val projectMarker = projectDir.toPath().resolve("project-marker.txt").toFile()
            writeProjectMcp(projectDir, "project-mock" to stdioEntry(projectMarker))
            val process = startAgent(llmMock.port, stateHome, workingDir = projectDir)
            val stderrLines = drainStderr(process)
            val connection = connectProcess(process)
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = connection.client.newSession(
                    SessionCreationParameters(
                        cwd = projectDir.absolutePath,
                        mcpServers = listOf(stdioServer("client-mock", clientMarker)),
                    ),
                    ClientOperationsFactory { _, _ -> ops },
                )
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run the mcp write")))
                assertEndTurn(events)

                awaitUntil(10_000) { clientMarker.isFile }
                assertEquals(
                    "mcp_write:k=v",
                    clientMarker.readText().trim(),
                    "the client server's mcp_write must handle the call",
                )
                assertTrue(
                    !projectMarker.exists(),
                    "the project server's colliding tool must be ignored: ${
                        projectMarker.takeIf { it.isFile }?.readText()
                    }",
                )
                awaitUntil(10_000) {
                    stderrLines.any { it.contains("tool \"mcp_write\" collides with an existing tool") }
                }
                println("[ok] the client and project MCP servers combined, and the client tool won the collision")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e project server duplicating a client server name is skipped`() = runBlocking {
        withE2eAgent("project-mcp-duplicate", { MockOpenAiServer("unused", textOnly = true) }) {
            val clientMarker = projectDir.toPath().resolve("client-marker.txt").toFile()
            val projectMarker = projectDir.toPath().resolve("project-marker.txt").toFile()
            writeProjectMcp(
                projectDir,
                "shared" to stdioEntry(projectMarker, mapOf("MOCK_MCP_PROBE" to "1")),
            )
            val process = startAgent(llmMock.port, stateHome, workingDir = projectDir)
            val stderrLines = drainStderr(process)
            val connection = connectProcess(process)
            try {
                connection.client.initialize(testClientInfo())
                val session = connection.client.newSession(
                    SessionCreationParameters(
                        cwd = projectDir.absolutePath,
                        mcpServers = listOf(
                            stdioServer("shared", clientMarker, mapOf("MOCK_MCP_PROBE" to "1")),
                        ),
                    ),
                    ClientOperationsFactory { _, _ -> TestClientOperations() },
                )
                val events = collectPrompt(session, listOf(ContentBlock.Text("Hello")))
                assertEndTurn(events)

                awaitProbe(clientMarker)
                awaitUntil(10_000) {
                    stderrLines.any {
                        it.contains("Project MCP server shared duplicates a client-declared server")
                    }
                }
                assertTrue(
                    !projectMarker.exists(),
                    "the duplicate project entry must not have been started: ${
                        projectMarker.takeIf { it.isFile }?.readText()
                    }",
                )
                println("[ok] a project server duplicating a client server name was skipped with a warning")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e malformed project mcp file fails only its session`() = runBlocking {
        withE2eAgent("project-mcp-malformed", { MockOpenAiServer("unused", textOnly = true) }) {
            val brokenProject = Files.createTempDirectory("acp-e2e-broken-mcp").toFile()
            try {
                writeRawProjectMcp(brokenProject, """{"mcpServers": {"db": {"type": "stdio"}}}""")
                val connection = connect()
                try {
                    connection.client.initialize(testClientInfo())
                    val failure = assertFailsWith<JsonRpcException>("a malformed MCP file must refuse the session") {
                        newSession(connection.client, brokenProject, TestClientOperations())
                    }
                    assertTrue(failure.message.contains("project MCP file"), failure.message)
                    assertTrue(failure.message.contains("mcpServers.db.command"), failure.message)

                    val session = newSession(connection.client, projectDir, TestClientOperations())
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Hello")))
                    assertEndTurn(events)
                    println("[ok] a malformed project MCP file failed its session while the process continued")
                } finally {
                    connection.close()
                }
            } finally {
                brokenProject.deleteRecursively()
            }
        }
    }

    @Test
    fun `e2e launch directory mcp file is not a configuration input`() = runBlocking {
        withE2eAgent("project-mcp-launch", { MockOpenAiServer("unused", textOnly = true) }) {
            val launchDir = Files.createTempDirectory("acp-agent-e2e-launch-mcp").toFile()
            try {
                writeRawProjectMcp(launchDir, """{"unknown": true}""")
                val process = startAgent(llmMock.port, stateHome, workingDir = launchDir)
                val connection = connectProcess(process)
                try {
                    connection.client.initialize(testClientInfo())
                    val session = newSession(connection.client, projectDir, TestClientOperations())
                    val events = collectPrompt(session, listOf(ContentBlock.Text("Hello")))
                    assertEndTurn(events)
                    println("[ok] an MCP file in the launch directory configured nothing")
                } finally {
                    connection.close()
                }
            } finally {
                launchDir.deleteRecursively()
            }
        }
    }

    @Test
    fun `e2e project mcp edit applies to the next session and close stops its server`() = runBlocking {
        withE2eAgent("project-mcp-edit", { MockOpenAiServer("unused", textOnly = true) }) {
            val firstMarker = projectDir.toPath().resolve("first-marker.txt").toFile()
            val secondMarker = projectDir.toPath().resolve("second-marker.txt").toFile()
            writeProjectMcp(
                projectDir,
                "project-mock" to stdioEntry(firstMarker, mapOf("MOCK_MCP_PROBE" to "1")),
            )
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val firstSession = newSession(connection.client, projectDir, TestClientOperations())
                val firstProbe = awaitProbe(firstMarker)
                val firstPid = firstProbe.single { it.startsWith("pid=") }.removePrefix("pid=").toLong()

                writeProjectMcp(
                    projectDir,
                    "project-mock" to stdioEntry(secondMarker, mapOf("MOCK_MCP_PROBE" to "1")),
                )
                assertTrue(
                    !secondMarker.exists(),
                    "editing the file must not reload servers in a live session",
                )
                val secondSession = newSession(connection.client, projectDir, TestClientOperations())
                awaitProbe(secondMarker)
                assertTrue(
                    ProcessHandle.of(firstPid).map { it.isAlive }.orElse(false),
                    "the first session must keep the server it started with",
                )

                firstSession.close()
                awaitUntil(10_000) { ProcessHandle.of(firstPid).map { !it.isAlive }.orElse(true) }
                assertTrue(
                    ProcessHandle.of(firstPid).map { it.isAlive }.orElse(false).not(),
                    "closing a session must terminate its project stdio server",
                )
                secondSession.close()
                println("[ok] a project MCP edit applied to the next session and close terminated its server")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `e2e unstartable project mcp server fails open`() = runBlocking {
        withE2eAgent("project-mcp-failopen", { MockOpenAiServer("unused", textOnly = true) }) {
            val declaration = buildJsonObject {
                put("mcpServers", buildJsonObject {
                    put("broken-project", buildJsonObject {
                        put("type", "stdio")
                        put("command", projectDir.resolve("does-not-exist").absolutePath)
                    })
                })
            }
            writeRawProjectMcp(projectDir, declaration.toString())
            val process = startAgent(llmMock.port, stateHome, workingDir = projectDir)
            val stderrLines = drainStderr(process)
            val connection = connectProcess(process)
            try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, projectDir, TestClientOperations())
                val events = collectPrompt(session, listOf(ContentBlock.Text("Hello")))
                assertEndTurn(events)
                awaitUntil(10_000) {
                    stderrLines.any { it.contains("Failed to connect MCP server broken-project") }
                }
                println("[ok] an unstartable project MCP server warned and the session still worked")
            } finally {
                connection.close()
            }
        }
    }
}
