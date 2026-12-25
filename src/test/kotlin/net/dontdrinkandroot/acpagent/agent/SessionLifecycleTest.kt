package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.client.ClientInfo
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.Secret
import net.dontdrinkandroot.acpagent.config.sessionStoreDir
import net.dontdrinkandroot.acpagent.llm.LlmClient
import net.dontdrinkandroot.acpagent.spec.Pins
import net.dontdrinkandroot.acpagent.tools.ToolRegistry
import java.nio.file.Files
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.*

@Pins("agent-process", "Shutdown flushes the live sessions")
@Pins("mcp-consumption", "A session's server connections end with it")
@Pins("session-lifecycle", "A new session has a minted id and is tracked as open")
@Pins("session-lifecycle", "An ended session refuses further work")
@Pins("session-lifecycle", "Client-supplied session ids are validated before any file access")
@Pins("session-lifecycle", "Delete removes the record and closes the session's resources")
@Pins("session-lifecycle", "Restore refusals are distinct")
@Pins("session-lifecycle", "The open-session marker tracks liveness only")
@Pins("session-lifecycle", "The record is persisted at every durable point")
@Pins("session-lifecycle", "The session cwd must be a usable directory")
@Pins("session-lifecycle", "The session list filters, sorts and formats")
@Pins("session-lifecycle", "Sessions are scoped to the profile")
class SessionLifecycleTest {

    private val storeDir = Files.createTempDirectory("acp-agent-lifecycle-test")
    private val store = SessionStore(storeDir)

    private fun session(sessionId: String, cwd: String, restored: SessionRecord? = null, replay: Boolean = false) =
        AgentSessionImpl(
            sessionId = SessionId(sessionId),
            cwd = cwd,
            toolRegistry = ToolRegistry(),
            config = Config(Secret("k"), "m", "http://127.0.0.1:1"),
            llm = LlmClient("k", "http://127.0.0.1:1"),
            todayProvider = { "2026-09-04" },
            sessionStore = store,
            restored = restored,
            replayOnLoad = replay,
        )

    private fun record(
        sessionId: String = "sess_0000000000000001",
        cwd: String = "/project",
        mode: String = "plan",
        title: String = "Fix the bug",
    ) = SessionRecord(
        sessionId = sessionId,
        cwd = cwd,
        mode = mode,
        title = title,
        updatedAt = 1_700_000_000_000,
        history = wireHistory(userMessage(title)),
    )

    /**
     * The lifecycle scenarios drive sessions with synthetic working directories
     * (`/project`), so the cwd gate is defaulted off here; the gate itself is
     * pinned by `SessionCwdTest` and by the `createSession rejects a cwd` test
     * below, which passes the real check.
     */
    private fun support(
        zoneId: ZoneId = ZoneId.of("UTC"),
        cwdProblem: (String) -> String? = { null },
        store: SessionStore = this.store,
    ): Pair<AgentSupportImpl, DelegatingSessionFactory> {
        val factory = DelegatingSessionFactory { sessionId, cwd, restored, replay ->
            session(sessionId, cwd, restored, replay)
        }
        return AgentSupportImpl(factory, store, zoneId, cwdProblem) to factory
    }

    @Test
    fun `initialize advertises loadSession, list, resume, delete and close capabilities`() {
        runBlocking {
            val (support, _) = support()
            val info = support.initialize(
                ClientInfo(
                    protocolVersion = 1,
                    implementation = Implementation(name = "test", version = "0"),
                )
            )
            assertTrue(info.capabilities.loadSession)
            val capabilities = info.capabilities.sessionCapabilities
            assertNotNull(capabilities.list)
            assertNotNull(capabilities.resume)
            assertNotNull(capabilities.delete)
            assertNotNull(capabilities.close)
        }
    }

    @Test
    fun `a session without a user message writes no record`() = runBlocking {
        val (support, _) = support()
        val created = support.createSession(SessionCreationParameters(cwd = "/project", mcpServers = emptyList()))
        created.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"), null)
        assertNull(store.load(created.sessionId.value), "early mode changes must not write a record")

        created.close(null)
        assertNull(store.load(created.sessionId.value), "close must not write a record without a user message")
    }

    @Test
    fun `mode changes persist the session record once a user message exists`() = runBlocking {
        val (support, _) = support()
        val created = support.createSession(SessionCreationParameters(cwd = "/project", mcpServers = emptyList()))
        created.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"), null)
        // The dead LLM port makes the turn fail after the user message was appended; the
        // interrupted-turn persist must carry the early mode change.
        runCatching { created.prompt(listOf(ContentBlock.Text("Hello"))).collect { } }

        val record = store.load(created.sessionId.value)
        assertNotNull(record)
        assertEquals("/project", record.cwd)
        assertEquals("build", record.mode)
        assertEquals("m", record.model)
        assertEquals("Hello", record.title)
    }

    @Test
    fun `restored mode and title are kept in later persists`() = runBlocking {
        val (support, _) = support()
        store.save(record())
        val restored = support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )
        val option = restored.configOptions.single() as SessionConfigOption.Select
        assertEquals("plan", option.currentValue.value)

        restored.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("bash"), null)
        val record = store.load("sess_0000000000000001")
        assertNotNull(record)
        assertEquals("bash", record.mode)
        assertEquals("Fix the bug", record.title)
        assertEquals("/project", record.cwd)
    }

    @Test
    fun `restored mode falls back to plan for a corrupt record`() {
        val s = session("sess_0000000000000001", "/project", restored = record(mode = "nonsense"))
        val option = s.configOptions.single() as SessionConfigOption.Select
        assertEquals("plan", option.currentValue.value)
    }

    @Test
    fun `delete removes the record, closes resources and refuses later work`() = runBlocking {
        val (support, _) = support()
        val created = support.createSession(SessionCreationParameters(cwd = "/project", mcpServers = emptyList()))
        store.save(record(sessionId = created.sessionId.value))
        assertNotNull(store.load(created.sessionId.value))

        support.deleteSession(SessionId(created.sessionId.value), null)
        assertEquals(null, store.load(created.sessionId.value))

        // A deleted session refuses work with -32002 (issue #21) instead of
        // running a turn whose persistence is silently dropped.
        val error = assertFailsWith<JsonRpcException> { created.setMode(SessionModeId("plan"), null) }
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code)
        assertEquals(null, store.load(created.sessionId.value), "a refused call must not resurrect the record")
        assertTrue(support.listSessions(null, null, null).toList().isEmpty())
    }

    @Test
    fun `loadSession rejects invalid, unknown and mismatched requests`() {
        runBlocking {
            val (support, _) = support()
            store.save(record())

            fun error(block: suspend () -> Unit) {
                val e = assertFailsWith<JsonRpcException> { runBlocking { block() } }
                assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, e.code)
            }

            error {
                support.loadSession(
                    SessionId("sess_not-a-valid-id"),
                    SessionCreationParameters(cwd = "/project", mcpServers = emptyList())
                )
            }
            error {
                support.loadSession(
                    SessionId("sess_9999999999999999"),
                    SessionCreationParameters(cwd = "/project", mcpServers = emptyList())
                )
            }
            error {
                support.loadSession(
                    SessionId("sess_0000000000000001"),
                    SessionCreationParameters(cwd = "/elsewhere", mcpServers = emptyList())
                )
            }

            support.loadSession(
                SessionId("sess_0000000000000001"),
                SessionCreationParameters(cwd = "/project", mcpServers = emptyList())
            )
            error {
                support.loadSession(
                    SessionId("sess_0000000000000001"),
                    SessionCreationParameters(cwd = "/project", mcpServers = emptyList())
                )
            }
        }
    }

    @Test
    fun `resumeSession restores without replay and rejects the same cases`() = runBlocking {
        val (support, factory) = support()
        store.save(record())

        val resumed = support.resumeSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )
        val recorded = factory.lastRestore
        assertNotNull(recorded)
        assertEquals(false, recorded.second)
        assertEquals(SessionId("sess_0000000000000001"), resumed.sessionId)

        val e = assertFailsWith<JsonRpcException> {
            runBlocking {
                support.resumeSession(
                    SessionId("sess_0000000000000001"),
                    SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
                )
            }
        }
        assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, e.code)
    }

    @Test
    fun `sessions are scoped to the profile`() = runBlocking {
        val stateRoot = Files.createTempDirectory("acp-agent-profile-isolation")
        val env = mapOf("XDG_STATE_HOME" to stateRoot.toString())
        val home = Files.createTempDirectory("acp-agent-profile-home")
        val defaultStore = SessionStore(sessionStoreDir(null, env, home))
        val workStore = SessionStore(sessionStoreDir("work", env, home))
        val (defaultSupport, _) = support(store = defaultStore)
        val (workSupport, _) = support(store = workStore)
        val parameters = SessionCreationParameters(cwd = "/project", mcpServers = emptyList())

        defaultStore.save(record("sess_0000000000000001", title = "Default session"))
        workStore.save(record("sess_0000000000000002", title = "Work session"))

        assertEquals(
            listOf("sess_0000000000000001"),
            defaultSupport.listSessions("/project", null, null).map { it.sessionId.value }.toList(),
        )
        assertEquals(
            listOf("sess_0000000000000002"),
            workSupport.listSessions("/project", null, null).map { it.sessionId.value }.toList(),
        )

        for (block in listOf<suspend () -> Unit>(
            { workSupport.loadSession(SessionId("sess_0000000000000001"), parameters) },
            { workSupport.resumeSession(SessionId("sess_0000000000000001"), parameters) },
        )) {
            val error = assertFailsWith<JsonRpcException> { block() }
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, error.code)
            assertTrue(
                error.message.orEmpty().contains("unknown session"),
                "a foreign profile's id must be unknown, got: ${error.message}",
            )
        }

        workSupport.deleteSession(SessionId("sess_0000000000000001"), null)
        assertNotNull(
            defaultStore.load("sess_0000000000000001"),
            "deleting through another profile must not remove the record",
        )
        Unit
    }

    @Test
    fun `listSessions filters by cwd and sorts most recent first`() = runBlocking {
        store.save(record("sess_0000000000000001", cwd = "/project-a", title = "Old").copy(updatedAt = 1_000))
        store.save(record("sess_0000000000000002", cwd = "/project-a", title = "New").copy(updatedAt = 2_000))
        store.save(record("sess_0000000000000003", cwd = "/project-b", title = "Other").copy(updatedAt = 3_000))

        val (support, _) = support()

        val all = support.listSessions(null, null, null).toList()
        assertEquals(
            listOf("sess_0000000000000003", "sess_0000000000000002", "sess_0000000000000001"),
            all.map { it.sessionId.value })

        val filtered = support.listSessions("/project-a", null, null).toList()
        assertEquals(listOf("sess_0000000000000002", "sess_0000000000000001"), filtered.map { it.sessionId.value })
        assertEquals("/project-a", filtered.first().cwd)
        assertEquals("New", filtered.first().title)
        assertNotNull(filtered.first().updatedAt)

        assertTrue(support.listSessions("/elsewhere", null, null).toList().isEmpty())
    }

    @Test
    fun `listSessions renders updatedAt with a numeric local offset`() = runBlocking {
        val summerMillis = OffsetDateTime.parse("2026-07-01T12:00:00.123+02:00").toInstant().toEpochMilli()
        val winterMillis = OffsetDateTime.parse("2026-01-15T12:00:00.456+01:00").toInstant().toEpochMilli()
        store.save(record("sess_0000000000000001").copy(updatedAt = summerMillis))
        store.save(record("sess_0000000000000002").copy(updatedAt = winterMillis))

        val (support, _) = support(ZoneId.of("Europe/Berlin"))
        val listed = support.listSessions(null, null, null).associateBy { it.sessionId.value }

        assertEquals("2026-07-01T12:00:00.123+02:00", listed.getValue("sess_0000000000000001").updatedAt)
        assertEquals("2026-01-15T12:00:00.456+01:00", listed.getValue("sess_0000000000000002").updatedAt)
    }

    @Test
    fun `listSessions never renders a Z suffix`() = runBlocking {
        store.save(record().copy(updatedAt = 1_700_000_000_000))

        val (support, _) = support(ZoneOffset.UTC)
        val updatedAt = assertNotNull(support.listSessions(null, null, null).single().updatedAt)

        assertEquals("2023-11-14T22:13:20.000+00:00", updatedAt)
        assertFalse(updatedAt.endsWith("Z"))
        assertEquals(1_700_000_000_000, OffsetDateTime.parse(updatedAt).toInstant().toEpochMilli())
    }

    @Test
    fun `listSessions marks only the sessions open in this process`() = runBlocking {
        store.save(record("sess_0000000000000001", cwd = "/project-a", title = "Open"))
        store.save(record("sess_0000000000000002", cwd = "/project-a", title = "Closed"))

        val (support, _) = support()
        support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project-a", mcpServers = emptyList()),
        )

        val listed = support.listSessions(null, null, null).associateBy { it.sessionId.value }
        assertEquals(ACTIVE_SESSION_META, listed.getValue("sess_0000000000000001")._meta)
        assertNull(listed.getValue("sess_0000000000000002")._meta, "a session not open here carries no marker")
    }

    @Test
    fun `closing a session clears its marker and frees the id for a later load`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val sessionId = SessionId("sess_0000000000000001")
        val parameters = SessionCreationParameters(cwd = "/project", mcpServers = emptyList())
        val session = support.loadSession(sessionId, parameters)
        assertEquals(ACTIVE_SESSION_META, support.listSessions(null, null, null).single()._meta)

        session.close(null)

        assertNull(support.listSessions(null, null, null).single()._meta, "a closed session must not stay marked open")
        assertNotNull(
            support.loadSession(sessionId, parameters),
            "a closed session must be loadable again instead of reporting 'already active'",
        )
        Unit
    }

    @Test
    fun `deleting a session clears its marker and frees the id`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val sessionId = SessionId("sess_0000000000000001")
        support.loadSession(sessionId, SessionCreationParameters(cwd = "/project", mcpServers = emptyList()))

        support.deleteSession(sessionId, null)

        assertTrue(
            support.listSessions(null, null, null).toList().isEmpty(),
            "a deleted session must disappear from the list (record removed, no stale marker)",
        )
    }

    @Test
    fun `a session that already released itself notifies a late callback immediately`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val session = support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        ) as AgentSessionImpl
        session.close(null)

        var notified = 0
        session.onSessionReleased { notified++ }

        assertEquals(1, notified, "a late registration must not miss the release event")
    }

    @Test
    fun `work on a deleted session is refused with -32002`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val sessionId = SessionId("sess_0000000000000001")
        val session = support.loadSession(
            sessionId,
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )

        support.deleteSession(sessionId, null)

        val error = assertFailsWith<JsonRpcException> {
            session.prompt(listOf(ContentBlock.Text("still there?"))).collect { }
        }
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code, "a deleted session must answer -32002")
        assertFailsWith<JsonRpcException> { session.setMode(SessionModeId("build"), null) }
        assertNull(store.load(sessionId.value), "a refused turn must not resurrect the record")
    }

    @Test
    fun `work on a closed session is refused with -32002, closing stays idempotent`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val session = support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )

        session.close(null)
        session.close(null)

        val error = assertFailsWith<JsonRpcException> {
            session.prompt(listOf(ContentBlock.Text("still there?"))).collect { }
        }
        assertEquals(JsonRpcErrorCode.RESOURCE_NOT_FOUND.code, error.code, "a closed session must answer -32002")
    }

    @Test
    fun `persistAllSessions flushes every live session and leaves the others untouched`() = runBlocking {
        store.save(record("sess_0000000000000001", title = "Live"))
        store.save(record("sess_0000000000000002", title = "Not open here"))
        val (support, _) = support()
        support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )

        support.persistAllSessions()

        assertTrue(
            store.load("sess_0000000000000001")!!.updatedAt > 1_700_000_000_000,
            "the open session must be flushed to its record (issue #17)",
        )
        assertEquals(
            1_700_000_000_000,
            store.load("sess_0000000000000002")!!.updatedAt,
            "a session that is not open in this process must not be rewritten",
        )
    }

    @Test
    fun `an interrupted turn persists what it did before it was interrupted`() = runBlocking {
        store.save(record())
        val (support, _) = support()
        val session = support.loadSession(
            SessionId("sess_0000000000000001"),
            SessionCreationParameters(cwd = "/project", mcpServers = emptyList()),
        )
        // The test config points the LLM at a closed port, so the turn dies after
        // the user message was appended - the shape a cancel leaves behind.
        runCatching { session.prompt(listOf(ContentBlock.Text("interrupted prompt"))).collect { } }

        assertEquals(
            "interrupted prompt",
            store.load("sess_0000000000000001")?.history
                ?.map { historyItemFromWire(it) }
                ?.filterIsInstance<HistoryItem.UserMessage>()
                ?.last()?.textOrNull(),
            "an interrupted turn must persist instead of dropping its history (issue #17)",
        )
    }

    @Test
    fun `listSessions tolerates a missing state directory`() = runBlocking {
        val emptyStore = SessionStore(Files.createTempDirectory("acp-agent-empty").resolve("does-not-exist"))
        val support = AgentSupportImpl(
            DelegatingSessionFactory { sessionId, cwd, restored, replay -> session(sessionId, cwd, restored, replay) },
            emptyStore,
            cwdProblem = { null },
        )
        assertTrue(support.listSessions(null, null, null).toList().isEmpty())
    }

    @Test
    fun `loadSession and resumeSession refuse an unusable cwd`() = runBlocking {
        val (support, _) = support(cwdProblem = ::sessionCwdProblem)
        store.save(record())
        val missing = Files.createTempDirectory("acp-agent-lifecycle-test").resolve("gone").toFile().absolutePath

        for (block in listOf<suspend () -> Unit>(
            {
                support.loadSession(
                    SessionId("sess_0000000000000001"),
                    SessionCreationParameters(missing, emptyList())
                )
            },
            {
                support.resumeSession(
                    SessionId("sess_0000000000000001"),
                    SessionCreationParameters(missing, emptyList())
                )
            },
        )) {
            val error = assertFailsWith<JsonRpcException> { block() }
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, error.code)
            assertTrue(
                error.message.orEmpty().contains("does not exist"),
                "the refusal must name the cwd, got: ${error.message}",
            )
        }
        assertTrue(support.listSessions(null, null, null).toList().size == 1, "the record must survive a refusal")

        // An unknown id keeps its own refusal instead of reporting a cwd problem.
        val unknown = assertFailsWith<JsonRpcException> {
            support.loadSession(SessionId("sess_9999999999999999"), SessionCreationParameters(missing, emptyList()))
        }
        assertTrue(unknown.message.orEmpty().contains("unknown session"), unknown.message)
    }

    @Test
    fun `createSession rejects a cwd that is not an existing directory`() = runBlocking {
        val (support, _) = support(cwdProblem = ::sessionCwdProblem)
        val missing = Files.createTempDirectory("acp-agent-lifecycle-test").resolve("gone").toFile().absolutePath

        for (cwd in listOf("", "relative/project", missing)) {
            val error = assertFailsWith<JsonRpcException> {
                support.createSession(SessionCreationParameters(cwd = cwd, mcpServers = emptyList()))
            }
            assertEquals(JsonRpcErrorCode.INVALID_PARAMS.code, error.code, "cwd \"$cwd\" must be refused")
        }
        assertTrue(support.listSessions(null, null, null).toList().isEmpty(), "a refused cwd must not create a record")
    }
}

private class DelegatingSessionFactory(
    private val newSession: (sessionId: String, cwd: String, restored: SessionRecord?, replay: Boolean) -> AgentSessionImpl,
) : AgentSessionFactory {

    var lastRestore: Pair<SessionRecord, Boolean>? = null
    var lastCreated: AgentSessionImpl? = null

    override suspend fun create(parameters: SessionCreationParameters): AgentSessionImpl {
        val session = newSession(randomSessionId(), parameters.cwd, null, false)
        lastCreated = session
        return session
    }

    override suspend fun restore(
        record: SessionRecord,
        parameters: SessionCreationParameters,
        replay: Boolean
    ): AgentSessionImpl {
        lastRestore = record to replay
        return newSession(record.sessionId, record.cwd, record, replay)
    }
}
