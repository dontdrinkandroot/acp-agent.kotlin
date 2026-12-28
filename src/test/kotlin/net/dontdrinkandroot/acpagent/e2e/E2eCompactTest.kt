package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.StopReason
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.dontdrinkandroot.acpagent.agent.SessionRecord
import net.dontdrinkandroot.acpagent.agent.SessionStore
import net.dontdrinkandroot.acpagent.agent.userMessage
import net.dontdrinkandroot.acpagent.agent.wireHistory
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.*

/**
 * Black-box `/compact` wire contract: the summarized session answers with one
 * agent message carrying stats and summary, persists the compaction state, the
 * next request carries the derived view instead of the summarized prefix, and a
 * cancelled summarize call writes no state.
 */
@OptIn(UnstableApi::class)
@Pins("context-compaction", "Compaction replaces an older prefix in the model view only")
@Pins("context-compaction", "The summarize request is a dedicated, tool-less model call")
@Pins("context-compaction", "The compaction state is persisted with the session record")
@Pins("context-compaction", "The /compact reply reports the outcome")
@Pins("context-compaction", "Cancelling /compact leaves the state unchanged")
class E2eCompactTest : E2eAgentTest() {

    private fun sessionsStore(storeDir: java.nio.file.Path) = SessionStore(storeDir)

    private fun saveCompactionRecord(storeDir: java.nio.file.Path, sessionId: String, huge: String, cwd: String) {
        sessionsStore(storeDir).save(
            SessionRecord(
                sessionId = sessionId,
                cwd = cwd,
                mode = "build",
                title = "compaction",
                updatedAt = System.currentTimeMillis(),
                model = "test-model",
                history = wireHistory(userMessage(huge), userMessage("TAIL-ONLY-MARKER")),
            )
        )
    }

    private fun agentTexts(events: List<Event>): List<String> =
        events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.AgentMessageChunk>()
            .map { (it.content as ContentBlock.Text).text }

    private fun requestText(body: String): String {
        val input = llmWireJson.parseToJsonElement(body).jsonObject["input"]!!.jsonArray.map { it.jsonObject }
        return input.joinToString("\n") { item ->
            item["content"]?.jsonArray?.joinToString("") { part ->
                part.jsonObject["text"]?.jsonPrimitive?.content ?: ""
            } ?: ""
        }
    }

    @Test
    fun `e2e compact summarizes the prefix, the next request carries the derived view and state persists`() =
        runBlocking {
            val huge = "h".repeat(20_000)
            withE2eAgent(
                "compact-success",
                { projectDir -> MockOpenAiServer(projectDir.resolve("unused.txt").absolutePath, textOnly = true) },
            ) {
                val sessionId = "sess_0f0e1d2c3b4a5970"
                saveCompactionRecord(sessionsStoreDir, sessionId, huge, projectDir.absolutePath)

                val connection = connect()
                try {
                    connection.client.initialize(testClientInfo())
                    val session = connection.client.loadSession(
                        SessionId(sessionId),
                        SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                        TestClientOperations(),
                    )

                    val events = collectPrompt(session, listOf(ContentBlock.Text("/compact")))
                    assertEndTurn(events)
                    val chunks = agentTexts(events)
                    assertEquals(
                        1,
                        chunks.size,
                        "the compaction reply is one client message, no streamed summary chunks"
                    )
                    val reply = chunks.single()
                    assertTrue(reply.startsWith("Summarized 1 items, kept 1 verbatim."), reply)
                    assertTrue(reply.contains("phase4 done"), "the mock summarizer's text is the summary: $reply")

                    assertEquals(1, llmMock.requestBodies.size, "the command makes one summarize request")
                    val summarizeBody = llmMock.parseChatBody(llmMock.requestBodies[0])
                    assertFalse(summarizeBody.containsKey("tools"), "the summarize request carries no tools member")
                    val summarizeInput = summarizeBody["input"]!!.jsonArray.map { it.jsonObject }
                    assertEquals("system", summarizeInput.first()["role"]?.jsonPrimitive?.content)
                    val instruction = summarizeInput.last()
                    assertEquals("user", instruction["role"]?.jsonPrimitive?.content)
                    val instructionText =
                        instruction["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                    assertTrue(instructionText.contains("All user messages"), instructionText)
                    val summarizeText = requestText(llmMock.requestBodies[0])
                    assertTrue(summarizeText.contains(huge), "the replaced prefix is the summarize input")
                    assertFalse(summarizeText.contains("TAIL-ONLY-MARKER"), "the retained tail is not summarized")

                    val record = sessionsStore(sessionsStoreDir).load(sessionId)
                    assertNotNull(record)
                    assertEquals(1, record.compactions.size)
                    assertEquals("phase4 done", record.compactions.single().summary)

                    val nextEvents = collectPrompt(session, listOf(ContentBlock.Text("next question")))
                    assertEndTurn(nextEvents)
                    assertEquals(2, llmMock.requestBodies.size)
                    val nextText = requestText(llmMock.requestBodies[1])
                    assertTrue(
                        nextText.contains("continued from a previous conversation"),
                        "the summary message leads the view"
                    )
                    assertTrue(nextText.contains("next question"))
                    assertFalse(nextText.contains(huge), "the summarized prefix does not reach the next request")
                } finally {
                    connection.close()
                }
            }
        }

    @Test
    fun `e2e cancelling compact while summarizing writes no compaction state`() = runBlocking {
        val huge = "h".repeat(20_000)
        withE2eAgent(
            "compact-cancel",
            { projectDir ->
                MockOpenAiServer(
                    projectDir.resolve("unused.txt").absolutePath,
                    textOnly = true,
                    holdFirstRequest = true
                )
            },
        ) {
            val sessionId = "sess_0f0e1d2c3b4a5971"
            saveCompactionRecord(sessionsStoreDir, sessionId, huge, projectDir.absolutePath)

            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val session = connection.client.loadSession(
                    SessionId(sessionId),
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    TestClientOperations(),
                )
                val events = mutableListOf<Event>()
                val promptJob = async {
                    runCatching {
                        withTimeout(60_000) {
                            session.prompt(listOf(ContentBlock.Text("/compact"))).collect { events += it }
                        }
                    }
                }
                withTimeout(60_000) { llmMock.firstRequestStarted.await() }
                session.cancel()
                // Await the cancelled turn before opening the held LLM gate: releasing it first
                // races the cancel notification, and the response then ends the turn as END_TURN.
                val outcome = promptJob.await()
                llmMock.releaseFirstRequest()
                assertTrue(
                    outcome.isSuccess,
                    "the cancelled prompt answers instead of throwing: ${outcome.exceptionOrNull()}"
                )
                val response = events.filterIsInstance<Event.PromptResponseEvent>().lastOrNull()
                assertNotNull(response, "the cancelled prompt emits a PromptResponseEvent")
                assertEquals(StopReason.CANCELLED, response.response.stopReason)

                val record = sessionsStore(sessionsStoreDir).load(sessionId)
                assertNotNull(record)
                assertTrue(record.compactions.isEmpty(), "a cancelled summarize writes no compaction state")
            } finally {
                connection.close()
            }
        }
    }
}
