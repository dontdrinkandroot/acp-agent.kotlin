package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.ToolKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.config.AgentsMdBudget
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the budget tool: it measures `<cwd>/AGENTS.md` on disk (never the
 * instructions loaded into the conversation) and reports both metrics against
 * the context's budget. Over budget is a normal result, not an error.
 */
@Pins("utility-tools", "check_agents_md_budget measures AGENTS.md against the configured budget")
class CheckAgentsMdBudgetToolTest {

    private val tool = CheckAgentsMdBudgetTool()
    private val cwd: Path = Files.createTempDirectory("acp-budget-cwd")

    private fun writeAgentsMd(bytes: ByteArray) {
        cwd.resolve("AGENTS.md").writeBytes(bytes)
    }

    private fun writeAgentsMd(text: String) = writeAgentsMd(text.toByteArray())

    private fun context(budget: AgentsMdBudget = AgentsMdBudget()) = ToolContext(
        cwd = cwd.toString(),
        client = null,
        clientCapabilities = ClientCapabilities(),
        sessionId = SessionId("sess_budget0000001"),
        fileExclusions = testExclusions(cwd.toString()),
        commandRunner = DirectCommandRunner(cwd.toString(), 600),
        agentsMdBudget = budget,
    )

    private fun result(budget: AgentsMdBudget = AgentsMdBudget()): ToolResult =
        runBlocking { tool.execute(JsonObject(emptyMap()), context(budget)) }

    @Test
    fun `tool is other kind, non-mutating, parameterless and available in every mode`() {
        assertEquals("check_agents_md_budget", tool.name)
        assertEquals(ToolKind.OTHER, tool.kind)
        assertFalse(tool.mutating)
        assertTrue(tool.modes.isEmpty())
        assertTrue(tool.targetPaths(JsonObject(emptyMap())).isEmpty(), "not path-scoped")
        assertEquals(
            """{"type":"object","properties":{},"required":[]}""",
            llmWireJson.encodeToString(tool.parameters),
        )
    }

    @Test
    fun `a file within the budget reports both metrics`() {
        writeAgentsMd("line one\nline two\nline three\n")

        assertEquals(
            "AGENTS.md: 3 lines (budget 500), 29 bytes (budget 48 KiB)",
            result().text,
        )
    }

    @Test
    fun `an exceeded budget is reported as an excess and is not an error`() {
        writeAgentsMd(("x".repeat(79) + "\n").repeat(3))

        val result = result(AgentsMdBudget(lines = 2, kib = 1))
        assertFalse(result.isError, "a measurement is not a gate")
        assertEquals(
            "AGENTS.md: 3 lines (budget 2, over by 1), 240 bytes (budget 1 KiB)",
            result.text,
        )
    }

    @Test
    fun `a budget at exactly the measured value is not over`() {
        writeAgentsMd("abc\n")

        assertEquals(
            "AGENTS.md: 1 line (budget 1), 4 bytes (budget 1 KiB)",
            result(AgentsMdBudget(lines = 1, kib = 1)).text,
        )
    }

    @Test
    fun `a byte overrun renders in the exact unit`() {
        writeAgentsMd(ByteArray(2048))

        val text = result(AgentsMdBudget(kib = 1)).text
        assertTrue(text.endsWith("2 KiB (budget 1 KiB, over by 1 KiB)"), text)
        assertFalse(text.contains("lines (budget 500, over"), "the line metric is within its budget: $text")
    }

    @Test
    fun `a missing trailing newline still counts its line`() {
        writeAgentsMd("a\nb")

        assertEquals("AGENTS.md: 2 lines (budget 500), 3 bytes (budget 48 KiB)", result().text)
    }

    @Test
    fun `a trailing newline does not add an empty line`() {
        writeAgentsMd("a\nb\n")

        assertEquals("AGENTS.md: 2 lines (budget 500), 4 bytes (budget 48 KiB)", result().text)
    }

    @Test
    fun `CRLF and a BOM are counted as bytes but not as lines`() {
        writeAgentsMd(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "a\r\nb\r\n".toByteArray())

        assertEquals(
            "AGENTS.md: 2 lines (budget 500), 9 bytes (budget 48 KiB)",
            result().text,
            "line counting splits on \\n only, bytes are the on-disk size",
        )
    }

    @Test
    fun `an empty file measures zero lines and zero bytes`() {
        writeAgentsMd(ByteArray(0))

        assertEquals("AGENTS.md: 0 lines (budget 500), 0 bytes (budget 48 KiB)", result().text)
    }

    @Test
    fun `a non-UTF-8 file still measures`() {
        writeAgentsMd(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte()))

        assertEquals("AGENTS.md: 1 line (budget 500), 3 bytes (budget 48 KiB)", result().text)
    }

    @Test
    fun `an edit is measured immediately`() {
        writeAgentsMd("a\n")
        assertEquals("AGENTS.md: 1 line (budget 500), 2 bytes (budget 48 KiB)", result().text)

        writeAgentsMd("a\nb\n")

        assertEquals(
            "AGENTS.md: 2 lines (budget 500), 4 bytes (budget 48 KiB)",
            result().text,
            "every call re-reads the file, so an edit after the first call is measured at once",
        )
    }

    @Test
    fun `the exclusion policy does not apply`() {
        writeAgentsMd("a\n")
        // The rule excludes the file from the file tools; the measurement still reads it, because
        // the system prompt already carries its content.
        cwd.resolve(".aiignore").writeText("AGENTS.md\n")

        assertEquals("AGENTS.md: 1 line (budget 500), 2 bytes (budget 48 KiB)", result().text)
    }

    @Test
    fun `a missing file is a normal answer`() {
        val result = result()

        assertFalse(result.isError)
        assertEquals("No AGENTS.md in ${cwd}", result.text)
    }

    @Test
    fun `an unreadable file is an error result`() {
        cwd.resolve("AGENTS.md").createDirectory()

        val result = result()
        assertTrue(result.isError)
        assertTrue(result.text.startsWith("Measurement failed"), result.text)
    }
}
