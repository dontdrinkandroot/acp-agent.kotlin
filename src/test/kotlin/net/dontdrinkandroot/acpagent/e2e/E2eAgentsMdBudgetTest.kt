package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.ContentBlock
import com.agentclientprotocol.model.SessionUpdate
import com.agentclientprotocol.model.ToolCallContent
import com.agentclientprotocol.model.ToolCallStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File

/**
 * The AGENTS.md budget tool end to end: in plan mode the call runs prompt-free
 * (it declares no targets and is non-mutating), measures the session's file and
 * compares it against the budget the agent resolved from `config.json`.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("utility-tools", "check_agents_md_budget measures AGENTS.md against the configured budget")
class E2eAgentsMdBudgetTest : E2eAgentTest() {

    @Test
    fun `e2e check_agents_md_budget in plan mode measures the session file prompt-free`() = runBlocking {
        withE2eAgent(
            "agents-md-budget",
            { projectDir ->
                // Written before the agent starts, so the prompt loader and the tool read the
                // same file; the budget below (2 lines) makes the 3-line file over budget.
                File(projectDir, "AGENTS.md").writeText("a\nb\nc\n")
                MockOpenAiServer(
                    "unused",
                    toolCall = MockToolCall("check_agents_md_budget", buildJsonObject { }),
                )
            },
        ) {
            val connection = connect(configJson = """{"tools": {"agentsMdBudget": {"lines": 2}}}""")
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)

                val events = collectPrompt(session, listOf(ContentBlock.Text("Check the AGENTS.md budget.")))
                assertEndTurn(events)

                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val completed = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .single { it.status == ToolCallStatus.COMPLETED }
                val contentText = completed.content.orEmpty()
                    .filterIsInstance<ToolCallContent.Content>()
                    .mapNotNull { (it.content as? ContentBlock.Text)?.text }
                    .joinToString("\n")
                assertEquals(
                    "AGENTS.md: 3 lines (budget 2, over by 1), 6 bytes (budget 48 KiB)",
                    contentText,
                    "the overrun must be reported as an excess, not as an error result",
                )
                assertTrue(
                    ops.permissionRequests.isEmpty(),
                    "check_agents_md_budget is non-mutating and must not request permission, got ${ops.permissionRequests}",
                )

                println("[ok] check_agents_md_budget measured AGENTS.md without a permission prompt")
            } finally {
                connection.close()
            }
        }
    }
}
