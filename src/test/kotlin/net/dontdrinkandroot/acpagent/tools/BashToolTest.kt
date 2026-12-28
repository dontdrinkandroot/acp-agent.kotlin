package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.SessionId
import kotlinx.coroutines.*
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import kotlin.test.*

@Pins("agent-turn", "Cancellation ends the turn as cancelled and reaches the running tool")
@Pins("command-execution", "A command is killed with its whole process tree after the timeout")
@Pins("command-execution", "Cancellation terminates the running command")
@Pins("command-execution", "Output is captured progressively with bounded tails")
@Pins("command-execution", "The command runs through a shell in the session cwd")
@Pins("tool-call-presentation", "Completion reports status and the result text")
@Pins("command-output-streaming", "Output streams while the command runs")
class BashToolTest {

    private val context = ToolContext(
        cwd = "/tmp",
        client = null,
        clientCapabilities = ClientCapabilities(),
        sessionId = SessionId("sess_test"),
        fileExclusions = testExclusions("/tmp"),
        commandRunner = DirectCommandRunner("/tmp", 600),
    )

    @Test
    fun `runs a command and captures stdout`() = runBlocking {
        val result = BashTool().execute(buildJsonObject { put("command", "printf 'hello'") }, context)
        assertFalse(result.isError, result.text)
        assertEquals("hello", result.text)
    }

    @Test
    fun `non-zero exit is an error with output`() = runBlocking {
        val result = BashTool().execute(buildJsonObject { put("command", "echo 'oops' >&2; exit 3") }, context)
        assertTrue(result.isError)
        assertTrue(result.text.contains("oops"), result.text)
    }

    @Test
    fun `large stdout keeps the tail with a truncation marker`() = runBlocking {
        val result = BashTool().execute(
            buildJsonObject { put("command", "head -c 40000 /dev/zero | tr '\\0' 'x'") },
            context,
        )
        assertFalse(result.isError, result.text)
        assertTrue(
            result.text.startsWith("...(truncated: 10000 chars omitted from the beginning)...\n"),
            result.text,
        )
        assertEquals(30000, result.text.count { it == 'x' }, "the tail must be kept, not the head")
    }

    @Test
    fun `large stderr keeps the tail with a truncation marker`() = runBlocking {
        val result = BashTool().execute(
            buildJsonObject { put("command", "head -c 40000 /dev/zero | tr '\\0' 'y' >&2") },
            context,
        )
        assertFalse(result.isError, result.text)
        assertTrue(
            result.text.contains("STDERR:\n...(truncated: 10000 chars omitted from the beginning)...\n"),
            result.text,
        )
        assertEquals(30000, result.text.count { it == 'y' })
    }

    @Test
    fun `missing command errors`() = runBlocking {
        val result = BashTool().execute(buildJsonObject {}, context)
        assertTrue(result.isError)
    }

    @Test
    fun `explicit json null command is rejected with a dedicated message`() = runBlocking {
        val bash = BashTool().execute(buildJsonObject { put("command", JsonNull) }, context)
        assertTrue(bash.isError)
        assertEquals("'command' must not be null", bash.text)
    }

    @Test
    fun `title shows the command argument`() {
        assertEquals(
            "bash(command: ./gradlew test)",
            BashTool().title(buildJsonObject { put("command", "./gradlew test") }),
        )
    }

    @Test
    fun `bash and run mark themselves as command tools`() {
        assertTrue(BashTool().isCommandTool)
        assertTrue(RunTool("/tmp").isCommandTool)
        assertFalse(ReadFileTool().isCommandTool, "only the command tools open a terminal")
    }

    @Test
    fun `a wired output sink receives the chunks while the model result stays the bounded tail`() = runBlocking {
        val chunked = mutableListOf<String>()
        val sink = CommandOutputSink { chunk -> chunked += chunk }
        val streamed = BashTool().execute(buildJsonObject { put("command", "printf 'hello'") }, context.withCommandOutput(sink))
        val plain = BashTool().execute(buildJsonObject { put("command", "printf 'hello'") }, context)
        assertTrue(sink.started, "the real runner marks the process as started")
        assertEquals(0, sink.exitCode)
        assertEquals("hello", chunked.joinToString(""))
        assertEquals(plain.text, streamed.text, "the model-visible result is unchanged by the channel")
        assertFalse(streamed.isError)
    }

    @Test
    fun `a timed-out command reports no exit code on the sink`() = runBlocking {
        val sink = CommandOutputSink { _ -> }
        val ctx = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = ClientCapabilities(),
            sessionId = SessionId("sess_test"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 1),
            bashTimeoutSeconds = 1,
        ).withCommandOutput(sink)
        val result = BashTool().execute(buildJsonObject { put("command", "sleep 30") }, ctx)
        assertTrue(result.isError)
        assertTrue(sink.started)
        assertNull(sink.exitCode, "a command killed by the timeout has no exit code")
    }

    @Test
    fun `schema pins the command argument`() {
        assertEquals(
            """{"type":"object","properties":{"command":{"type":"string","description":"Shell command to run (via /bin/sh) in the project working directory."}},"required":["command"]}""",
            llmWireJson.encodeToString(BashTool().parameters),
        )
    }

    @Test
    fun `command timing out is terminated and reported`() = runBlocking {
        val ctx = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = ClientCapabilities(),
            sessionId = SessionId("sess_test"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 2),
            bashTimeoutSeconds = 2,
        )
        val start = System.currentTimeMillis()
        val result = BashTool().execute(buildJsonObject { put("command", "sleep 30") }, ctx)
        val elapsed = System.currentTimeMillis() - start
        assertTrue(result.isError, result.text)
        assertTrue(result.text.contains("timed out"), result.text)
        assertTrue(elapsed < 15000, "timeout must terminate the process quickly, took ${elapsed}ms")
    }

    @Test
    fun `backgrounded child holding the pipe does not hang the tool`() = runBlocking {
        val ctx = ToolContext(
            cwd = "/tmp",
            client = null,
            clientCapabilities = ClientCapabilities(),
            sessionId = SessionId("sess_test"),
            fileExclusions = testExclusions("/tmp"),
            commandRunner = DirectCommandRunner("/tmp", 2),
            bashTimeoutSeconds = 2,
        )
        // The shell exits immediately but the backgrounded child keeps the
        // stdout/stderr pipes open forever; before the fix the drain awaited
        // the pipes and the tool hung indefinitely.
        val start = System.currentTimeMillis()
        val result = BashTool().execute(
            buildJsonObject { put("command", "(sleep 30) & echo started") },
            ctx,
        )
        val elapsed = System.currentTimeMillis() - start
        assertFalse(result.isError, result.text)
        assertTrue(
            elapsed < 15000,
            "drain must not hang on a child keeping the pipe open, took ${elapsed}ms",
        )
        // Regression: the captured output must survive the forced teardown.
        assertTrue(
            result.text.contains("started"),
            "output captured before the drain timeout was discarded: ${result.text}",
        )
    }

    @Test
    fun `args are delivered as literal argv tokens`() = runBlocking {
        // Regression (issue #4): run-tool arguments must reach the command as
        // positional parameters - one list element is one argument, never
        // re-interpreted by the shell (no splitting, quoting, globbing or
        // substitution of the element contents).
        val result = ProcessRunner.run(
            shellArgv("printf '[%s]' \"\$@\"", listOf("a b", "c\"d", "e;f", "\$HOME", "*")),
            null,
            600,
        )
        assertEquals(0, result.exitCode, result.stderr)
        assertEquals("""[a b][c"d][e;f][${'$'}HOME][*]""", result.stdout)
    }

    @Test
    fun `cancelling a running command terminates it promptly`() = runBlocking {
        val dir = Files.createTempDirectory("acp-bash-cancel").toString()
        val pidFile = "$dir/pid"
        val job = launch(Dispatchers.IO) {
            ProcessRunner.run(shellArgv("echo \$\$ > $pidFile; sleep 30", emptyList()), null, 600)
        }
        val pid = awaitPid(pidFile)
        val start = System.currentTimeMillis()
        job.cancelAndJoin()
        assertTrue(
            System.currentTimeMillis() - start < 10000,
            "cancellation must interrupt the running command, took ${System.currentTimeMillis() - start}ms",
        )
        delay(200)
        val alive = ProcessBuilder("kill", "-0", pid).start().waitFor() == 0
        assertFalse(alive, "process $pid must be dead after cancellation")
    }

    @Test
    fun `cancelling the tool during a running command propagates instead of a failed result`() = runBlocking {
        val dir = Files.createTempDirectory("acp-bash-cancel-tool").toString()
        val pidFile = "$dir/pid"
        val ctx = ToolContext(
            cwd = dir,
            client = null,
            clientCapabilities = ClientCapabilities(),
            sessionId = SessionId("sess_test"),
            fileExclusions = testExclusions(dir),
            commandRunner = DirectCommandRunner(dir, 600),
        )
        // Regression (issue #1): the tool used to swallow the CancellationException
        // into a bogus "Command failed" ToolResult; it must propagate instead.
        // The captured outcome distinguishes the two: a swallowing body returns
        // a ToolResult (no suspension point after the catch), a propagating body
        // never completes normally, so it stays null.
        var outcome: ToolResult? = null
        val job = launch(Dispatchers.IO) {
            outcome = BashTool().execute(buildJsonObject { put("command", "echo \$\$ > $pidFile; sleep 30") }, ctx)
        }
        awaitPid(pidFile)
        job.cancelAndJoin()
        assertNull(outcome, "cancellation must propagate; the tool must not return a failed result, got: $outcome")
    }

    private suspend fun awaitPid(file: String, timeoutMillis: Long = 5000): String {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val content = runCatching {
                SystemFileSystem.source(Path(file)).buffered().use { it.readString() }
            }.getOrNull()
            if (!content.isNullOrBlank()) return content.trim()
            delay(50)
        }
        error("pid file $file was never written")
    }
}
