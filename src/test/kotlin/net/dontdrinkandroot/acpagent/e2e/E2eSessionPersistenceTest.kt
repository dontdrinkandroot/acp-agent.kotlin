package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.AcpExpectedError
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.protocol.sendRequest
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.dontdrinkandroot.acpagent.agent.ACTIVE_SESSION_META
import net.dontdrinkandroot.acpagent.agent.SessionStore
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.time.OffsetDateTime
import kotlin.test.*

/**
 * Black-box session lifecycle flows across agent processes sharing one XDG state dir.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("mcp-consumption", "A session's server connections end with it")
@Pins("model-configuration", "The model selection is per session and persisted")
@Pins("plan-tracking", "The plan is persisted and replayed")
@Pins("session-lifecycle", "A new session has a minted id and is tracked as open")
@Pins("session-lifecycle", "An ended session refuses further work")
@Pins("session-lifecycle", "Delete removes the record and closes the session's resources")
@Pins("session-lifecycle", "Load replays the conversation before the response, resume does not")
@Pins("session-lifecycle", "Replay reproduces the conversation and its real outcomes")
@Pins("session-lifecycle", "The open-session marker tracks liveness only")
@Pins("session-lifecycle", "The session cwd must be a usable directory")
@Pins("session-lifecycle", "The session list filters, sorts and formats")
@Pins("session-lifecycle", "The title is derived once and announced once")
@Pins("system-prompt", "The indicated mode is restored from the trail")
class E2eSessionPersistenceTest : E2eAgentTest() {

    /**
     *   process 1: session/new -> prompt (text-only) -> set_config_option(build)
     *   process 2: session/list -> session/load (replay) -> prompt (history continuity)
     *   process 3: session/resume (no replay) -> load guards -> session/delete (idempotent)
     */
    @Test
    fun `e2e session persistence - record, list, load, resume, delete across restart`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("project", llmMock) {
            val sessionId: SessionId
            val first = connect()
            try {
                first.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(first.client, projectDir, ops)
                sessionId = session.sessionId
                val events = collectPrompt(session, listOf(ContentBlock.Text("Say hello")))
                assertEndTurn(events)
                // The derived title is announced to the client (issue #73): exactly
                // one session_info_update, carrying only the new title.
                val infoUpdates = events.filterIsInstance<Event.SessionUpdateEvent>()
                    .map { it.update }
                    .filterIsInstance<SessionUpdate.SessionInfoUpdate>()
                assertEquals(
                    listOf("Say hello"),
                    infoUpdates.map { it.title },
                    "the derived title must be announced exactly once",
                )
                assertNull(infoUpdates.single().updatedAt, "only changed fields belong in the update")
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                println("[ok] session/new + prompt + mode switch on first agent")
            } finally {
                first.close()
            }
            // Everything after this point is load/resume bookkeeping: it must not
            // reach the LLM, so each step is pinned as a delta against this count.
            val requestsAfterPrompt = llmMock.requestCount.get()

            val store = SessionStore(sessionsStoreDir)
            val record = store.load(sessionId.value)
            assertNotNull(record, "expected persisted session record")
            assertEquals(projectDir.absolutePath, record.cwd)
            assertEquals("build", record.mode)
            assertEquals("Say hello", record.title)
            val rawRecord =
                sessionsStoreDir.resolve("${sessionId.value}.json").let { java.nio.file.Files.readString(it) }
            assertTrue(
                !rawRecord.contains("pondering the request"),
                "reasoning deltas must not be persisted to history",
            )
            println("[ok] session record persisted (mode=${record.mode}, ${record.history.size} messages, no reasoning text)")

            val second = connect()
            try {
                second.client.initialize(testClientInfo())
                val listed = second.client.listSessions(projectDir.absolutePath).toList()
                assertEquals(1, listed.size)
                assertEquals(sessionId, listed.first().sessionId)
                assertEquals("Say hello", listed.first().title)
                // updatedAt is an RFC 3339 stamp with a numeric offset (issue #22); the
                // instant must round-trip exactly, whatever the agent's zone is.
                val updatedAt = assertNotNull(listed.first().updatedAt)
                assertTrue(
                    Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{2}:\d{2}$""").matches(updatedAt),
                    "expected a numeric-offset RFC 3339 timestamp, got '$updatedAt'",
                )
                assertEquals(record.updatedAt, OffsetDateTime.parse(updatedAt).toInstant().toEpochMilli())
                println("[ok] session/list after restart (cwd filter, recency)")

                val loadOps = TestClientOperations()
                // The early-delivery overload takes the ready operations instead of a
                // factory, so updates arriving during the agent's replay are delivered
                // as they arrive rather than buffered until the answer.
                val loaded = second.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    loadOps,
                )
                assertEquals(SessionModeId("build"), loaded.currentModeSnapshot)
                assertEquals(
                    requestsAfterPrompt,
                    llmMock.requestCount.get(),
                    "session/load must replay without calling the LLM",
                )
                // Since acp 0.34.0 the agent replays from `AgentSession.replayHistory`,
                // which the SDK runs before the load response (spec MUST; was issue #59):
                // the updates must already be delivered when the call returns.
                val userChunks = loadOps.notifications.filterIsInstance<SessionUpdate.UserMessageChunk>()
                assertEquals(1, userChunks.size, "replay must arrive before the load response")
                assertEquals("Say hello", (userChunks.single().content as ContentBlock.Text).text)
                val agentText = loadOps.notifications.filterIsInstance<SessionUpdate.AgentMessageChunk>()
                    .mapNotNull { (it.content as? ContentBlock.Text)?.text }
                    .joinToString("")
                assertTrue(agentText.contains("phase4 done"), "expected replayed agent text, got '$agentText'")
                // Raw-wire pin of the spec MUST (issue #59): every replayed session/update
                // for this session must precede the session/load response line, not follow it.
                assertReplayPrecedesLoadResponse(second, sessionId)
                println("[ok] session/load replays user + agent chunks before the response (wire order), mode=build")

                val continuation = collectPrompt(loaded, listOf(ContentBlock.Text("Continue")))
                assertEndTurn(continuation)
                // The restored title was already delivered by session/load, so the
                // loaded session must not re-announce it (issue #73).
                assertTrue(
                    continuation.filterIsInstance<Event.SessionUpdateEvent>()
                        .none { it.update is SessionUpdate.SessionInfoUpdate },
                    "a loaded session must not re-announce its restored title",
                )
                assertTrue(
                    llmMock.requestCount.get() > requestsAfterPrompt,
                    "the continuation prompt on the loaded session must reach the LLM",
                )
                println("[ok] prompt on loaded session (history continuity)")
            } finally {
                second.close()
            }
            val requestsAfterContinuation = llmMock.requestCount.get()

            val third = connect()
            try {
                third.client.initialize(testClientInfo())
                // Before the id is open in this client: the agent refuses the cwd mismatch.
                assertFailsWith<AcpExpectedError>("cwd mismatch must fail") {
                    third.client.loadSession(
                        sessionId,
                        SessionCreationParameters(cwd = projectDir.parent.toString(), mcpServers = emptyList()),
                        ClientOperationsFactory { _, _ -> TestClientOperations() },
                    )
                }
                val resumeOps = TestClientOperations()
                val resumed = third.client.resumeSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    ClientOperationsFactory { _, _ -> resumeOps },
                )
                assertEquals(SessionModeId("build"), resumed.currentModeSnapshot)
                assertEquals(
                    requestsAfterContinuation,
                    llmMock.requestCount.get(),
                    "session/resume must restore without calling the LLM",
                )
                // Resume re-advertises the /info slash command (the SDK runs
                // postInitialize after every setup response) and nothing else.
                assertTrue(
                    resumeOps.notifications.all { it is SessionUpdate.AvailableCommandsUpdate },
                    "resume must not replay history, got: ${resumeOps.notifications}",
                )
                println("[ok] session/resume restores mode without replay")

                // Since acp 0.36.0 the client refuses a second opening of an id that is
                // already open in this Client before sending anything (the agent would
                // answer -32602, but the client would not know whether the id belongs to
                // the session it holds).
                assertFailsWith<IllegalStateException>("double load must fail") {
                    third.client.loadSession(
                        sessionId,
                        SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                        ClientOperationsFactory { _, _ -> TestClientOperations() },
                    )
                }
                println("[ok] session/load rejected for cwd mismatch and already-open session")

                third.client.deleteSession(sessionId)
                assertTrue(!Files.exists(sessionsStoreDir.resolve("${sessionId.value}.json")))
                assertTrue(third.client.listSessions(projectDir.absolutePath).toList().isEmpty())
                third.client.deleteSession(sessionId)
                println("[ok] session/delete removes the record and is idempotent")

                // Deleting an *active* session (it was resumed above) must end it:
                // a later prompt is refused with the spec's -32002 instead of
                // running a turn whose persistence would be silently dropped
                // (issue #21).
                val requestsAfterDelete = llmMock.requestCount.get()
                val zombieError = assertFailsWith<JsonRpcException>("a deleted session must refuse prompts") {
                    collectPrompt(resumed, listOf(ContentBlock.Text("still there?")))
                }
                assertEquals(
                    JsonRpcErrorCode.RESOURCE_NOT_FOUND.code,
                    zombieError.code,
                    "a deleted session must answer -32002 (Resource not found)",
                )
                assertEquals(
                    requestsAfterDelete,
                    llmMock.requestCount.get(),
                    "a refused prompt on a deleted session must not reach the LLM",
                )
                assertTrue(
                    !Files.exists(sessionsStoreDir.resolve("${sessionId.value}.json")),
                    "a refused prompt must not resurrect the deleted record",
                )
                println("[ok] prompt on a deleted active session is refused with -32002 (no LLM call)")
            } finally {
                third.close()
            }

            println("[ok] load/resume/delete across restarts issued no LLM requests")
        }
    }

    /**
     * Black-box update_plan flow across two agent processes:
     *
     *   process 1: prompt with an update_plan tool-call turn -> plan update + persisted plan
     *   process 2: session/load -> replay ends with the plan update
     */
    @Test
    fun `e2e update_plan - plan update, persistence and replay`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", planMode = true)
        withE2eAgent("plan", llmMock) {
            val sessionId: SessionId
            val first = connect()
            try {
                first.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(first.client, projectDir, ops)
                sessionId = session.sessionId
                val events = collectPrompt(session, listOf(ContentBlock.Text("Plan the fix")))
                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }

                val planUpdates = updates.filterIsInstance<SessionUpdate.PlanUpdate>()
                assertEquals(1, planUpdates.size)
                val entries = planUpdates.single().entries
                assertEquals(
                    listOf("Investigate the bug", "Fix the bug"),
                    entries.map { it.content },
                )
                assertEquals(
                    listOf(PlanEntryStatus.IN_PROGRESS, PlanEntryStatus.PENDING),
                    entries.map { it.status },
                )
                println("[ok] update_plan emitted a plan update with 2 entries")

                val toolCall = updates.filterIsInstance<SessionUpdate.ToolCall>().single()
                assertEquals("update_plan", toolCall.title)
                assertEquals(ToolKind.THINK, toolCall.kind)
                assertEquals(
                    ToolCallStatus.COMPLETED,
                    updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().last().status
                )
                assertTrue(
                    ops.permissionRequests.isEmpty(),
                    "update_plan is non-mutating and must not request permission",
                )
                println("[ok] update_plan tool call (kind=think, no permission, completed)")
            } finally {
                first.close()
            }
            val requestsAfterPrompt = llmMock.requestCount.get()

            val store = SessionStore(sessionsStoreDir)
            val record = store.load(sessionId.value)
            assertNotNull(record, "expected persisted session record")
            assertEquals(2, record.plan.size)
            println("[ok] plan persisted in the session record")

            val second = connect()
            try {
                second.client.initialize(testClientInfo())
                val loadOps = TestClientOperations()
                second.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    loadOps,
                )
                // Replay arrives before the load response (issue #59), so the plan update
                // is already delivered here - no polling needed.
                assertEquals(
                    listOf("Investigate the bug", "Fix the bug"),
                    loadOps.notifications.filterIsInstance<SessionUpdate.PlanUpdate>()
                        .single().entries.map { it.content },
                )
                assertTrue(
                    // The command advertisement may follow the replay (postInitialize
                    // runs after the response); the last *replayed* update is the plan.
                    loadOps.notifications.last { it !is SessionUpdate.AvailableCommandsUpdate }
                            is SessionUpdate.PlanUpdate,
                    "the plan update must be replayed after the history",
                )
                val replayedResultUpdates = loadOps.notifications.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                assertEquals(1, replayedResultUpdates.size)
                assertEquals(
                    ToolCallStatus.COMPLETED,
                    replayedResultUpdates.single().status,
                    "a successful tool call must replay as COMPLETED",
                )
                println("[ok] session/load replays the persisted plan and the completed tool call")
            } finally {
                second.close()
            }

            assertEquals(
                requestsAfterPrompt,
                llmMock.requestCount.get(),
                "session/load replay must not call the LLM",
            )
            println("[ok] load/replay issued no LLM requests")
        }
    }

    /**
     * Black-box denied tool calls across two agent processes:
     *
     *   process 1 (plan mode, rejecting permission client): one prompt whose
     *     first LLM iteration calls read_file out-of-project (permission prompt
     *     -> reject -> FAILED) and whose second iteration calls an unknown tool
     *     (refused -> FAILED); the third iteration ends the turn with text.
     *   process 2: session/load -> replay must render both as FAILED (not COMPLETED)
     */
    @Test
    fun `e2e denied and unknown tool calls replay as FAILED after load`() = runBlocking {
        val llmMock = MockOpenAiServer(
            "unused",
            toolCalls = listOf(
                MockToolCall(
                    "read_file",
                    buildJsonObject { put("path", JsonPrimitive("/etc/acp-agent-does-not-exist")) },
                ),
                MockToolCall("no_such_tool", buildJsonObject { }),
            ),
        )
        withE2eAgent("denied-replay", llmMock) {
            val sessionId: SessionId
            val first = connect()
            try {
                first.client.initialize(testClientInfo())
                val ops = RejectingClientOperations()
                val session = newSession(first.client, projectDir, ops)
                sessionId = session.sessionId

                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the config")))
                assertEndTurn(events)
                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val resultUpdates = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .associateBy { it.toolCallId.value }

                val deniedResult = resultUpdates.getValue("call_read_file")
                assertEquals(ToolCallStatus.FAILED, deniedResult.status)
                assertTrue(
                    deniedResult.rawOutput.toString().contains("Permission denied"),
                    "expected the permission denial, got: ${deniedResult.rawOutput}",
                )
                assertEquals(1, ops.permissionRequests.size, "the out-of-project read must ask permission")
                println("[ok] out-of-project read denied live (FAILED, no execution)")

                val unknownResult = resultUpdates.getValue("call_no_such_tool")
                assertEquals(ToolCallStatus.FAILED, unknownResult.status)
                assertTrue(
                    (unknownResult.rawOutput ?: unknownResult.content.orEmpty().firstOrNull())
                        .toString().contains("unknown tool"),
                    "expected the unknown-tool error, got: ${unknownResult.rawOutput}",
                )
                val introductions = updates.filterIsInstance<SessionUpdate.ToolCall>()
                assertEquals(
                    listOf("call_read_file"),
                    introductions.map { it.toolCallId.value },
                    "a known tool denied at permission still introduces its call live; " +
                            "an unknown tool is refused before any introduction",
                )
                println("[ok] unknown tool call refused live (FAILED, no introduction)")
            } finally {
                first.close()
            }
            val requestsAfterPrompt = llmMock.requestCount.get()

            val record = SessionStore(sessionsStoreDir).load(sessionId.value)
            assertNotNull(record)
            assertEquals(
                mapOf("call_read_file" to "failed", "call_no_such_tool" to "failed"),
                record.toolOutcomes,
                "both denied outcomes must be persisted with the record",
            )
            println("[ok] denied outcomes persisted (toolOutcomes)")

            val second = connect()
            try {
                second.client.initialize(testClientInfo())
                val loadOps = TestClientOperations()
                second.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    loadOps,
                )
                val resultUpdates = loadOps.notifications.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .associateBy { it.toolCallId.value }
                assertEquals(
                    ToolCallStatus.FAILED,
                    resultUpdates.getValue("call_read_file").status,
                    "a permission-denied call must replay as FAILED (was COMPLETED before the fix)",
                )
                assertEquals(
                    ToolCallStatus.FAILED,
                    resultUpdates.getValue("call_no_such_tool").status,
                    "an unknown-tool call must replay as FAILED",
                )
                val denialText = resultUpdates.getValue("call_read_file").content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>()
                    .mapNotNull { (it.content as? ContentBlock.Text)?.text }
                    .joinToString("\n")
                assertTrue(
                    denialText.contains("Permission denied"),
                    "the replayed update must carry the denial text, got: $denialText",
                )
                assertTrue(
                    resultUpdates.values.none { it.status == ToolCallStatus.COMPLETED },
                    "no replayed tool result may claim COMPLETED in this scenario",
                )
                println("[ok] session/load replays denied + unknown tool calls as FAILED with their denial text")
            } finally {
                second.close()
            }

            assertEquals(
                requestsAfterPrompt,
                llmMock.requestCount.get(),
                "session/load replay must not call the LLM",
            )
            println("[ok] load/replay issued no LLM requests")
        }
    }

    /**
     * Black-box liveness marking in `session/list` (issue #27): two sessions
     * open in one process, one closed -> both stay listed, only the open one
     * carries the `_meta` marker, and the closed id can be loaded again.
     */
    @Test
    fun `e2e session list marks only the open sessions and closing frees the id`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("liveness", llmMock) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val first = newSession(connection.client, projectDir, TestClientOperations())
                collectPrompt(first, listOf(ContentBlock.Text("First session"))).also { assertEndTurn(it) }
                val second = newSession(connection.client, projectDir, TestClientOperations())
                collectPrompt(second, listOf(ContentBlock.Text("Second session"))).also { assertEndTurn(it) }

                suspend fun markersById() = connection.client.listSessions(projectDir.absolutePath)
                    .toList()
                    .associate { it.sessionId to it._meta }

                val openMarkers = markersById()
                assertEquals(
                    setOf(first.sessionId, second.sessionId),
                    openMarkers.keys,
                    "both open sessions must stay listed",
                )
                assertTrue(
                    openMarkers.values.all { it == ACTIVE_SESSION_META },
                    "every session open in this process must carry the marker, got $openMarkers",
                )
                println("[ok] session/list marks both open sessions")

                second.close()

                val afterClose = markersById()
                assertEquals(ACTIVE_SESSION_META, afterClose.getValue(first.sessionId))
                assertNull(
                    afterClose.getValue(second.sessionId),
                    "a closed session must not stay marked open",
                )
                // The closed session is not open any more, so its id is loadable again.
                connection.client.loadSession(
                    second.sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    TestClientOperations(),
                )
                println("[ok] closing a session clears its marker and frees the id for session/load")
            } finally {
                connection.close()
            }
        }
    }

    /**
     * The session cwd is the workspace of every tool and of every stdio MCP
     * child, so `session/new` refuses a cwd that does not name an existing
     * directory instead of producing a session that fails per call (issue #74).
     */
    @Test
    fun `e2e session creation refuses a cwd that is not an existing directory`() = runBlocking {
        withE2eAgent("cwd-gate", { MockOpenAiServer("unused", textOnly = true) }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val notADirectory = projectDir.resolve("marker.txt").also { it.writeText("not a directory") }
                for (cwd in listOf(projectDir.resolve("does-not-exist").absolutePath, notADirectory.absolutePath)) {
                    val error = assertFailsWith<AcpExpectedError>("cwd '$cwd' must be refused") {
                        connection.client.newSession(
                            SessionCreationParameters(cwd = cwd, mcpServers = emptyList()),
                            ClientOperationsFactory { _, _ -> TestClientOperations() },
                        )
                    }
                    assertTrue(
                        error.message.orEmpty().contains("cwd"),
                        "the refusal must name the cwd, got: ${error.message}",
                    )
                }
                assertTrue(
                    connection.client.listSessions().toList().isEmpty(),
                    "a refused cwd must not leave a session record",
                )
                println("[ok] an unusable session cwd is refused with invalid params")
            } finally {
                connection.close()
            }
        }
    }

    /**
     * Pins the idempotent `session/close` shape: an id this process never minted and an
     * already closed id both succeed with an empty response (the SDK answers both without
     * calling into the agent), instead of failing with `-32602`.
     */
    @Test
    fun `e2e session close is idempotent for unknown and already closed ids`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("close-idempotent", llmMock) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val unknownId = SessionId("sess_0000000000000000")
                assertEquals(
                    CloseSessionResponse(),
                    connection.client.protocol.sendRequest(
                        AcpMethod.AgentMethods.V1.SessionClose,
                        CloseSessionRequest(unknownId),
                    ),
                )
                assertTrue(
                    !Files.exists(sessionsStoreDir.resolve("${unknownId.value}.json")),
                    "closing an unknown id must not create a record",
                )
                val session = newSession(connection.client, projectDir, TestClientOperations())
                // A session is only persisted once it has a user message; prompt first so a
                // record exists whose stability the repeated close can be checked against.
                assertEndTurn(collectPrompt(session, listOf(ContentBlock.Text("Say hello"))))
                session.close()
                val recordFile = sessionsStoreDir.resolve("${session.sessionId.value}.json")
                val recordAfterClose = Files.readString(recordFile)
                assertEquals(
                    CloseSessionResponse(),
                    connection.client.protocol.sendRequest(
                        AcpMethod.AgentMethods.V1.SessionClose,
                        CloseSessionRequest(session.sessionId),
                    ),
                )
                assertEquals(
                    recordAfterClose,
                    Files.readString(recordFile),
                    "closing an already closed id must not change its record",
                )
                println("[ok] session/close is idempotent for unknown and already closed ids")
            } finally {
                connection.close()
            }
        }
    }

    /**
     * Pins the spec MUST on the raw wire (issue #59): for the `session/load` the
     * agent answered last on [connection], every `session/update` notification of
     * [sessionId] must appear *before* the response line carrying the `session/load`
     * result - not after it (the deviation the SDK's `postInitialize()` hook forced
     * before `acp` 0.34.0).
     */
    private fun assertReplayPrecedesLoadResponse(connection: AgentConnection, sessionId: SessionId) {
        val lines = connection.wireLines.toList()
        val loadResponseIndex = lines.indexOfLast { line ->
            line.contains("\"id\"") &&
                    line.contains("\"result\"") &&
                    !line.contains("\"sessionUpdate\"") &&
                    isLoadResponse(line)
        }
        assertTrue(loadResponseIndex >= 0, "no session/load response found on the wire")
        val replayIndexes = lines.withIndex()
            .filter { (_, line) -> line.contains("\"sessionUpdate\"") && line.contains(sessionId.value) }
            .map { it.index }
        assertTrue(replayIndexes.isNotEmpty(), "no replayed session/update found on the wire")
        assertTrue(
            replayIndexes.all { it < loadResponseIndex },
            "every replayed session/update must precede the session/load response " +
                    "(replay=$replayIndexes, response=$loadResponseIndex)",
        )
        println("[wire ok] ${replayIndexes.size} replayed updates all precede the load response")
    }

    private fun isLoadResponse(line: String): Boolean =
        line.contains("\"configOptions\"") || line.contains("\"modes\"")
}
