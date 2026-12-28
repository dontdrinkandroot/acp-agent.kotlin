package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.SessionId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.llm.LlmClient
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolRegistry

@Pins("session-lifecycle", "Client-supplied session ids are validated before any file access")
@Pins("session-lifecycle", "Restore refusals are distinct")
@Pins("session-lifecycle", "The session list filters, sorts and formats")
@Pins("air-extensions", "An Air client is recognised by its initialize declaration")
@Pins("air-extensions", "The writer guard is advertised to Air clients")
class AgentSupportImplTest {

    @Test
    fun `randomSessionId has expected shape`() {
        repeat(20) {
            val id = randomSessionId()
            assertTrue(isValidSessionId(id), id)
        }
    }

    private fun support(factory: AgentSessionFactory, store: SessionStore): AgentSupportImpl =
        AgentSupportImpl(factory, store, SessionWriterGuard(store.sessionsDir))

    private fun airClientInfo(vararg capabilities: String) = ClientInfo(
        protocolVersion = 1,
        implementation = Implementation(name = "test", version = "0.0.1"),
        capabilities = ClientCapabilities(
            _meta = buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("capabilities", JsonArray(capabilities.map { JsonPrimitive(it) }))
                    })
                })
            }
        ),
    )

    private fun plainClientInfo() =
        ClientInfo(protocolVersion = 1, implementation = Implementation(name = "test", version = "0.0.1"))

    @Test
    fun `initialize advertises prompt and mcp capabilities`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-support-test")
        val support = support(StaticSessionFactory(stubSession()), SessionStore(storeDir))
        val agentInfo = support.initialize(plainClientInfo())
        val capabilities = agentInfo.capabilities
        assertTrue(capabilities.loadSession, "loadSession must be advertised")
        assertTrue(capabilities.promptCapabilities.image, "image prompt capability must be advertised")
        assertTrue(capabilities.promptCapabilities.embeddedContext, "embeddedContext must be advertised")
        assertFalse(capabilities.promptCapabilities.audio, "audio must not be advertised")
        assertTrue(capabilities.mcpCapabilities.http, "streamable http MCP capability must be advertised")
        assertTrue(capabilities.mcpCapabilities.sse, "classic sse MCP capability must be advertised")
        assertNull(agentInfo._meta, "a client without the declaration gets no _meta in the response")
    }

    @Test
    fun `an Air client is told about the writer guard in the initialize response`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-support-test")
        val support = support(StaticSessionFactory(stubSession()), SessionStore(storeDir))

        val airInfo = support.initialize(airClientInfo())

        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("capabilities", JsonArray(listOf(JsonPrimitive("sessionWriterGuard"))))
                    })
                })
            },
            airInfo._meta,
        )
        assertNull(support.initialize(plainClientInfo())._meta, "a non-Air client gets no key")
    }

    @Test
    fun `the Air declaration from initialize is handed to session creation and restore`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-support-test")
        val store = SessionStore(storeDir)
        store.save(
            SessionRecord(
                sessionId = "sess_0000000000000001",
                cwd = "/tmp",
                mode = "plan",
                title = "t",
                updatedAt = 1L,
            )
        )
        val airInfo = airClientInfo("loadReplayEnd")

        val createFactory = StaticSessionFactory(stubSession())
        val creator = support(createFactory, store)
        creator.initialize(airInfo)
        creator.createSession(SessionCreationParameters(cwd = "/tmp", mcpServers = emptyList()))
        assertEquals(setOf("loadReplayEnd"), createFactory.lastAir?.capabilities)

        val loadFactory = StaticSessionFactory(stubSession())
        val loader = support(loadFactory, store)
        loader.initialize(airInfo)
        loader.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/tmp", mcpServers = emptyList()),
        )
        assertEquals(setOf("loadReplayEnd"), loadFactory.lastAir?.capabilities)

        val plainFactory = StaticSessionFactory(stubSession())
        val plain = support(plainFactory, store)
        plain.initialize(plainClientInfo())
        plain.resumeSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/tmp", mcpServers = emptyList()),
        )
        assertNull(plainFactory.lastAir)
    }

    @Test
    fun `deleteSession closes session resources and is idempotent`() = runBlocking {
        val storeDir = Files.createTempDirectory("acp-agent-support-test")
        var closed = false
        val session = AgentSessionImpl(
            sessionId = SessionId("sess_0000000000000001"),
            cwd = "/tmp",
            toolRegistry = ToolRegistry(),
            config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
            llm = LlmClient("k", "http://127.0.0.1:1"),
            todayProvider = { "2026-09-04" },
            closeResources = { closed = true },
            sessionStore = SessionStore(storeDir),
        )
        val support = support(StaticSessionFactory(session), SessionStore(storeDir))
        support.createSession(SessionCreationParameters(cwd = "/tmp", mcpServers = emptyList()))

        support.deleteSession(SessionId("sess_0000000000000001"), null)
        assertTrue(closed, "expected session resources to be closed")

        val repeatDelete = support.deleteSession(SessionId("sess_0000000000000001"), null)
        val unknownDelete = support.deleteSession(SessionId("sess_0000000000000002"), null)
        assertEquals(repeatDelete, unknownDelete)
    }

    private fun stubSession(sessionId: String = "sess_0000000000000001") = AgentSessionImpl(
        sessionId = SessionId(sessionId),
        cwd = "/tmp",
        toolRegistry = ToolRegistry(),
        config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
        llm = LlmClient("k", "http://127.0.0.1:1"),
        todayProvider = { "2026-09-04" },
    )
}

private class StaticSessionFactory(private val session: AgentSessionImpl) : AgentSessionFactory {
    var lastAir: AirClient? = null

    override suspend fun create(parameters: SessionCreationParameters, airClient: AirClient?): AgentSessionImpl {
        lastAir = airClient
        return session
    }

    override suspend fun restore(
        record: SessionRecord,
        parameters: SessionCreationParameters,
        replay: Boolean,
        airClient: AirClient?,
    ): AgentSessionImpl {
        lastAir = airClient
        return session
    }
}
