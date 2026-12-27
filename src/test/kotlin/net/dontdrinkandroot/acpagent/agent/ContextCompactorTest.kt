package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.llm.*
import net.dontdrinkandroot.acpagent.llm.models.FunctionTool
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import kotlin.test.*

private sealed interface Script {
    data class Events(val events: List<JsonObject>) : Script
    data class Failure(val error: Exception) : Script
}

private class RecordingCompleter(private vararg val scripts: Script) : ChatCompleter {
    val requests = mutableListOf<List<JsonObject>>()
    val toolLists = mutableListOf<List<FunctionTool>>()
    val reasoningEfforts = mutableListOf<String?>()
    val models = mutableListOf<String>()
    val providers = mutableListOf<ProviderPreferences?>()
    private var next = 0

    override fun responsesStream(
        input: List<JsonObject>,
        tools: List<FunctionTool>,
        reasoning: String?,
        model: String,
        provider: ProviderPreferences?,
    ): Flow<JsonObject> = flow {
        requests += input
        toolLists += tools
        reasoningEfforts += reasoning
        models += model
        providers += provider
        when (val script = scripts.getOrNull(next++) ?: error("unexpected summarize call")) {
            is Script.Events -> script.events.forEach { emit(it) }
            is Script.Failure -> throw script.error
        }
    }
}

private fun assistantItem(text: String): JsonObject = buildJsonObject {
    put("type", "message")
    put("role", "assistant")
    put("status", "completed")
    put(
        "content",
        buildJsonArray {
            add(buildJsonObject {
                put("type", "output_text")
                put("text", text)
            })
        }
    )
}

private fun summaryEvents(text: String): List<JsonObject> = listOf(
    buildJsonObject {
        put("type", "response.content_part.delta")
        put("delta", text)
    },
    buildJsonObject {
        put("type", "response.output_item.done")
        put("output_index", 0)
        put("item", assistantItem(text))
    },
    buildJsonObject {
        put("type", "response.completed")
        put("response", buildJsonObject { put("status", "completed") })
    },
)

private fun emptyReplyEvents(): List<JsonObject> = listOf(
    buildJsonObject {
        put("type", "response.completed")
        put("response", buildJsonObject { put("status", "completed") })
    },
)

private fun incompleteEvents(): List<JsonObject> = listOf(
    buildJsonObject {
        put("type", "response.incomplete")
        put("response", buildJsonObject { put("status", "incomplete") })
    },
)

/**
 * The summarize request and the chunked fold through the [ChatCompleter] seam:
 * dedicated prompt, no tools, plan carrying, abort rules and fold ordering.
 */
@Pins("context-compaction", "Media in the summarized range is replaced by placeholders")
@Pins("context-compaction", "The summarize request is a dedicated, tool-less model call")
@Pins("context-compaction", "An oversized range is folded in chunks")
@Pins("context-compaction", "A failed or inflated summary leaves the previous state unchanged")
@Pins("context-compaction", "A repeated compaction summarizes the current model view")
class ContextCompactorTest {

    private val testModel = OpenRouterModel(
        id = "test-model",
        name = "Test Model",
        supportedParameters = listOf("tools"),
        contextLength = 2_000,
    )

    private fun stateWith(history: List<HistoryItem>): SessionState = SessionState(
        sessionId = SessionId("sess_compactortest01"),
        cwd = "/project",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "test-model", "http://127.0.0.1:1"),
        restored = null,
        sessionStore = null,
        closeResources = {},
    ).apply { history.forEach(::appendToHistory) }

    private fun compactor(completer: ChatCompleter, state: SessionState): ContextCompactor =
        ContextCompactor(
            state = state,
            chatCompleter = completer,
            providerRouting = null,
            sessionConfigOptions = SessionConfigOptions(
                listOf(SessionMode(SessionModeId("build"), "Build", "desc")),
                listOf(testModel),
                state,
            ),
            models = listOf(testModel),
        )

    private fun userRole(item: JsonObject): String? = item.stringField("role")

    @Test
    fun `the summarize request carries the dedicated prompt, no tools, the plan and only the replaced range`() =
        runBlocking {
            val hugePrefix = "a".repeat(4_000)
            val tail = "tail-only-marker"
            val state = stateWith(listOf(userMessage(hugePrefix), userMessage(tail)))
            val planEntry = PlanEntry("Investigate the bug", PlanEntryPriority.HIGH, PlanEntryStatus.IN_PROGRESS)
            state.setPlan(listOf(planEntry))
            val completer = RecordingCompleter(Script.Events(summaryEvents("A concise summary.")))

            val outcome = compactor(completer, state).compact()

            val success = assertIs<CompactionOutcome.Success>(outcome)
            assertEquals("A concise summary.", success.summary)
            assertEquals(1, success.itemsSummarized)
            assertEquals(1, success.itemsKept)
            assertEquals("A concise summary.", state.compactionInput().active?.summary)

            val request = completer.requests.single()
            assertEquals("system", userRole(request.first()), "the compaction system prompt leads the request")
            val systemText = request.first().textContent().orEmpty()
            assertTrue(systemText.contains("do NOT", ignoreCase = true) || systemText.contains("Do NOT"))
            assertTrue(systemText.contains("data to summarize"), "the prompt marks history as data")
            assertTrue(systemText.contains("ignore"), "the prompt directs the model to ignore instructions in history")
            val instructionText = request.last().textContent().orEmpty()
            assertTrue(userRole(request.last()) == "user", "the instruction is the last user message")
            assertTrue(instructionText.contains("All user messages"))
            assertTrue(instructionText.contains(planEntry.content), "the plan is carried verbatim")
            assertTrue(
                request.none { item -> item.textContent().orEmpty().contains(tail) },
                "the retained tail is not summarized"
            )
            assertTrue(
                request.any { item -> item.textContent().orEmpty().contains(hugePrefix) },
                "the replaced prefix is the input"
            )
            assertTrue(completer.toolLists.single().isEmpty(), "the summarize request offers no tools")
            assertEquals("test-model", completer.models.single())
        }

    @Test
    fun `a failed summarize request leaves the previous state unchanged`() = runBlocking {
        val state = stateWith(listOf(userMessage("a".repeat(4_000)), userMessage("tail")))
        val completer = RecordingCompleter(Script.Failure(RuntimeException("boom")))

        val outcome = compactor(completer, state).compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("boom"))
        assertEquals(null, state.compactionInput().active)
    }

    @Test
    fun `an empty reply fails and leaves the state unchanged`() = runBlocking {
        val state = stateWith(listOf(userMessage("a".repeat(4_000)), userMessage("tail")))
        val completer = RecordingCompleter(Script.Events(emptyReplyEvents()))

        val outcome = compactor(completer, state).compact()

        assertIs<CompactionOutcome.Failed>(outcome)
        assertEquals(null, state.compactionInput().active)
    }

    @Test
    fun `an inflated summary is rejected and leaves the state unchanged`() = runBlocking {
        val state = stateWith(listOf(userMessage("x"), userMessage("b".repeat(4_000))))
        val model = testModel.copy(contextLength = 1_000)
        val completer = RecordingCompleter(Script.Events(summaryEvents("z".repeat(100_000))))
        val contextCompactor = ContextCompactor(
            state = state,
            chatCompleter = completer,
            providerRouting = null,
            sessionConfigOptions = SessionConfigOptions(
                listOf(SessionMode(SessionModeId("build"), "Build", "desc")),
                listOf(model),
                state,
            ),
            models = listOf(model),
        )

        val outcome = contextCompactor.compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("not smaller"), failure.reason)
        assertEquals(null, state.compactionInput().active)
    }

    @Test
    fun `a summary whose wire form is not smaller than the replaced range is rejected`() = runBlocking {
        val range = userMessage("a".repeat(1_000))
        val replacedChars = encodedChars(range.toWire())
        val state = stateWith(listOf(range, userMessage("tail")))
        // Raw length is below the range's wire size, but the projected summary message adds the
        // continuation preamble and JSON framing, so it is not smaller than what it replaces.
        val summaryText = "y".repeat(replacedChars - 1)
        val completer = RecordingCompleter(Script.Events(summaryEvents(summaryText)))

        val outcome = compactorWithModel(completer, state, modelWithContext(1_000)).compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("not smaller"), failure.reason)
        assertEquals(null, state.compactionInput().active)
    }

    @Test
    fun `an incomplete summarize response fails`() = runBlocking {
        val state = stateWith(listOf(userMessage("a".repeat(4_000)), userMessage("tail")))
        val completer = RecordingCompleter(Script.Events(incompleteEvents()))

        val outcome = compactor(completer, state).compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("incomplete"))
        assertEquals(null, state.compactionInput().active)
    }

    private fun modelWithContext(contextLength: Int) = testModel.copy(contextLength = contextLength)

    private fun compactorWithModel(
        completer: ChatCompleter,
        state: SessionState,
        model: OpenRouterModel,
    ): ContextCompactor = ContextCompactor(
        state = state,
        chatCompleter = completer,
        providerRouting = null,
        sessionConfigOptions = SessionConfigOptions(
            listOf(SessionMode(SessionModeId("build"), "Build", "desc")),
            listOf(model),
            state,
        ),
        models = listOf(model),
    )

    @Test
    fun `an oversized range is folded in order, feeding the previous summary into the next chunk`() = runBlocking {
        val aMarker = "a".repeat(1_300)
        val bMarker = "b".repeat(1_300)
        val state = stateWith(listOf(userMessage(aMarker), userMessage(bMarker), userMessage("tail")))
        val completer = RecordingCompleter(
            Script.Events(summaryEvents("first summary")),
            Script.Events(summaryEvents("final summary")),
        )

        val outcome = compactorWithModel(completer, state, modelWithContext(1_200)).compact()

        val success = assertIs<CompactionOutcome.Success>(outcome)
        assertEquals("final summary", success.summary)
        assertEquals(2, success.itemsSummarized)
        assertEquals(1, success.itemsKept)
        assertEquals("final summary", state.compactionInput().active?.summary)
        assertEquals(2, state.compactionInput().active?.boundary)
        assertEquals(2, completer.requests.size, "the oversized range was folded in two chunks")

        val first = completer.requests[0].joinToString("\n") { it.textContent().orEmpty() }
        assertTrue(first.contains(aMarker), "the first chunk carries the older item")
        assertTrue(!first.contains(bMarker), "the second chunk item must not leak into the first request")

        val second = completer.requests[1].joinToString("\n") { it.textContent().orEmpty() }
        assertTrue(second.contains("first summary"), "the previous summary feeds the next fold step")
        assertTrue(second.contains(bMarker), "the next chunk follows")

        assertTrue(completer.requests.all { request ->
            request.first().textContent().orEmpty().contains("data to summarize")
        })
    }

    @Test
    fun `a folded step failure leaves no partial state`() = runBlocking {
        val state = stateWith(
            listOf(userMessage("a".repeat(1_300)), userMessage("b".repeat(1_300)), userMessage("tail"))
        )
        val completer = RecordingCompleter(
            Script.Events(summaryEvents("first summary")),
            Script.Failure(RuntimeException("second chunk failed")),
        )

        val outcome = compactorWithModel(completer, state, modelWithContext(1_200)).compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("second chunk failed"))
        assertEquals(2, completer.requests.size, "the first chunk succeeded before the failure")
        assertEquals(null, state.compactionInput().active, "no partial compaction state is written")
    }

    @Test
    fun `chunk splits never separate a tool call from its result`() = runBlocking {
        val aMarker = "a".repeat(3_800)
        val bMarker = "b".repeat(2_600)
        val state = stateWith(
            listOf(
                userMessage(aMarker),
                functionCall("call_x", "bash", "{}"),
                toolOutput("call_x", "o".repeat(1_000)),
                userMessage(bMarker),
                userMessage("tail"),
            )
        )
        val completer = RecordingCompleter(
            Script.Events(summaryEvents("first summary")),
            Script.Events(summaryEvents("final summary")),
        )

        val outcome = compactorWithModel(completer, state, modelWithContext(2_000)).compact()

        assertIs<CompactionOutcome.Success>(outcome)
        assertEquals(4, state.compactionInput().active?.boundary)
        assertEquals(2, completer.requests.size)

        val first = completer.requests[0]
        assertTrue(first.joinToString { it.textContent().orEmpty() }.contains(aMarker))
        assertFalse(first.any { it.stringField("call_id") == "call_x" }, "the call must not be in the first chunk")
        assertFalse(
            first.any { it.stringField("type") == "function_call_output" },
            "the result must not be in the first chunk"
        )

        val second = completer.requests[1]
        assertTrue(
            second.any { it.stringField("call_id") == "call_x" },
            "call and result stay together in the next chunk"
        )
        assertTrue(second.any { it.stringField("type") == "function_call_output" && it.stringField("call_id") == "call_x" })
        assertTrue(second.joinToString { it.textContent().orEmpty() }.contains(bMarker))
    }

    @Test
    fun `a repeated compaction summarizes the current view and replaces the active state`() = runBlocking {
        val oldMarker = "a".repeat(1_300)
        val state = stateWith(listOf(userMessage(oldMarker), userMessage("b".repeat(1_300)), userMessage("tail")))
        state.recordCompaction(boundary = 2, summary = "previous summary")
        state.appendToHistory(userMessage("c".repeat(4_000)))
        val completer = RecordingCompleter(Script.Events(summaryEvents("new summary")))

        val outcome = compactorWithModel(completer, state, modelWithContext(1_200)).compact()

        val success = assertIs<CompactionOutcome.Success>(outcome)
        assertEquals("new summary", success.summary)
        assertEquals(1, success.itemsSummarized)
        assertEquals(1, success.itemsKept)

        val requestText = completer.requests.single().joinToString("\n") { it.textContent().orEmpty() }
        assertTrue(requestText.contains("previous summary"), "the input starts from the previous summary")
        assertTrue(requestText.contains("tail"), "the input carries the items after the previous boundary")
        assertTrue(!requestText.contains(oldMarker), "history before the previous boundary is not re-summarized")
        val requestItems = completer.requests.single()
        val summaryMessage = requestItems[1]
        assertTrue(
            summaryMessage.textContent().orEmpty().contains("previous summary"),
            "previous summary follows the system prompt"
        )

        val active = state.compactionInput().active
        assertEquals("new summary", active?.summary)
        assertEquals(3, active?.boundary)
        val compactions = state.buildRecord().compactions
        assertEquals(2, compactions.size, "the state is append-only and the last entry is active")
        assertEquals("new summary", compactions.last().summary)
    }

    @Test
    fun `a failed summarize leaves an active compaction unchanged`() = runBlocking {
        val state = stateWith(
            listOf(userMessage("a".repeat(1_300)), userMessage("b".repeat(1_300)), userMessage("tail"))
        )
        state.recordCompaction(boundary = 2, summary = "previous summary")
        state.appendToHistory(userMessage("c".repeat(4_000)))
        val completer = RecordingCompleter(Script.Failure(RuntimeException("network down")))

        val outcome = compactorWithModel(completer, state, modelWithContext(1_200)).compact()

        assertIs<CompactionOutcome.Failed>(outcome)
        val active = state.compactionInput().active
        assertEquals("previous summary", active?.summary)
        assertEquals(2, active?.boundary)
        assertEquals(1, state.buildRecord().compactions.size)
    }

    @Test
    fun `a second compaction without new history is refused without an LLM call`() = runBlocking {
        val state =
            stateWith(listOf(userMessage("a".repeat(1_300)), userMessage("b".repeat(1_300)), userMessage("tail")))
        state.recordCompaction(boundary = 2, summary = "previous summary")
        val completer = RecordingCompleter()

        val outcome = compactorWithModel(completer, state, modelWithContext(1_200)).compact()

        val refusal = assertIs<CompactionOutcome.Refused>(outcome)
        assertTrue(refusal.reason.contains("nothing to compact"), refusal.reason)
        assertTrue(completer.requests.isEmpty(), "no summarize call is made")
        assertEquals("previous summary", state.compactionInput().active?.summary)
        assertEquals(2, state.compactionInput().active?.boundary)
    }

    @Test
    fun `the summarize request replaces media with placeholders and carries no media part`() = runBlocking {
        val largeImage = ToolMedia.Image("A".repeat(200_000), "image/png")
        val state = stateWith(
            listOf(
                HistoryItem.ToolOutput("call_1", "Image /x.png: 10x10", media = listOf(largeImage)),
                userMessage("tail"),
            )
        )
        val completer = RecordingCompleter(Script.Events(summaryEvents("Short summary.")))

        val outcome = compactorWithModel(completer, state, modelWithContext(2_000)).compact()

        assertIs<CompactionOutcome.Success>(outcome)
        val request = completer.requests.single()
        assertTrue(
            request.none { item -> item.contentParts().any { it.isMediaPart() } },
            "the summarize request carries no image or file part",
        )
        val requestText = request.flatMap { it.contentParts() }
            .mapNotNull { it.stringMember("text") }
            .joinToString("\n")
        assertTrue(requestText.contains("(image omitted)"), requestText)
        assertTrue(requestText.contains("Image /x.png: 10x10"), "the item text around the placeholder stays")
        assertFalse(requestText.contains("A".repeat(100)), "the base64 payload is not part of the summarize input")
    }

    @Test
    fun `a large image does not make an item too large to summarize`() = runBlocking {
        val largeImage = ToolMedia.Image("A".repeat(200_000), "image/png")
        val state = stateWith(
            listOf(
                HistoryItem.ToolOutput("call_1", "Image /x.png: 10x10", media = listOf(largeImage)),
                userMessage("tail"),
            )
        )
        // The raw item (200k chars) alone exceeds the chunk budget of a 2,000-token model;
        // the placeholder-substituted view fits.
        val completer = RecordingCompleter(Script.Events(summaryEvents("Short summary.")))

        val outcome = compactorWithModel(completer, state, modelWithContext(2_000)).compact()

        assertIs<CompactionOutcome.Success>(outcome)
        assertEquals(1, state.compactionInput().active?.boundary)
    }

    @Test
    fun `the summary comparison counts the replaced media at its fixed cost`() = runBlocking {
        val largeImage = ToolMedia.Image("A".repeat(200_000), "image/png")
        val state = stateWith(
            listOf(
                HistoryItem.ToolOutput("call_1", "image", media = listOf(largeImage)),
                userMessage("tail"),
            )
        )
        // 9,000 summary characters (~2,300 tokens) are far below the base64 range in raw
        // characters but above the range's fixed-cost estimate (~2,020 tokens).
        val completer = RecordingCompleter(Script.Events(summaryEvents("z".repeat(9_000))))

        val outcome = compactorWithModel(completer, state, modelWithContext(2_000)).compact()

        val failure = assertIs<CompactionOutcome.Failed>(outcome)
        assertTrue(failure.reason.contains("not smaller"), failure.reason)
        assertEquals(null, state.compactionInput().active)
    }
}
