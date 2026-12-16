package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The `.aiignore` chain end to end: the session cwd is the chain root unless a
 * configured tier above it moves the root up; a rule file above the outermost
 * trusted directory is never read; a tier inside the cwd does not move the
 * root; a tree mutation holding a write-excluded entry is refused; and the
 * policy files are visible while every mutation of them is refused.
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("file-tools", "Excluded files are unreachable through the file tools")
@Pins("file-tools", "The .aiignore chain supplies the project's exclusion rules")
@Pins("file-tools", "The policy files are readable but never writable")
class E2eAiIgnoreChainTest : E2eAgentTest() {

    private fun toolCall(events: List<Event>): SessionUpdate.ToolCall =
        events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
            .filterIsInstance<SessionUpdate.ToolCall>()
            .single()

    private fun toolCallResult(events: List<Event>, toolCallId: ToolCallId): SessionUpdate.ToolCallUpdate =
        events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
            .filterIsInstance<SessionUpdate.ToolCallUpdate>()
            .last { it.toolCallId == toolCallId }

    private fun File.aiignore(vararg lines: String): File {
        resolve(".aiignore").writeText(lines.joinToString("\n", postfix = "\n"))
        return this
    }

    @Test
    fun `a rule file in a configured tier above the project governs it`() = runBlocking {
        withE2eAgent("chain-tier", { projectDir ->
            // The project sits directly inside the configured tier, so the
            // tier's rule file roots the chain and can exclude the cwd itself -
            // every file tool then refuses its content.
            val sessionDir = projectDir.resolve("proj").apply { mkdirs() }
            projectDir.aiignore("proj/")
            sessionDir.resolve("notes.txt").writeText("protected content")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("read_file", readFileArgs(sessionDir.resolve("notes.txt").absolutePath)),
            )
        }) {
            val sessionDir = projectDir.resolve("proj")
            val connection = connect(
                configJson = """{"permissions": {"readableDirectories": ["${projectDir.absolutePath}"]}}""",
            )
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, sessionDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the notes")))
                assertEndTurn(events)

                val result = toolCallResult(events, toolCall(events).toolCallId)
                assertEquals(ToolCallStatus.FAILED, result.status)
                val output = result.rawOutput.toString()
                assertTrue(output.contains("excluded from tool access"), output)
                assertTrue(output.contains("proj/"), output)
                assertTrue(output.contains(".aiignore"), output)
                assertFalse(output.contains("protected content"), output)
                assertTrue(ops.permissionRequests.isEmpty(), "the refusal must not prompt permission")
                println("[ok] the tier's .aiignore governed the project")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `a stray aiignore in the project's parent is inert`() = runBlocking {
        // The harness project sits directly in /tmp, so the inert parent is a
        // dedicated directory - a file planted in /tmp would be a global side
        // effect. Without a tier, the session cwd is its own chain root and the
        // parent's rule file is never read.
        withE2eAgent("chain-parent-inert", { projectDir ->
            val parent = projectDir.resolve("chain-parent")
            val sessionDir = parent.resolve("proj").apply { mkdirs() }
            parent.aiignore("proj/")
            sessionDir.resolve("notes.txt").writeText("reachable content")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("read_file", readFileArgs("${sessionDir.absolutePath}/notes.txt"))
            )
        }) {
            val sessionDir = File(projectDir, "chain-parent/proj")
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, sessionDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the notes")))
                assertEndTurn(events)

                val result = toolCallResult(events, toolCall(events).toolCallId)
                assertEquals(ToolCallStatus.COMPLETED, result.status)
                assertTrue(result.rawOutput.toString().contains("reachable content"), result.rawOutput.toString())
                assertTrue(ops.permissionRequests.isEmpty(), "an in-project read must not ask permission")
                println("[ok] the parent's .aiignore was inert")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `a tier inside the cwd does not move the chain root`() = runBlocking {
        withE2eAgent("chain-inner-tier", { projectDir ->
            // The tier is configured *inside* the cwd: its rule file does not
            // lie on the judged path's ancestry, so it neither excludes the
            // sibling nor replaces the cwd as chain root.
            projectDir.resolve("tier").apply { mkdirs() }.aiignore("sibling/")
            projectDir.resolve("sibling").apply { mkdirs() }.resolve("notes.txt").writeText("sibling content")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("read_file", readFileArgs("${projectDir.absolutePath}/sibling/notes.txt")),
            )
        }) {
            val connection = connect(
                configJson = """{"permissions": {"readableDirectories": ["${projectDir.absolutePath}/tier"]}}""",
            )
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                val events = collectPrompt(session, listOf(ContentBlock.Text("Read the sibling file")))
                assertEndTurn(events)

                val result = toolCallResult(events, toolCall(events).toolCallId)
                assertEquals(ToolCallStatus.COMPLETED, result.status)
                assertTrue(result.rawOutput.toString().contains("sibling content"), result.rawOutput.toString())
                println("[ok] a tier inside the cwd did not lift its rule onto a sibling tree")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `a tree mutation holding an excluded entry is refused`() = runBlocking {
        withE2eAgent("chain-tree-gate", { projectDir ->
            // The rule is anchored at its own file's directory (`victim/cache`
            // below the project root), not at the deleted tree's root.
            projectDir.aiignore("victim/cache/")
            projectDir.resolve("victim/cache").apply { mkdirs() }
            projectDir.resolve("victim/notes.txt").writeText("visible")
            MockOpenAiServer(
                "unused",
                toolCall = MockToolCall("delete_directory", pathArgs(projectDir.resolve("victim").absolutePath)),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                val events = collectPrompt(session, listOf(ContentBlock.Text("Delete the victim tree")))
                assertEndTurn(events)

                val result = toolCallResult(events, toolCall(events).toolCallId)
                assertEquals(ToolCallStatus.FAILED, result.status)
                val output = result.rawOutput.toString()
                assertTrue(output.contains("victim/cache"), output)
                assertTrue(output.contains("victim/cache/"), output)
                assertTrue(projectDir.resolve("victim/cache").isDirectory, "the refused tree must stay untouched")
                assertTrue(projectDir.resolve("victim/notes.txt").isFile, "the refused tree must stay untouched")
                println("[ok] delete_directory refused the tree holding an excluded entry")
            } finally {
                connection.close()
            }
        }
    }

    @Test
    fun `the policy files appear in results but refuse every mutation`() = runBlocking {
        withE2eAgent("chain-policy-files", { projectDir ->
            projectDir.aiignore("build/")
            projectDir.resolve(".ddr-acp-agent").apply { mkdirs() }.resolve("run.json")
                .writeText("""{"test":{"command":"echo hi"}}""")
            MockOpenAiServer(
                "unused",
                toolCalls = listOf(
                    MockToolCall("list_dir", pathArgs(projectDir.resolve(".ddr-acp-agent").absolutePath)),
                    MockToolCall(
                        "delete_file",
                        pathArgs(projectDir.resolve(".ddr-acp-agent/run.json").absolutePath),
                    ),
                    null,
                ),
            )
        }) {
            val connection = connect()
            try {
                connection.client.initialize(testClientInfo())
                val ops = TestClientOperations()
                val session = newSession(connection.client, projectDir, ops)
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("build"))
                val events = collectPrompt(session, listOf(ContentBlock.Text("Inspect and remove the policy files")))
                assertEndTurn(events)

                val results = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                    .filterIsInstance<SessionUpdate.ToolCallUpdate>()
                    .filter { it.status == ToolCallStatus.COMPLETED || it.status == ToolCallStatus.FAILED }
                assertEquals(2, results.size, "expected a list and a refused delete")
                val listing = results[0].rawOutput.toString()
                assertTrue(listing.contains("run.json"), "the policy file must be visible: $listing")
                val delete = results[1]
                assertEquals(ToolCallStatus.FAILED, delete.status)
                assertTrue(
                    delete.rawOutput.toString().contains("excluded from tool access"),
                    delete.rawOutput.toString()
                )
                assertTrue(
                    projectDir.resolve(".ddr-acp-agent/run.json").isFile,
                    "the policy file must survive the refused delete",
                )
                println("[ok] the policy files were visible and the mutation was refused")
            } finally {
                connection.close()
            }
        }
    }
}
