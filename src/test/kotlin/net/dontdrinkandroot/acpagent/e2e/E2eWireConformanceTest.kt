package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.Client
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.transport.StdioTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import java.nio.file.Files
import java.util.*
import kotlin.test.*

/**
 * Black-box wire conformance:
 *
 *   initialize -> session/new -> set_config_option -> prompt -> tool_call -> permission (selected) -> tool result -> final text
 *
 * plus the per-iteration UUIDv7 messageIds on the raw wire, the usage indicator
 * and the attribution headers.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("agent-process", "The agent reports its build")
@Pins("agent-process", "The process speaks ACP on stdout and logs on stderr")
@Pins("agent-process", "Version negotiation answers with the supported version")
@Pins("agent-process", "initialize advertises the agent's capabilities")
@Pins("agent-turn", "A prompt turn runs at most the configured number of tool iterations")
@Pins("agent-turn", "Every streamed chunk of one iteration shares one message id")
@Pins("agent-turn", "The turn end delivers content, then usage, then the response")
@Pins("agent-turn", "The usage indicator reports the model's context window")
@Pins("llm-streaming", "Output items and tool-call arguments are accumulated")
@Pins("llm-streaming", "Reasoning and reply deltas are relayed live")
@Pins("llm-streaming", "Requests identify the application")
@Pins("model-configuration", "Session setup loads the model feed")
@Pins("model-configuration", "The effective reasoning effort is applied or omitted")
@Pins("model-configuration", "The model selection is per session and persisted")
@Pins("plan-tracking", "Plan entries are validated strictly")
@Pins("plan-tracking", "update_plan replaces the whole plan")
@Pins("system-prompt", "Project instructions are injected as a dedicated section")
@Pins("system-prompt", "The system prompt carries the session facts")
@Pins("system-prompt", "The system prompt is rebuilt for every iteration")
@Pins("tool-call-presentation", "A file change is shown as a whole-file diff")
@Pins("tool-call-presentation", "A tool call is announced before it runs")
@Pins("tool-call-presentation", "Completion reports status and the result text")
@Pins("tool-call-presentation", "The programmatic tool name member is not sent")
class E2eWireConformanceTest : E2eAgentTest() {

    @Test
    fun `e2e wire conformance - initialize, session, tool call, permission, result`() = runBlocking {
        val tmpDir = Files.createTempDirectory("acp-agent-e2e").toFile()
        val targetFile = File(tmpDir, "phase4.txt")
        val llmMock = MockOpenAiServer(targetFile.absolutePath, firstTurnStreamDeltas = true)
        llmMock.start()
        try {
            val process = startAgent(llmMock.port, workingDir = tmpDir)
            val stderrLines = drainStderr(process)
            try {
                runScenario(process, tmpDir, targetFile, llmMock)
            } finally {
                println("---- agent stderr (last 40) ----")
                stderrLines.takeLast(40).forEach(::println)
                terminate(process)
            }
        } finally {
            llmMock.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `e2e wire conformance - delete_directory result carries the removed content as diff blocks on the wire`() =
        runBlocking {
            // Issue #56: the tree deletion is invisible to the client without
            // change evidence - the completed tool_call_update must carry
            // {"type":"diff"} blocks with the removed content (the rollback
            // baseline), visible on the raw wire.
            withE2eAgent("wire-delete-dir", { projectDir ->
                val tree = File(projectDir, "tree").apply {
                    mkdirs()
                    File(this, "a.txt").writeText("ay")
                }
                MockOpenAiServer(
                    targetPath = tree.absolutePath,
                    toolCalls = listOf(
                        MockToolCall("delete_directory", pathArgs(tree.absolutePath)),
                        null,
                    ),
                )
            }) {
                val connection = connect()
                try {
                    connection.client.initialize(testClientInfo())
                    val ops = TestClientOperations()
                    val session = newSession(connection.client, projectDir, ops)
                    session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                    val events = collectPrompt(
                        session,
                        listOf(ContentBlock.Text("Delete the tree directory using the delete_directory tool.")),
                    )
                    val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                    val resultUpdate = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().last()
                    assertEquals(ToolCallStatus.COMPLETED, resultUpdate.status)
                    val content =
                        requireNotNull(resultUpdate.content) { "completed tool_call_update must carry content" }
                    assertTrue(
                        content.any {
                            it is ToolCallContent.Diff &&
                                    it.path == File(projectDir, "tree/a.txt").absolutePath &&
                                    it.newText == "" &&
                                    it.oldText == "ay"
                        },
                        "delete_directory must report the removed content as a diff block, got: $content",
                    )
                    assertTrue(
                        connection.wireLines.any { it.contains("\"type\":\"diff\"") },
                        "the diff block must reach the raw wire",
                    )
                    println("[ok] delete_directory result carries diff blocks on the wire")
                } finally {
                    connection.close()
                }
            }
        }

    private suspend fun runScenario(
        process: Process,
        tmpDir: File,
        targetFile: File,
        llmMock: MockOpenAiServer,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val writeMutex = Mutex()
        val stdoutReader = process.inputStream.bufferedReader()
        val wireLines = Collections.synchronizedList(mutableListOf<String>())
        val transport = StdioTransport(
            scope,
            Dispatchers.IO,
            flow {
                while (true) {
                    val line = stdoutReader.readLine() ?: break
                    wireLines.add(line)
                    emit(line)
                }
            }.flowOn(Dispatchers.IO),
            { line ->
                writeMutex.withLock {
                    process.outputStream.write((line + "\n").toByteArray())
                    process.outputStream.flush()
                }
            },
        )
        val protocol = Protocol(scope, transport)
        val client = Client(protocol)
        protocol.start()
        val testOps = TestClientOperations()
        try {
            val agentInfo = client.initialize(testClientInfo())
            val agentImplementation = agentInfo.implementation
            assertNotNull(agentImplementation)
            assertEquals("acp-agent", agentImplementation.name)
            // Version negotiation (spec MUST): the client asked for v1, so the agent must
            // answer with that same version.
            assertEquals(1, agentInfo.protocolVersion, "the agent must echo the requested protocol version")
            // Capability advertisement: everything AgentSupportImpl.initialize() advertises is
            // pinned here, so a capability silently dropped at an SDK upgrade fails loudly.
            assertTrue(agentInfo.capabilities.loadSession, "loadSession must be advertised")
            assertNotNull(
                agentInfo.capabilities.sessionCapabilities.list,
                "sessionCapabilities.list must be advertised"
            )
            assertNotNull(
                agentInfo.capabilities.sessionCapabilities.resume,
                "sessionCapabilities.resume must be advertised"
            )
            assertNotNull(
                agentInfo.capabilities.sessionCapabilities.delete,
                "sessionCapabilities.delete must be advertised"
            )
            assertNotNull(
                agentInfo.capabilities.sessionCapabilities.close,
                "sessionCapabilities.close must be advertised (issue #27)"
            )
            assertNotNull(agentInfo.capabilities.mcpCapabilities)
            assertTrue(agentInfo.capabilities.promptCapabilities.image, "image prompt capability must be advertised")
            assertTrue(
                agentInfo.capabilities.promptCapabilities.embeddedContext,
                "embeddedContext prompt capability must be advertised",
            )
            assertFalse(
                agentInfo.capabilities.promptCapabilities.audio,
                "audio prompt capability must stay unadvertised"
            )
            assertTrue(agentInfo.capabilities.mcpCapabilities.http, "http mcp capability must be advertised")
            assertTrue(agentInfo.capabilities.mcpCapabilities.sse, "sse mcp capability must be advertised")
            println("[ok] initialize (protocolVersion 1, capabilities advertised)")

            val session = newSession(client, tmpDir, testOps)
            println("[ok] session/new -> ${session.sessionId}")

            assertTrue(session.modesSupported)
            assertEquals(SessionModeId("plan"), session.currentModeSnapshot)
            assertEquals(
                listOf("plan", "build", "bash"),
                session.availableModes.map { it.id.value }) // plan->build->bash is the advertised order
            assertTrue(session.configOptionsSupported)
            val modeOption = session.configOptionsSnapshot
                .filterIsInstance<SessionConfigOption.Select>()
                .first { it.id.value == "mode" }
            assertEquals("mode", modeOption.id.value)
            assertEquals("plan", modeOption.currentValue.value)
            val modelOption = session.configOptionsSnapshot
                .filterIsInstance<SessionConfigOption.Select>()
                .first { it.id.value == "model" }
            assertEquals("test-model", modelOption.currentValue.value)
            println("[ok] session/new advertises modes (plan default) + mode/model config options")

            val switchResponse = session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
            val switchOption = switchResponse.configOptions
                .filterIsInstance<SessionConfigOption.Select>()
                .first { it.id.value == "mode" }
            assertEquals("build", switchOption.currentValue.value)
            assertEquals(SessionModeId("build"), session.currentModeSnapshot)
            assertTrue(
                testOps.notifications.any { it is SessionUpdate.CurrentModeUpdate && it.currentModeId.value == "build" },
                "expected current_mode_update notification",
            )
            assertTrue(
                testOps.notifications.any {
                    it is SessionUpdate.ConfigOptionUpdate &&
                            (it.configOptions.filterIsInstance<SessionConfigOption.Select>()
                                .first { option -> option.id.value == "mode" }).currentValue.value == "build"
                },
                "expected config_option_update notification",
            )
            println("[ok] set_config_option -> build (response + current_mode_update + config_option_update)")

            val reasoningSwitch =
                session.setConfigOption(SessionConfigId("reasoning"), SessionConfigOptionValue.of("medium"))
            val reasoningOption = reasoningSwitch.configOptions
                .filterIsInstance<SessionConfigOption.Select>()
                .first { it.id.value == "reasoning" }
            assertEquals("medium", reasoningOption.currentValue.value)
            assertEquals(
                listOf("high", "medium", "none"),
                (reasoningOption.options as SessionConfigSelectOptions.Flat).options.map { it.value.value },
            )
            println("[ok] set_config_option -> reasoning medium (high/medium/none options)")

            val events = collectPrompt(
                session,
                listOf(
                    ContentBlock.Text(
                        "Write the text 'phase4' to ${targetFile.absolutePath} using the write_file tool."
                    )
                ),
                timeoutMs = 120_000,
            )
            println("[ok] prompt completed (${events.size} events)")

            val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }

            val toolCalls = updates.filterIsInstance<SessionUpdate.ToolCall>()
            assertEquals(1, toolCalls.size)
            val toolCall = toolCalls.single()
            // write_file titles now summarize the overwrite (path + content size) for
// permission prompts/progress; a bare name would hide what is being replaced.
            assertTrue(
                toolCall.title.startsWith("write_file(path:"),
                "expected summarized write_file title, got: ${toolCall.title}"
            )
            assertEquals(ToolKind.EDIT, toolCall.kind)
            assertEquals(ToolCallStatus.IN_PROGRESS, toolCall.status)
            val rawInput = requireNotNull(toolCall.rawInput) { "tool_call must carry rawInput" }
            val rawInputObj = rawInput as JsonObject
            assertEquals(targetFile.absolutePath, (rawInputObj["path"] as JsonPrimitive).content)
            assertEquals("phase4", (rawInputObj["content"] as JsonPrimitive).content)
            assertEquals(
                listOf(ToolCallLocation(targetFile.absolutePath)),
                toolCall.locations,
                "tool_call must carry the file location for the follow-along surface",
            )
            println("[ok] tool_call update (write_file, title/kind/status/rawInput/locations correct)")

            // The v1 update has no programmatic `name` member, so its absence can only be
            // observed on the raw wire (the decoded model drops an unknown member silently).
            assertToolCallCarriesNoNameMember(wireLines.toList())
            println("[ok] tool_call updates carry no programmatic name member on the wire")

            assertTrue(
                testOps.permissionRequests.isEmpty(),
                "an in-project write must not ask for permission, got ${testOps.permissionRequests}",
            )
            println("[ok] in-project write_file ran without a session/request_permission")

            val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                .filter { it.toolCallId == toolCall.toolCallId }
            assertTrue(resultUpdates.isNotEmpty(), "expected a ToolCallUpdate result")
            val resultUpdate = resultUpdates.last()
            assertEquals(ToolCallStatus.COMPLETED, resultUpdate.status)
            assertTrue(resultUpdate.rawOutput.toString().contains("Written"))
            val resultContent = requireNotNull(resultUpdate.content) { "completed tool_call_update must carry content" }
            assertTrue(
                resultContent.any {
                    it is ToolCallContent.Content &&
                            (it.content as? ContentBlock.Text)?.text?.contains("Written") == true
                },
                "completed tool_call_update must carry the result text as content, got: $resultContent",
            )
            assertTrue(
                resultContent.any {
                    it is ToolCallContent.Diff &&
                            it.path == targetFile.absolutePath &&
                            it.newText == "phase4" &&
                            it.oldText == null
                },
                "completed tool_call_update must carry a diff block for a new file, got: $resultContent",
            )
            println("[ok] tool_call_update completed (rawOutput + text/diff content)")

            assertEquals("phase4", targetFile.readText())
            println("[ok] write_file side effect verified on disk")

            val textChunks = updates.filterIsInstance<SessionUpdate.AgentMessageChunk>()
                .mapNotNull { (it.content as? ContentBlock.Text)?.text }
            assertTrue(textChunks.isNotEmpty(), "expected assistant text chunks")
            assertTrue(textChunks.joinToString("").contains("phase4 done"))
            assertTrue(
                textChunks.none { it.isEmpty() },
                "reasoning-only deltas must not emit empty agent_message_chunk, got: ${textChunks.filter { it.isEmpty() }}",
            )
            println("[ok] agent_message_chunk text assembled: ${textChunks.joinToString("")}")

            val promptResponse = events.filterIsInstance<Event.PromptResponseEvent>().singleOrNull()
            assertNotNull(promptResponse, "expected a PromptResponseEvent")
            assertEquals(StopReason.END_TURN, promptResponse.response.stopReason)
            println("[ok] prompt response (stopReason=end_turn)")

            // The turn's follow-up request must answer the tool call it asked for
            // (pairing invariant, #38) - the previous pin was a global LLM call total.
            assertPairComplete(
                llmMock.parseChatBody(llmMock.lastRequestBody),
                "the chat request after the write_file tool call",
            )
            println("[ok] follow-up chat request is pair-complete (tool result answered)")

            assertTrue(
                llmMock.lastRequestBody?.contains("\"reasoning\":{\"effort\":\"medium\"}") ?: false,
                "expected reasoning effort in the chat request, got: ${llmMock.lastRequestBody}",
            )
            awaitUntil(5_000) {
                updates.any { it is SessionUpdate.UsageUpdate } ||
                        testOps.notifications.any { it is SessionUpdate.UsageUpdate }
            }
            val usageUpdate = (
                    updates.filterIsInstance<SessionUpdate.UsageUpdate>() +
                            testOps.notifications.filterIsInstance<SessionUpdate.UsageUpdate>()
                    ).lastOrNull()
            assertNotNull(usageUpdate, "expected a usage_update notification")
            assertEquals(42L, usageUpdate.used)
            assertEquals(16384L, usageUpdate.size)
            println("[ok] chat request carries reasoning effort; usage_update reports 42/16384")

            val thoughtChunks = updates.filterIsInstance<SessionUpdate.AgentThoughtChunk>()
                .filter { (it.content as? ContentBlock.Text)?.text?.isNotEmpty() == true }
            assertTrue(
                thoughtChunks.size >= 2,
                "expected multiple agent_thought_chunk deltas, got ${thoughtChunks.size}"
            )
            val uuidRegex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
            val thoughtIds = thoughtChunks.map { it.messageId?.value }
            assertTrue(thoughtIds.isNotEmpty() && thoughtIds.all { it != null }, "thought chunks must carry a messageId")
            thoughtIds.forEach { id ->
                assertTrue(uuidRegex.matches(id!!), "messageId must be UUIDv7 format, got '$id'")
            }
            // Grouped by contiguous run rather than by chunk position: the mock's
            // delta split is filler, "one id per LLM iteration" is the contract.
            assertEquals(
                2,
                thoughtIds.collapseConsecutiveDuplicates().size,
                "each LLM iteration's thought deltas share one messageId, got $thoughtIds"
            )
            println("[ok] agent_thought_chunk relayed from reasoning deltas, one UUIDv7 messageId per iteration")

            val textIds = updates.filterIsInstance<SessionUpdate.AgentMessageChunk>()
                .map { it.messageId?.value }
            assertTrue(textIds.isNotEmpty() && textIds.all { it != null }, "message chunks must carry a messageId")
            textIds.forEach { id ->
                assertTrue(uuidRegex.matches(id!!), "messageId must be UUIDv7 format, got '$id'")
            }
            assertEquals(
                2,
                textIds.collapseConsecutiveDuplicates().size,
                "each LLM iteration's text deltas share one messageId, got $textIds"
            )
            // ACP v1-only pin: v2 keys whole agent_message/agent_thought messages by
            // messageId and requires distinct ids per stream - this assertion must
            // flip to "disjoint id sets" on v2 (see the messageId pitfall in AGENTS.md).
            assertEquals(
                thoughtIds.toSet(),
                textIds.toSet(),
                "an iteration's reasoning and reply deltas share the same messageId (v1 only)",
            )
            println("[ok] agent_message_chunk deltas share the iteration's messageId")

            val thoughtWireIds = wireLines.mapNotNull { line ->
                val root = runCatching { Json.parseToJsonElement(line) }.getOrNull()?.jsonObject
                    ?: return@mapNotNull null
                val update = root["params"]?.jsonObject?.get("update")?.jsonObject ?: return@mapNotNull null
                update.takeIf { it["sessionUpdate"]?.jsonPrimitive?.content == "agent_thought_chunk" }
                    ?.get("messageId")?.jsonPrimitive?.content
            }
            assertTrue(
                thoughtWireIds.size >= 2,
                "expected raw agent_thought_chunk lines on the wire, got ${thoughtWireIds.size}",
            )
            thoughtWireIds.forEach { id ->
                assertTrue(uuidRegex.matches(id), "wire messageId must be UUIDv7 format, got '$id'")
            }
            assertEquals(
                thoughtIds.collapseConsecutiveDuplicates(),
                thoughtWireIds.collapseConsecutiveDuplicates(),
                "wire thought chunks must carry the same per-iteration messageIds as the decoded ones",
            )
            println("[ok] raw session/update wire lines carry the iteration messageId on agent_thought_chunk")

            val headers = llmMock.lastRequestHeaders
            val referer =
                headers.entries.firstOrNull { it.key.equals("HTTP-Referer", ignoreCase = true) }?.value?.firstOrNull()
            val appTitle = headers.entries.firstOrNull {
                it.key.equals(
                    "X-OpenRouter-Title",
                    ignoreCase = true
                )
            }?.value?.firstOrNull()
            assertEquals("https://github.com/dontdrinkandroot/acp-agent.kotlin", referer)
            assertEquals("DdrAcpAgent", appTitle)
            println("[ok] attribution headers sent (HTTP-Referer + X-OpenRouter-Title)")

            val buildCommit = Properties().apply {
                E2eWireConformanceTest::class.java.getResourceAsStream("/git.properties")!!.use { load(it) }
            }.getProperty("git.commit")
            assertTrue(
                llmMock.lastRequestBody?.contains("Agent build: $buildCommit") ?: false,
                "expected the system prompt to carry the build hash, got: ${llmMock.lastRequestBody}",
            )
            println("[ok] system prompt carries the build hash ($buildCommit)")

            // Transports (spec MUST): the agent must not write anything to stdout that is not
            // a valid ACP message. Every line the harness consumed is checked, so a stray
            // println - invisible otherwise, the SDK logs undecodable lines at trace only -
            // names itself here.
            assertStdoutHygiene(wireLines.toList())
            println("[ok] stdout carries only JSON-RPC 2.0 messages (${wireLines.size} lines)")
        } finally {
            process.outputStream.close()
            protocol.close()
            scope.cancel()
        }
    }

    /**
     * Pins the v1 `tool_call` contract: the update carries no programmatic `name` member
     * (issue #64). Checked on the raw stdout wire, because the SDK's v1 model has no such
     * field - a decoded assertion would pass no matter what the agent emits.
     */
    private fun assertToolCallCarriesNoNameMember(lines: List<String>) {
        val toolCallUpdates = lines.mapNotNull { line ->
            val root = runCatching { Json.parseToJsonElement(line) }.getOrNull()?.jsonObject
                ?: return@mapNotNull null
            val update = root["params"]?.jsonObject?.get("update")?.jsonObject ?: return@mapNotNull null
            update.takeIf { it["sessionUpdate"]?.jsonPrimitive?.content == "tool_call" }
        }
        assertTrue(
            toolCallUpdates.isNotEmpty(),
            "no raw tool_call update captured - the name-member check would be vacuous",
        )
        val offenders = toolCallUpdates.filter { "name" in it }
        assertTrue(
            offenders.isEmpty(),
            "a tool_call update must not carry the programmatic name member, offenders: $offenders",
        )
    }

    /**
     * Pins the transports MUST "the agent MUST NOT write anything to stdout that is not a
     * valid ACP message". Parsed strictly (not with the lenient `llmWireJson`), because a
     * lenient parser would accept an unquoted stray token as JSON.
     */
    private fun assertStdoutHygiene(lines: List<String>) {
        assertTrue(lines.isNotEmpty(), "no stdout lines captured - the check would be vacuous")
        val offenders = lines.filterNot(::isJsonRpcMessage)
        assertTrue(offenders.isEmpty(), "every stdout line must be a JSON-RPC 2.0 message, offenders: $offenders")
    }

    private fun isJsonRpcMessage(line: String): Boolean {
        val root = runCatching { Json.parseToJsonElement(line) }.getOrNull() ?: return false
        // JSON-RPC batch: every element must be a valid message itself.
        val messages = (root as? JsonArray)?.map { it.jsonObject } ?: listOf(root.jsonObject)
        return messages.isNotEmpty() && messages.all { it["jsonrpc"]?.jsonPrimitive?.content == "2.0" }
    }

    /**
     * Version negotiation (spec MUST): a requested version the agent does not speak is
     * answered with the latest version the agent supports. The SDK pins the version per
     * connection (a repeated `initialize` only logs a warning), so the probe needs its own
     * agent process; the client is wired for v1+v2 so it accepts the downgrade answer.
     */
    @Test
    fun `e2e initialize answers an unsupported requested version with the latest supported one`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("version-negotiation", llmMock) {
            val connection = connect()
            try {
                val agentInfo = connection.client.initialize(testClientInfo(protocolVersion = 2))
                assertEquals(
                    1,
                    agentInfo.protocolVersion,
                    "an unsupported requested version must be answered with the agent's latest version",
                )
                // The connection stays usable at the negotiated version.
                connection.client.newSession(
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    ClientOperationsFactory { _, _ -> TestClientOperations() },
                )
                println("[ok] requested v2 -> answered v1, session/new works on the negotiated version")
            } finally {
                connection.close()
            }
        }
    }
}
