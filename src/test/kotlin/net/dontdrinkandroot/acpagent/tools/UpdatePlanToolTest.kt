package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.PlanEntry
import com.agentclientprotocol.model.PlanEntryPriority
import com.agentclientprotocol.model.PlanEntryStatus
import com.agentclientprotocol.model.ToolKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("plan-tracking", "Plan entries are validated strictly")
@Pins("plan-tracking", "update_plan replaces the whole plan")
class UpdatePlanToolTest {

    private val tool = UpdatePlanTool()
    private val context = ToolContext(
        cwd = "/tmp",
        client = null,
        clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
        sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
        fileExclusions = testExclusions("/tmp"),
        commandRunner = DirectCommandRunner("/tmp", 600),
    )

    @Test
    fun `tool is think kind, non-mutating and available in every mode`() {
        assertEquals("update_plan", tool.name)
        assertEquals(ToolKind.THINK, tool.kind)
        assertFalse(tool.mutating)
        assertTrue(tool.modes.isEmpty())
    }

    @Test
    fun `schema pins the nested entries items schema with enums`() {
        assertEquals(
            """{"type":"object","properties":{"entries":{"type":"array","description":"Complete list of plan entries; send all entries on every call.","items":{"type":"object","description":"A step in the execution plan.","properties":{"content":{"type":"string","description":"Description of the step."},"priority":{"type":"string","description":"Priority of the step: high (critical), medium (important), low (nice to have).","enum":["high","medium","low"]},"status":{"type":"string","description":"Status of the step; exactly one entry may be in_progress at a time.","enum":["pending","in_progress","completed"]}},"required":["content","priority","status"]}}},"required":["entries"]}""",
            llmWireJson.encodeToString(tool.parameters),
        )
    }

    @Test
    fun `valid entries are emitted and answered with Plan updated`() = runBlocking {
        var received: List<PlanEntry>? = null
        val context = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
            sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 600),
            updatePlan = { received = it },
        )
        val result = tool.execute(
            buildJsonObject {
                put("entries", buildJsonArray {
                    add(buildJsonObject {
                        put("content", "Investigate the bug")
                        put("priority", "high")
                        put("status", "pending")
                    })
                    add(buildJsonObject {
                        put("content", "Fix it")
                        put("priority", "medium")
                        put("status", "in_progress")
                    })
                })
            },
            context,
        )
        assertEquals("Plan updated.", result.text)
        assertFalse(result.isError)
        assertEquals(
            listOf(
                PlanEntry("Investigate the bug", PlanEntryPriority.HIGH, PlanEntryStatus.PENDING),
                PlanEntry("Fix it", PlanEntryPriority.MEDIUM, PlanEntryStatus.IN_PROGRESS),
            ),
            received,
        )
    }

    @Test
    fun `entries with empty content are rejected`() = runBlocking {
        var emitted = false
        val context = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
            sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 600),
            updatePlan = { emitted = true },
        )
        val result = tool.execute(
            buildJsonObject {
                put("entries", buildJsonArray {
                    add(buildJsonObject {
                        put("content", "")
                        put("priority", "low")
                        put("status", "pending")
                    })
                })
            },
            context,
        )
        assertTrue(result.isError)
        assertFalse(emitted, "nothing must be emitted for invalid entries")
    }

    @Test
    fun `entries with whitespace-only content are rejected`() = runBlocking {
        var emitted = false
        val context = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
            sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 600),
            updatePlan = { emitted = true },
        )
        val result = tool.execute(
            buildJsonObject {
                put("entries", buildJsonArray {
                    add(buildJsonObject {
                        put("content", "   \n\t ")
                        put("priority", "low")
                        put("status", "pending")
                    })
                })
            },
            context,
        )
        assertTrue(result.isError)
        assertFalse(emitted, "nothing must be emitted for invalid entries")
    }

    @Test
    fun `invalid priority or status values are rejected`() = runBlocking {
        val context = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
            sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 600),
        )
        for (entry in listOf(
            buildJsonObject {
                put("content", "Step"); put("priority", "urgent"); put("status", "pending")
            },
            buildJsonObject {
                put("content", "Step"); put("priority", "high"); put("status", "ongoing")
            },
        )) {
            val result = tool.execute(
                buildJsonObject { put("entries", buildJsonArray { add(entry) }) },
                context,
            )
            assertTrue(result.isError, "invalid entry must be rejected: $entry")
        }
    }

    @Test
    fun `missing entries argument is rejected`() = runBlocking {
        val context = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = com.agentclientprotocol.model.ClientCapabilities(),
            sessionId = com.agentclientprotocol.model.SessionId("sess_plantool000001"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 600),
        )
        val result = tool.execute(buildJsonObject { }, context)
        assertTrue(result.isError)
    }
}
