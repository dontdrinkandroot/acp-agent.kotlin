package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.model.SessionId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The persistence gate: a session without a user message is not a conversation and writes no
 * record, while every structural user message (typed or captured, even textless) opens it.
 */
@Pins("session-lifecycle", "The record is persisted at every durable point")
class SessionStatePersistenceGateTest {

    private val sessionId = "sess_0000000000000001"
    private val storeDir = Files.createTempDirectory("acp-agent-persistence-gate")
    private val store = SessionStore(storeDir)

    private fun state() = SessionState(
        sessionId = SessionId(sessionId),
        cwd = "/project",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
        restored = null,
        sessionStore = store,
        closeResources = {},
    )

    @Test
    fun `a system message alone does not write a record`() = runBlocking<Unit> {
        val state = state()
        state.appendToHistory(systemMessage("Mode: plan. ..."))
        state.persist()
        assertNull(store.load(sessionId))
    }

    @Test
    fun `a typed user message opens the persistence gate`() = runBlocking<Unit> {
        val state = state()
        state.appendToHistory(systemMessage("Mode: plan. ..."))
        state.appendToHistory(userMessage("Hello"))
        state.persist()
        assertNotNull(store.load(sessionId))
    }

    @Test
    fun `a captured textless user message opens the persistence gate`() = runBlocking<Unit> {
        val state = state()
        val imageOnly = historyItemFromWire(
            buildJsonObject {
                put("type", "message")
                put("role", "user")
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "input_image")
                                put("image_url", "data:image/png;base64,AAAA")
                            }
                        )
                    },
                )
            }
        )
        assertIs<HistoryItem.Captured>(imageOnly, "the lossless parse keeps a textless image prompt verbatim")
        state.appendToHistory(imageOnly)
        state.persist()
        assertNotNull(store.load(sessionId), "an image-only prompt is still a user message")
    }

    @Test
    fun `a deleted session is never written even after a user message`() = runBlocking<Unit> {
        val state = state()
        state.appendToHistory(userMessage("Hello"))
        state.delete()
        state.persist()
        assertNull(store.load(sessionId))
    }
}
