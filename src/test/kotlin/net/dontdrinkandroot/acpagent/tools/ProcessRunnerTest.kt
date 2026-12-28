package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Pins("command-output-streaming", "Output streams while the command runs")
@Pins("command-output-streaming", "The terminal closes with its exit code")
class ProcessRunnerTest {

    @Test
    fun `a chunk is observed while the command still runs`() = runBlocking {
        val dir = Files.createTempDirectory("process-runner-stream")
        val marker = dir.resolve("done")
        val chunks = mutableListOf<String>()
        var markerExistedAtFirstChunk: Boolean? = null
        val result = ProcessRunner.run(
            listOf("/bin/sh", "-c", "echo first; sleep 0.5; touch '$marker'"),
            onOutput = { chunk ->
                chunks += chunk
                if (chunk.contains("first") && markerExistedAtFirstChunk == null) {
                    markerExistedAtFirstChunk = Files.exists(marker)
                }
            },
        )
        assertEquals(0, result.exitCode)
        assertEquals(false, markerExistedAtFirstChunk, "the chunk must arrive while the command still runs")
        assertTrue(chunks.joinToString("").contains("first"))
        assertTrue(Files.exists(marker), "the command ran to its end")
    }

    @Test
    fun `stdout and stderr arrive on the one channel`() = runBlocking {
        val chunks = mutableListOf<String>()
        val result = ProcessRunner.run(
            listOf("/bin/sh", "-c", "echo out; echo err >&2"),
            onOutput = { chunk -> chunks += chunk },
        )
        assertEquals(0, result.exitCode)
        val joined = chunks.joinToString("")
        assertTrue(joined.contains("out"), joined)
        assertTrue(joined.contains("err"), joined)
    }

    @Test
    fun `a flow collector accepts the emissions in its own context`() = runBlocking {
        val emitted = flow {
            ProcessRunner.run(
                listOf("/bin/sh", "-c", "echo one; echo two"),
                onOutput = { chunk -> emit(chunk) },
            )
        }.toList()
        assertEquals("one\ntwo\n", emitted.joinToString(""))
    }

    @Test
    fun `the bounded tails and the exit code are unchanged`() = runBlocking {
        val chunks = mutableListOf<String>()
        val result = ProcessRunner.run(
            listOf("/bin/sh", "-c", "printf 'oops' >&2; exit 3"),
            onOutput = { chunk -> chunks += chunk },
        )
        assertEquals(3, result.exitCode)
        assertFalse(result.timedOut)
        assertEquals("", result.stdout)
        assertEquals("oops", result.stderr)
        assertTrue(chunks.joinToString("").contains("oops"))
    }

    @Test
    fun `a spawn failure throws before the started marker and no chunk is delivered`() = runBlocking {
        var started = false
        val chunks = mutableListOf<String>()
        assertFailsWith<IOException> {
            ProcessRunner.run(
                listOf("/nonexistent/binary-for-test"),
                onStarted = { started = true },
                onOutput = { chunk -> chunks += chunk },
            )
        }
        assertFalse(started)
        assertTrue(chunks.isEmpty())
    }

    @Test
    fun `cancelling the caller kills the process tree`() = runBlocking {
        val dir = Files.createTempDirectory("process-runner-cancel")
        val pidFile = dir.resolve("pid")
        val firstChunk = CompletableDeferred<Unit>()
        val call = launch(Dispatchers.Default) {
            ProcessRunner.run(
                listOf("/bin/sh", "-c", "echo \$\$ > '$pidFile'; echo started; sleep 30"),
                onOutput = { chunk -> if (chunk.contains("started")) firstChunk.complete(Unit) },
            )
        }
        firstChunk.await()
        val pid = Files.readString(pidFile).trim().toLong()
        assertTrue(ProcessHandle.of(pid).isPresent, "the shell runs while the chunk arrives")

        call.cancelAndJoin()

        assertFalse(ProcessHandle.of(pid).isPresent, "a cancelled call must kill the process tree")
    }
}
