package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.client.ClientOperationsFactory
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.protocol.AcpExpectedError
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.agent.SessionRecord
import net.dontdrinkandroot.acpagent.config.APP_STATE_DIR
import net.dontdrinkandroot.acpagent.config.SESSIONS_DIR_NAME
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/**
 * Black-box profile isolation over two agent processes sharing one XDG state home: the
 * default profile and `--profile work` keep separate session stores, foreign ids behave as
 * unknown and `/info` names the active profile and its store.
 */
@OptIn(UnstableApi::class)
@Pins("configuration", "Session state lives in the XDG state home")
@Pins("session-lifecycle", "Sessions are scoped to the profile")
@Pins("agent-process", "The profile and the session store are reported by /info")
class E2eProfileIsolationTest : E2eAgentTest() {

    private fun agentText(events: List<Event>): String =
        events.filterIsInstance<Event.SessionUpdateEvent>()
            .map { it.update }
            .filterIsInstance<SessionUpdate.AgentMessageChunk>()
            .joinToString("") { (it.content as ContentBlock.Text).text }

    @Test
    fun `e2e two profiles sharing a state home keep their sessions apart`() = runBlocking {
        withE2eAgent("profile-isolation", MockOpenAiServer("unused", textOnly = true)) {
            val workStoreDir = stateDir.resolve(APP_STATE_DIR)
                .resolve(SESSIONS_DIR_NAME)
                .resolve("work")

            fun writeRecord(directory: Path, id: String, title: String) {
                Files.createDirectories(directory)
                Files.writeString(
                    directory.resolve("$id.json"),
                    llmWireJson.encodeToString(
                        SessionRecord(
                            sessionId = id,
                            cwd = projectDir.absolutePath,
                            mode = "plan",
                            title = title,
                            updatedAt = System.currentTimeMillis(),
                        )
                    ),
                )
            }

            // Records in both previous layouts are ignored by every profile.
            val legacyId = "sess_aaaaaaaaaaaaaaaa"
            writeRecord(
                stateDir.resolve(APP_STATE_DIR).resolve(SESSIONS_DIR_NAME),
                legacyId,
                "Legacy shared record",
            )
            val previousLayoutId = "sess_bbbbbbbbbbbbbbbb"
            writeRecord(
                stateDir.resolve(APP_STATE_DIR)
                    .resolve("profiles")
                    .resolve("work")
                    .resolve(SESSIONS_DIR_NAME),
                previousLayoutId,
                "Previous profile-tree record",
            )

            val defaultConnection = connect()
            val workConnection = connect(profile = "work")
            try {
                defaultConnection.client.initialize(testClientInfo())
                workConnection.client.initialize(testClientInfo())

                val defaultSession = newSession(defaultConnection.client, projectDir, TestClientOperations())
                assertEndTurn(collectPrompt(defaultSession, listOf(ContentBlock.Text("Default profile"))))
                val defaultId = defaultSession.sessionId

                val workSession = newSession(workConnection.client, projectDir, TestClientOperations())
                assertEndTurn(collectPrompt(workSession, listOf(ContentBlock.Text("Work profile"))))
                val workId = workSession.sessionId

                for (ignoredId in listOf(legacyId, previousLayoutId)) {
                    assertFailsWith<AcpExpectedError>("loading record $ignoredId from a previous layout must fail") {
                        workConnection.client.loadSession(
                            SessionId(ignoredId),
                            SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                            ClientOperationsFactory { _, _ -> TestClientOperations() },
                        )
                    }
                }

                assertEquals(
                    listOf(defaultId),
                    defaultConnection.client.listSessions(projectDir.absolutePath).toList().map { it.sessionId },
                    "the default profile must list only its own session (and no legacy records)",
                )
                assertEquals(
                    listOf(workId),
                    workConnection.client.listSessions(projectDir.absolutePath).toList().map { it.sessionId },
                    "the work profile must list only its own session (and no legacy records)",
                )
                assertTrue(Files.exists(sessionsStoreDir.resolve("${defaultId.value}.json")))
                assertTrue(Files.exists(workStoreDir.resolve("${workId.value}.json")))

                // A foreign profile's id is unknown to load, and delete leaves it untouched.
                assertFailsWith<AcpExpectedError>("loading a foreign profile's session must fail") {
                    workConnection.client.loadSession(
                        defaultId,
                        SessionCreationParameters(cwd = projectDir.absolutePath, mcpServers = emptyList()),
                        ClientOperationsFactory { _, _ -> TestClientOperations() },
                    )
                }
                workConnection.client.deleteSession(defaultId)
                assertTrue(
                    Files.exists(sessionsStoreDir.resolve("${defaultId.value}.json")),
                    "deleting through another profile must not remove the record",
                )
                assertEquals(
                    listOf(defaultId),
                    defaultConnection.client.listSessions(projectDir.absolutePath).toList().map { it.sessionId },
                )

                val defaultInfo = agentText(collectPrompt(defaultSession, listOf(ContentBlock.Text("/info"))))
                assertContains(defaultInfo, "- Profile: default")
                assertContains(defaultInfo, "- Session store: `${sessionsStoreDir}`")
                val workInfo = agentText(collectPrompt(workSession, listOf(ContentBlock.Text("/info"))))
                assertContains(workInfo, "- Profile: work")
                assertContains(workInfo, "- Session store: `${workStoreDir}`")
                println("[ok] profiles isolated: own lists, foreign id unknown, foreign delete untouched, /info names profile and store")
            } finally {
                defaultConnection.close()
                workConnection.close()
            }
        }
    }
}
