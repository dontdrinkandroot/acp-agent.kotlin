package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StopReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.llm.ChatCompleter
import net.dontdrinkandroot.acpagent.llm.OpenRouterModel
import net.dontdrinkandroot.acpagent.llm.ProviderPreferences
import net.dontdrinkandroot.acpagent.llm.models.FunctionTool
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolMedia
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import java.nio.file.Files
import kotlin.test.*

private typealias ResponseScript = suspend () -> List<JsonObject>

private class ControlledCompleter(private val scriptList: MutableList<ResponseScript> = mutableListOf()) :
    ChatCompleter {
    data class Request(
        val input: List<JsonObject>,
        val tools: List<FunctionTool>,
        val model: String,
        val provider: ProviderPreferences?,
    )

    val requests = mutableListOf<Request>()
    val firstRequestStarted = CompletableDeferred<Unit>()
    private val requestSignals = mutableListOf<CompletableDeferred<Unit>>()

    fun addScript(script: ResponseScript) {
        scriptList.add(script)
    }

    fun requestStarted(index: Int): CompletableDeferred<Unit> = synchronized(requestSignals) {
        while (requestSignals.size <= index) requestSignals.add(CompletableDeferred())
        requestSignals[index]
    }

    override fun responsesStream(
        input: List<JsonObject>,
        tools: List<FunctionTool>,
        reasoning: String?,
        model: String,
        provider: ProviderPreferences?,
    ): Flow<JsonObject> = flow {
        val index = requests.size
        requests += Request(input, tools, model, provider)
        if (index == 0) firstRequestStarted.complete(Unit)
        requestStarted(index).complete(Unit)
        val script = scriptList.getOrNull(index) ?: error("unexpected model request #$index")
        script().forEach { emit(it) }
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

private fun textResponse(text: String): List<JsonObject> = listOf(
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

/**
 * The `/compact` turn at the session level: reply shape, persistence, the
 * derived request after the command, and cancellation leaving no state.
 */
@Pins("context-compaction", "The /compact command is advertised and recognized")
@Pins("context-compaction", "Compaction replaces an older prefix in the model view only")
@Pins("context-compaction", "A failed or inflated summary leaves the previous state unchanged")
@Pins("context-compaction", "The compaction state is persisted with the session record")
@Pins("context-compaction", "The /compact reply reports the outcome")
@Pins("context-compaction", "Cancelling /compact leaves the state unchanged")
class AgentSessionCompactionTest {

    private val sessionId = SessionId("sess_0000000000000011")
    private val testModel = OpenRouterModel(
        id = "test-model",
        name = "Test Model",
        supportedParameters = listOf("tools"),
        contextLength = 2_000,
    )

    private fun recordWith(
        history: List<HistoryItem>,
        compactions: List<CompactionRecord> = emptyList(),
    ) = SessionRecord(
        sessionId = sessionId.value,
        cwd = "/project",
        mode = "build",
        title = "t",
        updatedAt = 0,
        history = wireHistory(*history.toTypedArray()),
        compactions = compactions,
    )

    private fun session(
        llm: ChatCompleter,
        store: SessionStore? = null,
        restored: SessionRecord? = null,
        models: List<OpenRouterModel> = listOf(testModel),
    ) = AgentSessionImpl(
        sessionId = sessionId,
        cwd = "/project",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "test-model", "http://127.0.0.1:1"),
        llm = llm,
        todayProvider = { "2026-12-16" },
        sessionStore = store,
        restored = restored,
        models = models,
    )

    private fun sessionStore(): SessionStore = SessionStore(Files.createTempDirectory("acp-agent-compaction-test"))

    private fun agentTexts(events: List<Event>): List<String> =
        events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.AgentMessageChunk>()
            .map { (it.content as ContentBlock.Text).text }

    private fun assertEndTurn(events: List<Event>) {
        assertEquals(
            StopReason.END_TURN,
            events.filterIsInstance<Event.PromptResponseEvent>().single().response.stopReason,
        )
    }

    private fun requestTexts(request: ControlledCompleter.Request): String =
        request.input.joinToString("\n") { it.textContent().orEmpty() }

    @Test
    fun `a successful compact answers stats and summary, persists, and the next request uses the derived view`() =
        runBlocking {
            val prefix = "p".repeat(4_000)
            val store = sessionStore()
            val completer = ControlledCompleter(
                mutableListOf<ResponseScript>(
                    { textResponse("Short summary.") },
                    { textResponse("Answer.") },
                )
            )
            val session = session(
                llm = completer,
                store = store,
                restored = recordWith(listOf(userMessage(prefix), userMessage("tail"))),
            )

            val events = session.prompt(listOf(ContentBlock.Text("/compact"))).toList()

            assertEndTurn(events)
            val chunks = agentTexts(events)
            assertEquals(1, chunks.size, "the compaction reply is one client message")
            assertTrue(chunks.single().startsWith("Summarized 1 items, kept 1 verbatim."), chunks.single())
            assertTrue(chunks.single().contains("Short summary."), chunks.single())
            assertFalse(
                events.filterIsInstance<Event.SessionUpdateEvent>().any { it.update is SessionUpdate.UsageUpdate },
                "the compaction turn emits no usage_update",
            )
            assertEquals(1, completer.requests.size, "no tool iteration runs; one summarize request only")
            assertTrue(completer.requests.single().tools.isEmpty(), "the summarize request offers no tools")

            val record = store.load(sessionId.value)
            assertNotNull(record, "the successful compaction persists immediately")
            assertEquals(1, record.compactions.size)
            assertEquals("Short summary.", record.compactions.single().summary)
            assertEquals(1, record.compactions.single().boundary)
            assertEquals(2, record.history.size, "the command adds no history entry")
            assertTrue(
                record.history.none { it.textContent().orEmpty().contains("/compact") },
                "the command text never enters the conversation",
            )

            val nextEvents = session.prompt(listOf(ContentBlock.Text("what next?"))).toList()
            assertEndTurn(nextEvents)
            val nextRequest = completer.requests[1]
            assertTrue(requestTexts(nextRequest).contains("Short summary."), "the next request carries the summary")
            assertTrue(requestTexts(nextRequest).contains("tail"), "the retained tail stays verbatim")
            assertTrue(requestTexts(nextRequest).contains("what next?"))
            assertFalse(
                requestTexts(nextRequest).contains(prefix),
                "the summarized prefix does not reach the next request",
            )
        }

    @Test
    fun `nothing to compact answers a message, leaves no record and makes no LLM call`() = runBlocking {
        val store = sessionStore()
        val completer = ControlledCompleter()
        val session = session(llm = completer, store = store)

        val events = session.prompt(listOf(ContentBlock.Text("/compact"))).toList()

        assertEndTurn(events)
        val reply = agentTexts(events).single()
        assertTrue(reply.contains("nothing to compact"), reply)
        assertTrue(completer.requests.isEmpty(), "a refusal makes no model request")
        assertTrue(store.list().isEmpty(), "a refused command leaves no record")
    }

    @Test
    fun `discarded text is reported in the compact reply`() = runBlocking {
        val session = session(llm = ControlledCompleter())

        val events = session.prompt(listOf(ContentBlock.Text("/compact now check"))).toList()

        assertEndTurn(events)
        assertTrue(
            agentTexts(events).single()
                .startsWith("**Note:** `/compact` ignores additional text; discarded: \"now check\""),
            agentTexts(events).single(),
        )
    }

    @Test
    fun `a failed summarize answers a failure message and leaves the state unchanged`() = runBlocking {
        val store = sessionStore()
        val completer = ControlledCompleter(
            mutableListOf<ResponseScript>({ throw RuntimeException("network down") })
        )
        val session = session(
            llm = completer,
            store = store,
            restored = recordWith(listOf(userMessage("p".repeat(4_000)), userMessage("tail"))),
        )

        val events = session.prompt(listOf(ContentBlock.Text("/compact"))).toList()

        assertEndTurn(events)
        val reply = agentTexts(events).single()
        assertTrue(reply.startsWith("Compaction failed:"), reply)
        assertTrue(reply.contains("network down"), reply)
        assertTrue(store.list().isEmpty(), "a failed compaction writes no record")
    }

    @Test
    fun `a refusal on a model without context length makes no LLM call`() = runBlocking {
        val completer = ControlledCompleter()
        val session = session(
            llm = completer,
            restored = recordWith(listOf(userMessage("hello"))),
            models = listOf(testModel.copy(contextLength = 0)),
        )

        val events = session.prompt(listOf(ContentBlock.Text("/compact"))).toList()

        assertEndTurn(events)
        assertTrue(agentTexts(events).single().contains("context length"), agentTexts(events).single())
        assertTrue(completer.requests.isEmpty())
    }

    @Test
    fun `cancelling compact while summarizing writes no state and the next request still carries the full history`() =
        runBlocking {
            val prefix = "p".repeat(4_000)
            val store = sessionStore()
            val completer = ControlledCompleter(
                mutableListOf<ResponseScript>(
                    { awaitCancellation() },
                    { textResponse("ok") },
                )
            )
            val restored = recordWith(listOf(userMessage(prefix), userMessage("tail")))
            val session = session(llm = completer, store = store, restored = restored)

            val job = launch {
                runCatching { session.prompt(listOf(ContentBlock.Text("/compact"))).toList() }
            }
            completer.firstRequestStarted.await()
            job.cancel()
            job.join()

            assertTrue(store.list().isEmpty(), "a cancelled summarize writes no compaction state")

            val nextEvents = session.prompt(listOf(ContentBlock.Text("continue"))).toList()
            assertEndTurn(nextEvents)
            assertTrue(
                requestTexts(completer.requests[1]).contains(prefix),
                "the next request still carries the un-compacted history",
            )
            val record = store.load(sessionId.value)
            assertNotNull(record)
            assertTrue(record.compactions.isEmpty(), "the cancelled compaction is not persisted either")
        }

    @Test
    fun `cancelling a folded compaction after the first chunk writes no state`() = runBlocking {
        val store = sessionStore()
        val model = testModel.copy(contextLength = 1_200)
        val completer = ControlledCompleter(
            mutableListOf<ResponseScript>(
                { textResponse("first summary") },
                { awaitCancellation() },
            )
        )
        val restored = recordWith(
            listOf(userMessage("a".repeat(1_300)), userMessage("b".repeat(1_300)), userMessage("tail"))
        )
        val session = session(llm = completer, store = store, restored = restored, models = listOf(model))

        val job = launch {
            runCatching { session.prompt(listOf(ContentBlock.Text("/compact"))).toList() }
        }
        completer.requestStarted(1).await()
        job.cancel()
        job.join()

        assertEquals(2, completer.requests.size, "the first chunk was summarized before the cancel")
        assertTrue(store.list().isEmpty(), "a cancelled folded compaction writes no compaction state")
    }

    @Test
    fun `the compact reply reports the estimate with the media fixed cost`() = runBlocking {
        val history = listOf(
            userMessage("p".repeat(2_000)),
            functionCall("call_1", "read_image", "{}"),
            HistoryItem.ToolOutput(
                "call_1",
                "Image /x.png: 10x10",
                media = listOf(ToolMedia.Image("A".repeat(400_000), "image/png")),
            ),
            userMessage("tail"),
        )
        val completer = ControlledCompleter(mutableListOf<ResponseScript>({ textResponse("Short summary.") }))
        val session = session(llm = completer, restored = recordWith(history))

        val events = session.prompt(listOf(ContentBlock.Text("/compact"))).toList()

        assertEndTurn(events)
        val reply = agentTexts(events).single()
        val tokensBefore = estimateViewTokens(compactionViewWire(history, null))
        assertTrue(tokensBefore >= IMAGE_PART_TOKEN_COST)
        assertTrue(tokensBefore < 5_000, "the image counts its fixed cost, not its 400k base64 chars ($tokensBefore)")
        assertTrue(reply.contains("Estimated model view: $tokensBefore →"), reply)
    }
}
