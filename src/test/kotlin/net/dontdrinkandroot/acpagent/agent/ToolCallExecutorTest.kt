package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.*
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.*
import java.nio.file.Files
import kotlin.test.*

/** Collects emitted events for assertions. */
private class RecordingEmitter : FlowCollector<Event> {
    val events = mutableListOf<Event>()
    override suspend fun emit(value: Event) {
        events += value
    }
}

/** Client whose permission prompt always resolves to the given option id. */
private class SelectingClient(private val optionId: String = "allow_once") : ClientSessionOperations {
    val permissionRequests = mutableListOf<SessionUpdate.ToolCallUpdate>()
    val permissionMetas = mutableListOf<JsonElement?>()
    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        permissionRequests += toolCall
        permissionMetas += _meta
        return RequestPermissionResponse(RequestPermissionOutcome.Selected(PermissionOptionId(optionId)))
    }

    override suspend fun notify(event: SessionEvent) = Unit
}

@Pins("agent-turn", "A third raw-identical tool call with an identical result is refused")
@Pins("command-execution", "bash exists only in bash mode and always asks")
@Pins("permissions", "Permanent decisions are per tool and per session")
@Pins("permissions", "The mode gate runs before permission and execution")
@Pins("permissions", "The permission prompt offers the four standard options")
@Pins("permissions", "Tools without a path use their kind to decide")
@Pins("session-lifecycle", "The record is persisted at every durable point")
@Pins("tool-call-presentation", "A tool call is announced before it runs")
@Pins("tool-call-presentation", "Completion reports status and the result text")
@Pins("tool-call-presentation", "The plain result travels as rawOutput")
@Pins("air-extensions", "Permission requests carry the Air presentation record")
@Pins("air-extensions", "MCP tool calls are marked for Air")
@Pins("command-output-streaming", "A command call announces its terminal")
@Pins("command-output-streaming", "Output streams while the command runs")
@Pins("command-output-streaming", "The terminal closes with its exit code")
@Pins("command-output-streaming", "A call that never starts reports its refusal in content")
@Pins("command-output-streaming", "The terminal channel changes presentation only")
class ToolCallExecutorTest {

    private open class RecordingTool(
        override val name: String,
        override val mutating: Boolean,
    ) : AgentTool {
        override val description = "test tool"
        override val parameters: JsonObject = buildJsonObject { }
        override val kind: ToolKind = ToolKind.OTHER
        var executed = false
        var executedCount = 0
        override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
            executed = true
            executedCount++
            return ToolResult("done")
        }
    }

    private class PathTool(name: String, mutating: Boolean) : RecordingTool(name, mutating) {
        override val modes: List<SessionModeId> = emptyList()
        override fun targetPath(arguments: JsonObject): String? = arguments["path"]?.jsonPrimitive?.content
    }

    private fun state(restored: SessionRecord? = null) = SessionState(
        sessionId = SessionId("sess_tooltest000001"),
        cwd = "/project",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
        restored = restored,
        sessionStore = null,
        closeResources = {},
    )

    private fun toolContext(
        client: ClientSessionOperations? = null,
        capabilities: ClientCapabilities = ClientCapabilities(),
    ) = ToolContext(
        cwd = "/project",
        client = client,
        clientCapabilities = capabilities,
        sessionId = SessionId("sess_tooltest000001"),
        fileExclusions = net.dontdrinkandroot.acpagent.tools.testExclusions("/project"),
        commandRunner = net.dontdrinkandroot.acpagent.tools.DirectCommandRunner("/project", 600),
    )

    /** A client that declared a terminal channel in `initialize` (`terminal_output_delta` or `terminal_output`). */
    private fun channelCapabilities(key: String): ClientCapabilities =
        ClientCapabilities(_meta = buildJsonObject { put(key, true) })

    private suspend fun execute(
        executor: ToolCallExecutor,
        emitter: RecordingEmitter,
        call: StreamToolCall,
        mode: SessionModeId = SessionModeId("build"),
        client: ClientSessionOperations? = null,
        capabilities: ClientCapabilities = ClientCapabilities(),
    ) {
        executor.execute(mode, toolContext(client, capabilities), emitter, call)
    }

    private fun toolCallUpdates(emitter: RecordingEmitter): List<SessionUpdate.ToolCallUpdate> =
        emitter.events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.ToolCallUpdate>()

    private fun toolCalls(emitter: RecordingEmitter): List<SessionUpdate.ToolCall> =
        emitter.events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.ToolCall>()

    /** An MCP-backed tool as the executor sees it: mutating, no path target, server identity. */
    private class McpLikeTool(name: String = "mcp_read") : RecordingTool(name, mutating = true) {
        override val mcpIdentity = McpToolIdentity("notes", "read_notes")
    }

    /**
     * A command-tool double (`bash`/`run` shape): reports its chunks and exit through the sink
     * bound on the context; a call that never starts leaves the sink untouched and returns its
     * refusal text.
     */
    private class CommandTool(
        name: String = "bash",
        private val started: Boolean = true,
        private val chunks: List<String> = emptyList(),
        private val exitCode: Int? = 0,
        private val result: ToolResult = ToolResult("streamed result"),
        private val failure: Throwable? = null,
        override val modes: List<SessionModeId> = emptyList(),
    ) : RecordingTool(name, mutating = true) {
        override val kind: ToolKind = ToolKind.EXECUTE
        override val isCommandTool: Boolean = true

        override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
            executed = true
            executedCount++
            val sink = context.commandOutput
            if (sink != null && started) {
                sink.markStarted()
                chunks.forEach { sink.output(it) }
            }
            failure?.let { throw it }
            if (sink != null && started) sink.markExited(exitCode)
            return result
        }
    }

    @Test
    fun `every diff of a tool result reaches the completed update as its own diff block`() = runBlocking {
        // Issue #56: delete_directory/move_* produce one diff per affected
        // file - all of them must reach the wire, in result order.
        val tool = object : RecordingTool("multidiff", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
                ToolResult(
                    "done",
                    diffs = listOf(
                        ToolResultDiff("/project/a.txt", "", "old-a"),
                        ToolResultDiff("/project/b.txt", "new-b", null),
                    ),
                )
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        execute(executor, emitter, StreamToolCall("call_1", "multidiff", "{}"))

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.COMPLETED, update.status)
        assertEquals(
            listOf(
                ToolCallContent.Diff("/project/a.txt", "", "old-a"),
                ToolCallContent.Diff("/project/b.txt", "new-b", null),
            ),
            update.content.orEmpty().filterIsInstance<ToolCallContent.Diff>(),
        )
    }

    @Test
    fun `disabled tool is refused before execution and does not reach history`() = runBlocking {
        val gated = object : RecordingTool("gated", false) {
            override val modes: List<SessionModeId> = listOf(SessionModeId("bash"))
        }
        val registry = ToolRegistry().apply { register(gated) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "gated", "{}"), SessionModeId("build"))

        assertEquals(false, gated.executed)
        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertEquals("Disabled in current mode", update.title)
        // The disabled tool result is recorded for the model and nothing else
        // is appended by the execution (no seed message: mode messages are
        // written at prompt start only, issue #36).
        val historyAfter = state.historySnapshot
        assertTrue(
            historyAfter.last() is HistoryItem.ToolOutput,
            "the denied tool result must be the last history entry",
        )
        assertEquals(
            1, historyAfter.size,
            "history: denied tool result only; nothing else appended",
        )
    }

    @Test
    fun `executed and denied calls record their terminal outcome`() = runBlocking {
        val okTool = PathTool("write", mutating = true)
        val failTool = object : RecordingTool("boom", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
                ToolResult("it broke", true)
        }
        val registry = ToolRegistry().apply {
            register(okTool)
            register(failTool)
        }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_ok", "write", """{"path":"/project/a.txt"}"""))
        execute(executor, emitter, StreamToolCall("call_2", "boom", "{}"))
        execute(executor, emitter, StreamToolCall("call_3", "no_such_tool", "{}"), SessionModeId("build"))

        val expected = mapOf(
            "call_ok" to TOOL_OUTCOME_COMPLETED,
            "call_2" to TOOL_OUTCOME_FAILED,
            "call_3" to TOOL_OUTCOME_FAILED,
        )
        assertEquals(expected, state.replaySnapshot().third)
        assertEquals(
            expected,
            state.buildRecord().toolOutcomes,
            "the outcomes must reach the persisted record",
        )
    }

    @Test
    fun `every executed or denied tool call persists the record immediately`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-executor-persist")
        val store = SessionStore(storeDir)
        val sessionId = SessionId("sess_0123456789abcdef")
        val state = SessionState(
            sessionId = sessionId,
            cwd = "/project",
            toolRegistry = ToolRegistry(),
            config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
            restored = null,
            sessionStore = store,
            closeResources = {},
        )
        // A tool call only happens inside a turn: the session already has its user message.
        state.appendToHistory(userMessageItem("go"))
        val tool = PathTool("write", mutating = true)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "write", """{"path":"/project/a.txt"}"""))
        execute(executor, emitter, StreamToolCall("call_2", "unknown_tool", "{}"))

        val record = store.load(sessionId.value)
        assertNotNull(record, "each tool call must have persisted the record")
        assertEquals(
            mapOf("call_1" to TOOL_OUTCOME_COMPLETED, "call_2" to TOOL_OUTCOME_FAILED),
            record.toolOutcomes,
            "the persisted record already carries the second call's outcome",
        )
        storeDir.toFile().deleteRecursively()
        Unit
    }

    @Test
    fun `in-project mutating tool executes without a permission prompt`() = runBlocking {
        val tool = PathTool("write", mutating = true)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "write", """{"path":"/project/a.txt"}"""))

        assertEquals(true, tool.executed)
        assertTrue(toolCallUpdates(emitter).any { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `out-of-project target prompts and executes when allowed`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(true, tool.executed)
        assertEquals(1, client.permissionRequests.size, "out-of-project reads must ask permission")
        assertTrue(toolCallUpdates(emitter).any { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `allow_always grants the tool so the second call runs without another prompt`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        val client = SelectingClient("allow_always")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)
        execute(executor, emitter, StreamToolCall("call_2", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(2, tool.executedCount, "the second call must execute under the permanent grant")
        assertEquals(1, client.permissionRequests.size, "allow_always must spare every later call the prompt")
        assertEquals(
            true,
            state.permanentPermissions["read"],
            "allow_always must arm the permanent grant for the tool",
        )
    }

    @Test
    fun `reject_always refuses the second call without another prompt or execution`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        val client = SelectingClient("reject_always")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)
        execute(executor, emitter, StreamToolCall("call_2", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(0, tool.executedCount, "a permanently rejected tool must never execute")
        assertEquals(1, client.permissionRequests.size, "reject_always must spare every later call the prompt")
        assertEquals(
            false,
            state.permanentPermissions["read"],
            "reject_always must arm the permanent refusal for the tool",
        )
        val updates = toolCallUpdates(emitter)
        assertEquals(2, updates.size, "both calls must surface a failed update")
        assertTrue(updates.all { it.status == ToolCallStatus.FAILED })
        val secondMessage =
            (updates.last().content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content
                    as ContentBlock.Text).text
        assertTrue(secondMessage.contains("Permission denied"), "the second call must be refused as denied")
    }

    @Test
    fun `an unknown permission option id is treated as a denial`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        // Deliberately allow-shaped: the decision must follow the offered option
        // kinds, not the id spelling.
        val client = SelectingClient("allow_forever")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(0, tool.executedCount, "an option id we never offered must not allow the call")
        assertTrue(
            state.permanentPermissions.isEmpty(),
            "an unknown option id must not arm a permanent grant",
        )
        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.FAILED, update.status)
    }

    @Test
    fun `allow_once does not arm the permanent grant so the second call prompts again`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        val client = SelectingClient("allow_once")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)
        execute(executor, emitter, StreamToolCall("call_2", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(2, tool.executedCount, "both calls were allowed and must execute")
        assertEquals(2, client.permissionRequests.size, "without a permanent grant every call must ask again")
        assertTrue(
            state.permanentPermissions.isEmpty(),
            "allow_once is a one-shot decision and must leave the permanent map untouched",
        )
    }

    @Test
    fun `permanent permissions are session-memory only and do not survive a restore`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val live = state()
        val executor = ToolCallExecutor(registry, live)
        val emitter = RecordingEmitter()
        val client = SelectingClient("allow_always")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)
        assertEquals(true, live.permanentPermissions["read"])

        val restored = state(restored = live.buildRecord())

        // Deliberate current semantics, pinned for issue #3's redesign: unlike
        // mode/model/reasoning, permanent permissions are not part of the
        // record and evaporate on restart. A behavior change must update this
        // pin deliberately.
        assertTrue(
            restored.permanentPermissions.isEmpty(),
            "a session restored from its record must start without permanent grants",
        )
    }

    @Test
    fun `mutating tool without a client executes (fail-open like the original shouldAllow)`() = runBlocking {
        val tool = RecordingTool("bash", mutating = true)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "bash", "{}"))

        assertEquals(true, tool.executed, "no client means no permission prompt and the call is allowed")
        assertTrue(toolCallUpdates(emitter).any { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `the tool receives exactly the arguments the permission flow saw`() = runBlocking {
        val received = mutableListOf<JsonObject>()
        val tool = object : RecordingTool("capture", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                received += arguments
                return ToolResult("done")
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", """{"path":"/project/a.txt","n":2}"""))

        // The executor parses once: the object handed to the tool is the same
        // one the title, locations and permission decision consumed (the
        // permission identity "the touched file is the approved file" must not
        // depend on a second parse agreeing by chance).
        assertEquals(
            listOf<JsonObject>(buildJsonObject {
                put("path", kotlinx.serialization.json.JsonPrimitive("/project/a.txt"))
                put("n", kotlinx.serialization.json.JsonPrimitive(2))
            }),
            received,
        )
    }

    @Test
    fun `malformed arguments degrade to the wrapped form the tool receives`() = runBlocking {
        val received = mutableListOf<JsonObject>()
        val tool = object : RecordingTool("capture", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                received += arguments
                return ToolResult("done")
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", "not json"))

        assertEquals(
            "not json",
            received.single()["arguments"]?.jsonPrimitive?.content,
            "malformed arguments must degrade to {\"arguments\": \"<raw>\"}",
        )
    }

    @Test
    fun `the same executor serves calls with different modes independently`() = runBlocking {
        val gated = object : RecordingTool("gated", false) {
            override val modes: List<SessionModeId> = listOf(SessionModeId("bash"))
        }
        val registry = ToolRegistry().apply { register(gated) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val photoBuild = RecordingEmitter()
        val emitterBash = RecordingEmitter()

        // First call in build mode: gated tool is refused.
        execute(executor, photoBuild, StreamToolCall("call_1", "gated", "{}"), SessionModeId("build"))
        assertTrue(toolCallUpdates(photoBuild).any { it.status == ToolCallStatus.FAILED })

        // Second call on the same executor in bash mode: the same tool must run,
        // proving no per-call mode/client is leaking across executions.
        execute(executor, emitterBash, StreamToolCall("call_2", "gated", "{}"), SessionModeId("bash"))
        assertEquals(true, gated.executed, "second call must execute independently of the first mode")
        assertTrue(toolCallUpdates(emitterBash).any { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `third identical call with the same result is refused without execution`() = runBlocking {
        val tool = RecordingTool("capture", false)
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()
        val args = """{"path": "a.txt", "limit": 115}"""

        execute(executor, emitter, StreamToolCall("call_1", "capture", args))
        execute(executor, emitter, StreamToolCall("call_2", "capture", args))
        execute(executor, emitter, StreamToolCall("call_3", "capture", args))

        assertEquals(2, tool.executedCount, "a single identical repeat may reveal new results and must execute")
        val update = toolCallUpdates(emitter).last()
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertEquals("Repeated tool call", update.title)
        val message = (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content
                as ContentBlock.Text).text
        assertTrue(message.contains("capture"), "the refusal must name the tool")
        assertTrue(message.contains(args), "the refusal must carry the raw arguments")
        assertEquals(
            setOf("call_1", "call_2"),
            state.replaySnapshot().third.filterValues { it == TOOL_OUTCOME_COMPLETED }.keys,
            "the two executed identical calls completed with the same result",
        )
        assertEquals(
            TOOL_OUTCOME_FAILED,
            state.replaySnapshot().third["call_3"],
            "the refused third call must be recorded as failed",
        )
        val historyAfter = state.historySnapshot
        assertEquals(3, historyAfter.size, "history: three tool results (two completed + refused)")
        assertTrue(historyAfter.last() is HistoryItem.ToolOutput)
        val refusedResult = historyAfter.last() as HistoryItem.ToolOutput
        assertEquals("call_3", refusedResult.callId)
        assertTrue(
            refusedResult.output.contains(args),
            "the history error must carry the raw arguments so the model sees what repeated",
        )
    }

    @Test
    fun `identical call whose result changed is not refused`() = runBlocking {
        val tool = object : RecordingTool("capture", false) {
            var results = 0
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                super.execute(arguments, context)
                results++
                return ToolResult("result-$results")
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val args = """{"path": "a.txt", "limit": 115}"""

        execute(executor, emitter, StreamToolCall("call_1", "capture", args))
        execute(executor, emitter, StreamToolCall("call_2", "capture", args))
        execute(executor, emitter, StreamToolCall("call_3", "capture", args))

        assertEquals(3, tool.executedCount, "a changed result breaks the repetition - the call may reveal new output")
        assertTrue(toolCallUpdates(emitter).none { it.status == ToolCallStatus.FAILED })
    }

    @Test
    fun `two identical results in a row re-arm the guard for the next identical call`() = runBlocking {
        val tool = object : RecordingTool("capture", false) {
            var results = 0
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                super.execute(arguments, context)
                results++
                // Changed once (r1 -> r2), then identical again (r2 -> r2).
                return ToolResult(if (results == 1) "result-1" else "result-2")
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val args = """{"path": "a.txt", "limit": 115}"""

        execute(executor, emitter, StreamToolCall("call_1", "capture", args))
        execute(executor, emitter, StreamToolCall("call_2", "capture", args))
        execute(executor, emitter, StreamToolCall("call_3", "capture", args))
        execute(executor, emitter, StreamToolCall("call_4", "capture", args))

        assertEquals(3, tool.executedCount, "the call after two identical results in a row must be refused")
        val refused = toolCallUpdates(emitter).last()
        assertEquals(ToolCallStatus.FAILED, refused.status)
        assertEquals("Repeated tool call", refused.title)
    }

    @Test
    fun `reformatted arguments of the same call are not refused`() = runBlocking {
        val tool = RecordingTool("capture", false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", """{"path": "a.txt", "limit": 115}"""))
        execute(executor, emitter, StreamToolCall("call_2", "capture", """{"limit":115,"path":"a.txt"}"""))

        assertEquals(2, tool.executedCount, "a formatting variant must never count as the same call")
        assertTrue(toolCallUpdates(emitter).any { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `an intervening different call resets the repeat guard`() = runBlocking {
        val tool = RecordingTool("capture", false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", "{}"))
        execute(executor, emitter, StreamToolCall("call_2", "capture", """{"k": 1}"""))
        execute(executor, emitter, StreamToolCall("call_3", "capture", "{}"))

        assertEquals(3, tool.executedCount, "the call in between must reset the guard")
        assertTrue(toolCallUpdates(emitter).all { it.status == ToolCallStatus.COMPLETED })
    }

    @Test
    fun `repeating a call that was denied does not refuse it`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val denyingClient = object : ClientSessionOperations {
            val requests = mutableListOf<SessionUpdate.ToolCallUpdate>()
            override suspend fun requestPermissions(
                toolCall: SessionUpdate.ToolCallUpdate,
                permissions: List<PermissionOption>,
                _meta: JsonElement?,
            ): RequestPermissionResponse {
                requests += toolCall
                return RequestPermissionResponse(RequestPermissionOutcome.Selected(PermissionOptionId("reject_once")))
            }

            override suspend fun notify(event: SessionEvent) = Unit
        }

        execute(
            executor,
            emitter,
            StreamToolCall("call_1", "read", """{"path": "/etc/passwd"}"""),
            client = denyingClient
        )
        execute(
            executor,
            emitter,
            StreamToolCall("call_2", "read", """{"path": "/etc/passwd"}"""),
            client = denyingClient
        )

        assertEquals(2, denyingClient.requests.size, "the repeated call must ask for permission again")
        assertEquals(0, tool.executedCount, "both calls were denied, so neither executed")
    }

    @Test
    fun `a media result carries its image blocks on the completed update and in the history`() = runBlocking {
        val tool = object : RecordingTool("snapshot", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
                ToolResult("Image /project/x.png: 10x10", media = listOf(ToolMedia.Image("AAAA", "image/png")))
        }
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "snapshot", "{}"))

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.COMPLETED, update.status)
        val contents = update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals("Image /project/x.png: 10x10", (contents[0] as ContentBlock.Text).text)
        val image = contents[1] as ContentBlock.Image
        assertEquals("AAAA", image.data)
        assertEquals("image/png", image.mimeType)
        assertEquals(
            "Image /project/x.png: 10x10",
            (update.rawOutput as kotlinx.serialization.json.JsonPrimitive).content
        )
        val history = state.historySnapshot.last() as HistoryItem.ToolOutput
        assertEquals(listOf<ToolMedia>(ToolMedia.Image("AAAA", "image/png")), history.media)
    }

    @Test
    fun `a natively delivered pdf carries a resource link and no file bytes`() = runBlocking {
        val tool = object : RecordingTool("read_pdf", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
                ToolResult(
                    "PDF /project/doc.pdf: 1 page(s)",
                    media = listOf(ToolMedia.File("/project/doc.pdf", "application/pdf", "AAAA")),
                )
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "read_pdf", "{}"))

        val contents = toolCallUpdates(emitter).single().content.orEmpty()
            .filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals(2, contents.size, "text plus the link, never the base64 bytes")
        val link = contents[1] as ContentBlock.ResourceLink
        assertEquals("doc.pdf", link.name)
        assertEquals("file:///project/doc.pdf", link.uri)
        assertEquals("application/pdf", link.mimeType)
    }

    @Test
    fun `images stay within the display budget and the omitted count is named`() = runBlocking {
        val threeMiB = "A".repeat(3 shl 20)
        val tool = object : RecordingTool("snapshot", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
                ToolResult(
                    "two frames",
                    media = listOf(
                        ToolMedia.Image(threeMiB, "image/png"),
                        ToolMedia.Image(threeMiB, "image/png"),
                    ),
                )
        }
        val registry = ToolRegistry().apply { register(tool) }
        val state = state()
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "snapshot", "{}"))

        val contents = toolCallUpdates(emitter).single().content.orEmpty()
            .filterIsInstance<ToolCallContent.Content>().map { it.content }
        assertEquals(3, contents.size, "text, the fitting image and the omission note")
        assertIs<ContentBlock.Text>(contents[0])
        assertIs<ContentBlock.Image>(contents[1])
        val note = contents[2] as ContentBlock.Text
        assertEquals("1 further image(s) not shown: display budget exceeded", note.text)
        assertEquals(
            2,
            (state.historySnapshot.last() as HistoryItem.ToolOutput).media.size,
            "the model channel and the record keep both images",
        )
    }

    @Test
    fun `a changed image resets the repeat guard`() = runBlocking {
        var frames = 0
        val tool = object : RecordingTool("snapshot", false) {
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                super.execute(arguments, context)
                frames++
                val pixels = if (frames == 1) "AAAA" else "BBBB"
                return ToolResult("frame", media = listOf(ToolMedia.Image(pixels, "image/png")))
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "snapshot", "{}"))
        execute(executor, emitter, StreamToolCall("call_2", "snapshot", "{}"))
        execute(executor, emitter, StreamToolCall("call_3", "snapshot", "{}"))
        execute(executor, emitter, StreamToolCall("call_4", "snapshot", "{}"))

        assertEquals(
            3,
            tool.executedCount,
            "the same text with different pixels is a changed result: the streak resets and the third call executes",
        )
        val refused = toolCallUpdates(emitter).last()
        assertEquals(
            ToolCallStatus.FAILED,
            refused.status,
            "after two identical BB.. frames the fourth call is refused"
        )
        assertEquals("Repeated tool call", refused.title)
    }

    @Test
    fun `an Air permission request carries the announced title as heading and a reason for a path prompt`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        val announcedTitle = toolCalls(emitter).single().title
        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("permission", buildJsonObject {
                            put("version", 1)
                            put("title", announcedTitle)
                            put("description", "The path lies outside the session directory and the configured directories.")
                        })
                    })
                })
            },
            client.permissionMetas.single(),
        )
    }

    @Test
    fun `an Air command prompt carries the heading and no reason`() = runBlocking {
        val tool = RecordingTool("bash", mutating = true)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "bash", "{}"), client = client)

        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("permission", buildJsonObject {
                            put("version", 1)
                            put("title", "bash")
                        })
                    })
                })
            },
            client.permissionMetas.single(),
        )
    }

    @Test
    fun `a non-Air permission request carries no Air meta`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertNull(client.permissionMetas.single())
    }

    @Test
    fun `the Air presentation record leaves the decision to the option kind`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()
        val client = SelectingClient("reject_once")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(0, tool.executedCount, "the decision must follow the option kind, not the record")
        assertEquals(ToolCallStatus.FAILED, toolCallUpdates(emitter).single().status)
    }

    @Test
    fun `an Air MCP tool call is marked and its permission request is an MCP approval`() = runBlocking {
        val tool = McpLikeTool()
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "mcp_read", "{}"), client = client)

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
            toolCalls(emitter).single()._meta,
        )
        val permissionMeta = assertIs<JsonObject>(client.permissionMetas.single())
        assertEquals(JsonObject(mapOf("is_mcp_tool_approval" to JsonPrimitive(true))), JsonObject(permissionMeta.filterKeys { it != "jetbrains" }))
        assertEquals(
            buildJsonObject {
                put("version", 1)
                put("title", "mcp_read")
            },
            permissionMeta.getValue("jetbrains").jsonObject.getValue("air").jsonObject.getValue("permission"),
        )
    }

    @Test
    fun `a local tool carries no MCP mark for an Air client`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/project/a.txt"}"""))

        assertNull(toolCalls(emitter).single()._meta)
    }

    @Test
    fun `a non-Air client sees no MCP mark`() = runBlocking {
        val tool = McpLikeTool()
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val client = SelectingClient()

        execute(executor, emitter, StreamToolCall("call_1", "mcp_read", "{}"), client = client)

        assertNull(toolCalls(emitter).single()._meta)
        assertNull(client.permissionMetas.single())
    }

    @Test
    fun `an Air client gets the completion result once without rawOutput`() = runBlocking {
        val tool = RecordingTool("capture", false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", "{}"))

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.COMPLETED, update.status)
        assertEquals(
            "done",
            (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text).text,
        )
        assertNull(update.rawOutput, "content is the single carrier for an Air client")
    }

    @Test
    fun `a non-Air client keeps rawOutput beside content on completion`() = runBlocking {
        val tool = RecordingTool("capture", false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "capture", "{}"))

        assertEquals(JsonPrimitive("done"), toolCallUpdates(emitter).single().rawOutput)
    }

    @Test
    fun `an Air permission denial carries no rawOutput`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state(), airClient = AirClient(emptySet()))
        val emitter = RecordingEmitter()
        val client = SelectingClient("reject_once")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertEquals(
            "Permission denied for tool read",
            (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text).text,
        )
        assertNull(update.rawOutput, "content is the single carrier for an Air client")
    }

    @Test
    fun `a non-Air permission denial keeps rawOutput`() = runBlocking {
        val tool = PathTool("read", mutating = false)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val client = SelectingClient("reject_once")

        execute(executor, emitter, StreamToolCall("call_1", "read", """{"path":"/etc/passwd"}"""), client = client)

        assertEquals(JsonPrimitive("Permission denied for tool read"), toolCallUpdates(emitter).single().rawOutput)
    }

    @Test
    fun `a command call on a channel client announces its terminal and closes with the exit code`() = runBlocking {
        val tool = CommandTool(chunks = listOf("line1\n", "line2\n"), exitCode = 0)
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val capabilities = channelCapabilities("terminal_output_delta")

        execute(executor, emitter, StreamToolCall("call_1", "bash", "{}"), capabilities = capabilities)

        val announcement = toolCalls(emitter).single()
        assertEquals(listOf(ToolCallContent.Terminal("call_1")), announcement.content)
        assertEquals(terminalInfoMeta(ToolCallId("call_1"), "/project"), announcement._meta)
        val updates = toolCallUpdates(emitter)
        assertEquals(3, updates.size, "two chunks and the closing update")
        assertEquals(terminalOutputMeta(TerminalChannel.OUTPUT_DELTA, ToolCallId("call_1"), "line1\n"), updates[0]._meta)
        assertEquals(terminalOutputMeta(TerminalChannel.OUTPUT_DELTA, ToolCallId("call_1"), "line2\n"), updates[1]._meta)
        for (chunk in updates.take(2)) {
            assertNull(chunk.status, "a chunk is no status update")
            assertNull(chunk.content, "a chunk carries no content")
            assertNull(chunk.rawOutput, "a chunk carries no rawOutput")
            assertNull(chunk.title, "a chunk carries no title")
        }
        val closing = updates[2]
        assertEquals(ToolCallStatus.COMPLETED, closing.status)
        assertNull(closing.content, "the streamed output is not repeated in content")
        assertNull(closing.rawOutput, "the streamed output is not repeated in rawOutput")
        assertEquals(terminalExitMeta(ToolCallId("call_1"), 0), closing._meta)
    }

    @Test
    fun `the plain terminal key names the chunk meta`() = runBlocking {
        val tool = CommandTool(chunks = listOf("out\n"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output"),
        )

        val chunk = toolCallUpdates(emitter).first()
        assertEquals(terminalOutputMeta(TerminalChannel.OUTPUT, ToolCallId("call_1"), "out\n"), chunk._meta)
        assertFalse(chunk._meta.toString().contains("terminal_output_delta"), "the plain key is never mixed with the delta key")
    }

    @Test
    fun `a failed command closes the terminal with its exit code`() = runBlocking {
        val tool = CommandTool(exitCode = 3, result = ToolResult("oops", true))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        val closing = toolCallUpdates(emitter).last()
        assertEquals(ToolCallStatus.FAILED, closing.status)
        assertEquals(terminalExitMeta(ToolCallId("call_1"), 3), closing._meta)
    }

    @Test
    fun `a timed-out command closes the terminal without an exit code`() = runBlocking {
        val tool = CommandTool(
            exitCode = null,
            result = ToolResult("(command timed out after 600s and was terminated)\n", true),
        )
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        val closing = toolCallUpdates(emitter).last()
        assertEquals(ToolCallStatus.FAILED, closing.status)
        assertNull(closing.content, "a timed-out command repeats no output")
        assertEquals(terminalExitMeta(ToolCallId("call_1"), null), closing._meta)
        assertTrue(closing._meta.toString().contains("\"exit_code\":null"))
    }

    @Test
    fun `a client without a channel gets the plain announcement and keeps rawOutput`() = runBlocking {
        val tool = CommandTool(chunks = listOf("line1\n"), result = ToolResult("streamed result"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(executor, emitter, StreamToolCall("call_1", "bash", "{}"))

        val announcement = toolCalls(emitter).single()
        assertTrue(announcement.content.isEmpty(), "no terminal content without a declaration")
        assertNull(announcement._meta, "no terminal_info without a declaration")
        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.COMPLETED, update.status)
        assertNull(update._meta, "no terminal metadata without a declaration")
        assertEquals(JsonPrimitive("streamed result"), update.rawOutput)
    }

    @Test
    fun `a non-command tool opens no terminal and gets no sink on a channel client`() = runBlocking {
        val tool = object : RecordingTool("inspect", false) {
            var sawSink: Boolean? = null
            override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
                sawSink = context.commandOutput != null
                return super.execute(arguments, context)
            }
        }
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "inspect", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        assertEquals(false, tool.sawSink, "only command tools receive the live-output sink")
        val announcement = toolCalls(emitter).single()
        assertTrue(announcement.content.isEmpty())
        assertNull(announcement._meta)
        val update = toolCallUpdates(emitter).single()
        assertNull(update._meta)
        assertEquals(ToolCallStatus.COMPLETED, update.status)
    }

    @Test
    fun `a command disabled in the mode opens no terminal`() = runBlocking {
        val tool = CommandTool(modes = listOf(SessionModeId("bash")))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            mode = SessionModeId("build"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        assertEquals(false, tool.executed)
        assertTrue(toolCalls(emitter).isEmpty(), "a refused call is never announced")
        val update = toolCallUpdates(emitter).single()
        assertNull(update._meta)
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertTrue(update.content.orEmpty().isNotEmpty(), "the refusal text stays in content")
    }

    @Test
    fun `a denied command sends no chunk and no terminal_exit`() = runBlocking {
        val tool = CommandTool(chunks = listOf("chunk\n"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()
        val client = SelectingClient("reject_once")

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            client = client,
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        assertEquals(0, tool.executedCount)
        val updates = toolCallUpdates(emitter)
        assertEquals(1, updates.size, "only the denial update, no chunk and no exit")
        val denial = updates.single()
        assertEquals(ToolCallStatus.FAILED, denial.status)
        assertNull(denial._meta, "a denied call carries no terminal_exit")
        assertEquals(
            "Permission denied for tool bash",
            (denial.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text).text,
        )
    }

    @Test
    fun `a command that never starts keeps its refusal text and sends no terminal_exit`() = runBlocking {
        val tool = CommandTool(started = false, result = ToolResult("Unknown run configuration \"x\"", true))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertNull(update._meta, "no terminal_exit for a call that never started")
        assertEquals(
            "Unknown run configuration \"x\"",
            (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text).text,
        )
    }

    @Test
    fun `a command whose spawn fails keeps its error text and sends no terminal_exit`() = runBlocking {
        val tool = CommandTool(started = false, failure = java.io.IOException("Cannot run program"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        val update = toolCallUpdates(emitter).single()
        assertEquals(ToolCallStatus.FAILED, update.status)
        assertNull(update._meta, "a failed spawn carries no terminal_exit")
        assertTrue(
            (update.content.orEmpty().filterIsInstance<ToolCallContent.Content>().single().content as ContentBlock.Text)
                .text.contains("Cannot run program"),
        )
    }

    @Test
    fun `a cancelled command sends no terminal_exit`() = runBlocking {
        val tool = CommandTool(chunks = listOf("partial\n"), failure = kotlinx.coroutines.CancellationException("cancelled"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state())
        val emitter = RecordingEmitter()

        assertFailsWith<kotlinx.coroutines.CancellationException> {
            execute(
                executor, emitter, StreamToolCall("call_1", "bash", "{}"),
                capabilities = channelCapabilities("terminal_output_delta"),
            )
        }

        val updates = toolCallUpdates(emitter)
        assertEquals(1, updates.size, "only the chunk arrived, no closing update")
        assertEquals(terminalOutputMeta(TerminalChannel.OUTPUT_DELTA, ToolCallId("call_1"), "partial\n"), updates.single()._meta)
        assertTrue(updates.none { it._meta.toString().contains("terminal_exit") })
    }

    @Test
    fun `a streamed command keeps its bounded model result and the record stores no chunk`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-executor-stream")
        val store = SessionStore(storeDir)
        val sessionId = SessionId("sess_0123456789abcdef")
        val state = SessionState(
            sessionId = sessionId,
            cwd = "/project",
            toolRegistry = ToolRegistry(),
            config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
            restored = null,
            sessionStore = store,
            closeResources = {},
        )
        state.appendToHistory(userMessageItem("go"))
        val tool = CommandTool(chunks = listOf("chunk-marker-only-on-the-wire\n"), result = ToolResult("bounded result"))
        val registry = ToolRegistry().apply { register(tool) }
        val executor = ToolCallExecutor(registry, state)
        val emitter = RecordingEmitter()

        execute(
            executor, emitter, StreamToolCall("call_1", "bash", "{}"),
            capabilities = channelCapabilities("terminal_output_delta"),
        )

        val output = assertIs<HistoryItem.ToolOutput>(state.historySnapshot.last())
        assertEquals("bounded result", output.output, "the model sees the bounded result, unchanged")
        val raw = Files.readString(storeDir.resolve("${sessionId.value}.json"))
        assertTrue(raw.contains("bounded result"), "the record holds the result text")
        assertFalse(raw.contains("chunk-marker-only-on-the-wire"), "the record stores no streamed chunk")
        storeDir.toFile().deleteRecursively()
        Unit
    }
}
