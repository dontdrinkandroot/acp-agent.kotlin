package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * Black-box wire contract of the cross-process session writer guard: two agent processes sharing
 * one state home and profile (`connect()` twice) cannot both open a session record. A second
 * process's `session/load` and `session/resume` answer `-32600` with `data.reason:
 * "thread_active_writer"` naming the holder, the record stays byte-identical; closing (`session/close`)
 * or killing the holder frees the session for the next load.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("session-lifecycle", "A session record has one live writer at a time")
@Pins("session-lifecycle", "A missing, corrupt or dead writer frees the session")
class E2eSessionWriterGuardTest : E2eAgentTest() {

    private fun leaseFile(storeDir: java.nio.file.Path, sessionId: SessionId) =
        storeDir.resolve("${sessionId.value}.lease")

    private fun assertActiveWriterRefusal(error: JsonRpcException, sessionId: SessionId, holderPid: Long) {
        assertEquals(JsonRpcErrorCode.INVALID_REQUEST.code, error.code)
        val data = assertIs<JsonObject>(error.data)
        assertEquals("thread_active_writer", data.getValue("reason").jsonPrimitive.content)
        assertEquals(sessionId.value, data.getValue("sessionId").jsonPrimitive.content)
        assertTrue(
            error.message.contains("pid $holderPid"),
            "the refusal names the holding process, got: ${error.message}",
        )
        assertTrue(
            data.getValue("details").jsonPrimitive.content.contains("pid $holderPid"),
            "the refusal details name the holding process, got: $data",
        )
    }

    @Test
    fun `e2e a second process is refused on a held session and loads it after the holder closes`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("writer-guard-held", llmMock) {
            val holder = connect()
            try {
                holder.client.initialize(testClientInfo())
                val session = newSession(holder.client, projectDir, TestClientOperations())
                val sessionId = session.sessionId
                assertEndTurn(collectPrompt(session, listOf(ContentBlock.Text("Say hello"))))
                val recordFile = sessionsStoreDir.resolve("${sessionId.value}.json")
                val before = Files.readAllBytes(recordFile)
                val lease = leaseFile(sessionsStoreDir, sessionId)
                assertTrue(Files.exists(lease), "an open session holds a writer lease")
                val holderPid = holder.process.pid()
                println("[ok] holder ${holderPid} created $sessionId and holds its lease")

                val second = connect()
                try {
                    second.client.initialize(testClientInfo())
                    for (request in listOf<suspend () -> Unit>(
                        {
                            second.client.loadSession(
                                sessionId,
                                SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                                TestClientOperations(),
                            )
                        },
                        {
                            second.client.resumeSession(
                                sessionId,
                                SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                                TestClientOperations(),
                            )
                        },
                    )) {
                        assertActiveWriterRefusal(assertFailsWith<JsonRpcException> { request() }, sessionId, holderPid)
                    }
                    assertContentEquals(
                        before,
                        Files.readAllBytes(recordFile),
                        "a refusal leaves the record byte-identical",
                    )
                    println("[ok] load and resume of the held session answered -32600 thread_active_writer")
                } finally {
                    second.close()
                }

                // The holder closes the session while its process keeps running: the lease goes.
                session.close()
                assertFalse(Files.exists(lease), "session/close releases the writer lease")

                val third = connect()
                try {
                    third.client.initialize(testClientInfo())
                    val loadOps = TestClientOperations()
                    val loaded = third.client.loadSession(
                        sessionId,
                        SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                        loadOps,
                    )
                    assertEquals(SessionModeId("plan"), loaded.currentModeSnapshot)
                    val userChunks = loadOps.notifications.filterIsInstance<SessionUpdate.UserMessageChunk>()
                    assertEquals(1, userChunks.size, "the load replays the holder's last persisted conversation")
                    assertEquals("Say hello", (userChunks.single().content as ContentBlock.Text).text)
                    println("[ok] after session/close the next process loads and replays the persisted state")
                } finally {
                    third.close()
                }
            } finally {
                holder.close()
            }
        }
    }

    @Test
    fun `e2e a killed holder frees the session over its stale lease`() = runBlocking {
        val llmMock = MockOpenAiServer("unused", textOnly = true)
        withE2eAgent("writer-guard-killed", llmMock) {
            val holder = connect()
            val sessionId: SessionId
            try {
                holder.client.initialize(testClientInfo())
                val session = newSession(holder.client, projectDir, TestClientOperations())
                sessionId = session.sessionId
                assertEndTurn(collectPrompt(session, listOf(ContentBlock.Text("Say hello"))))
            } finally {
                // SIGKILL: no shutdown path runs, so the lease file stays behind.
                holder.process.destroyForcibly()
                holder.process.waitFor(10, TimeUnit.SECONDS)
                holder.close()
            }
            val lease = leaseFile(sessionsStoreDir, sessionId)
            assertTrue(Files.exists(lease), "a killed holder leaves its writer lease behind")
            println("[ok] killed holder left a stale lease for $sessionId")

            val next = connect()
            try {
                next.client.initialize(testClientInfo())
                val loadOps = TestClientOperations()
                val loaded = next.client.loadSession(
                    sessionId,
                    SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                    loadOps,
                )
                assertEquals(SessionModeId("plan"), loaded.currentModeSnapshot)
                val userChunks = loadOps.notifications.filterIsInstance<SessionUpdate.UserMessageChunk>()
                assertEquals(1, userChunks.size, "a stale lease must not block the load")
                assertEquals("Say hello", (userChunks.single().content as ContentBlock.Text).text)
                val claimed = Files.readString(lease)
                assertTrue(
                    claimed.contains("\"pid\":${next.process.pid()}"),
                    "the new holder claims the stale lease, got: $claimed",
                )
                println("[ok] the next process claimed the stale lease and replayed the persisted state")
            } finally {
                next.close()
            }
        }
    }
}
