package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.SendChannel
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.*
import java.util.concurrent.TimeUnit

internal class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
)

internal object ProcessRunner {

    /**
     * Grace period after which a killed process is destroyed forcibly, so
     * stream readers cannot hang on a process that ignores SIGTERM.
     */
    private const val KILL_GRACE_MILLIS = 5000L

    /**
     * Grace period during which the stdout/stderr readers are allowed to drain
     * after the process has ended (or been killed). A backgrounded child that
     * inherited the pipe file descriptors can keep them open beyond the shell's
     * death; the readers are cancelled after this period so the tool cannot
     * hang on a dead process.
     */
    private const val DRAIN_GRACE_MILLIS = 2000L

    /**
     * Maximum number of characters kept from a process stream. Keeps the
     * context bounded no matter how much the process writes; the tail is kept
     * because errors and final state tend to arrive last.
     */
    private const val MAX_STREAM_CHARS = 30_000

    private const val TRUNCATION_MARKER = "...(truncated: %d chars omitted from the beginning)...\n"

    /**
     * Progressively captured, bounded tail of one process stream. Readers
     * append decoded chunks as they arrive; [snapshot] returns everything
     * captured so far, so output survives even when the reader never reaches
     * EOF (a surviving child holding the pipe descriptors). UTF-8, chunk-boundary
     * safe; when characters were dropped a marker line is prepended. The memory
     * footprint stays bounded regardless of how much the process writes.
     */
    private class StreamTail {
        private val lock = Any()
        private val tail = StringBuilder(MAX_STREAM_CHARS)
        private var dropped = 0

        fun append(chunk: String) {
            if (chunk.isEmpty()) return
            synchronized(lock) {
                tail.append(chunk)
                if (tail.length > MAX_STREAM_CHARS) {
                    dropped += tail.length - MAX_STREAM_CHARS
                    tail.delete(0, tail.length - MAX_STREAM_CHARS)
                }
            }
        }

        fun snapshot(): String = synchronized(lock) {
            val result = tail.toString()
            if (dropped > 0) String.format(Locale.ROOT, TRUNCATION_MARKER, dropped) + result else result
        }

        /**
         * Records a reader failure (e.g. an I/O error on the pipe) as part of
         * the captured output, so it stays visible instead of failing the whole
         * tool call.
         */
        fun recordError(error: Exception) {
            synchronized(lock) { tail.append("\n(output stream error: ${error.message})\n") }
        }
    }

    /**
     * Reads a process stream into the shared [tail] until EOF, sending every decoded chunk into
     * [chunks] in arrival order. Blocking on a pipe whose far end is held open by a surviving
     * child never returns; the caller bounds this by detaching the reader and using
     * [StreamTail.snapshot].
     */
    private suspend fun readStreamTail(stream: InputStream, tail: StreamTail, chunks: SendChannel<String>) {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val buffer = ByteArray(8192)
        while (true) {
            val n = runInterruptible { stream.read(buffer) }
            if (n == -1) break
            val text = decoder.decode(ByteBuffer.wrap(buffer, 0, n)).toString()
            tail.append(text)
            if (text.isNotEmpty()) chunks.send(text)
        }
        val rest = decoder.decode(ByteBuffer.allocate(0)).toString()
        tail.append(rest)
        if (rest.isNotEmpty()) chunks.send(rest)
    }

    /**
     * Starts a reader of one process stream into [tail] and [chunks]. A reader I/O error is
     * recorded into the captured output instead of failing the whole tool call; a send on an
     * already closed channel means the call ended and ends the reader.
     */
    private fun startStreamReader(
        scope: CoroutineScope,
        stream: InputStream,
        tail: StreamTail,
        chunks: SendChannel<String>,
    ): Deferred<Unit> = scope.async {
        try {
            readStreamTail(stream, tail, chunks)
        } catch (e: IOException) {
            tail.recordError(e)
        } catch (_: ClosedSendChannelException) {
            // The call already ended and closed its channel; nothing left to deliver.
        }
    }

    /**
     * Runs [argv] and captures its bounded output. The caller names the full argument vector:
     * both command runners use the shared `sh -c <command> sh <args...>` builder ([shellArgv]),
     * so the positional-parameter channel cannot drift between the modes. [environment] replaces
     * the child's environment when non-null (the sandboxed runner's composed set); null inherits
     * the agent's, which is the direct mode's behavior.
     *
     * [onOutput] runs in the caller's coroutine context for every decoded chunk of stdout and
     * stderr in arrival order while the process still runs - the session's event sink is a
     * `flow { }` collector and only allows emissions from its own context, which is why the
     * blocking wait and the draining live in child coroutines and this function only receives.
     * [onStarted] runs once a process was spawned (a spawn failure throws before it).
     */
    public suspend fun run(
        argv: List<String>,
        cwd: String? = null,
        timeoutSeconds: Long = 600,
        environment: Map<String, String>? = null,
        onStarted: () -> Unit = {},
        onOutput: suspend (String) -> Unit = {},
    ): ProcessResult = coroutineScope {
        // The blocking spawn runs on IO; the caller's context stays free for the output callback.
        val process = async(Dispatchers.IO) {
            ProcessBuilder(argv)
                .apply {
                    cwd?.let { directory(File(it)) }
                    environment?.let { composed ->
                        environment().clear()
                        environment().putAll(composed)
                    }
                }
                .start()
        }.await()
        onStarted()
        // One bounded channel carries both streams, so stdout and stderr chunks keep the order
        // the readers decoded them in; a slow client backpressures through the pipe.
        val chunks = Channel<String>(Channel.BUFFERED)
        // The reader coroutines live in their own scope so a stuck read cannot hold up the
        // enclosing scope: each blocking read runs interruptibly, but a read blocked on a pipe
        // whose far end is held open by a surviving child cannot be unblocked portably.
        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stdoutTail = StreamTail()
        val stderrTail = StreamTail()
        val stdout = startStreamReader(readerScope, process.inputStream, stdoutTail, chunks)
        val stderr = startStreamReader(readerScope, process.errorStream, stderrTail, chunks)
        val finished = CompletableDeferred<Boolean>()
        launch(Dispatchers.IO) {
            val completed = runInterruptible { process.waitFor(timeoutSeconds, TimeUnit.SECONDS) }
            if (!completed) {
                killProcessTree(process)
            }
            // Bounded drain: normally the readers finish as soon as the process (and its
            // subtree) exited and the OS closed the pipes. When a child inherited the pipe
            // descriptors and outlived its parent (e.g. a backgrounded `(sleep 100) &`), the
            // pipes stay open and the reads block forever. First the whole tree is
            // force-killed so the surviving child's pipe ends close; a short second drain
            // usually completes. A reader that still does not finish is detached and the
            // output captured so far is snapshotted - never discarded.
            if (!drainReaders(stdout, stderr, DRAIN_GRACE_MILLIS)) {
                runCatching { process.descendants().forEach { it.destroyForcibly() } }
                runCatching { process.destroyForcibly() }
                drainReaders(stdout, stderr, DRAIN_GRACE_MILLIS)
            }
            finished.complete(completed)
            // Closing the channel ends the receive loop below.
            chunks.close()
        }
        try {
            for (chunk in chunks) onOutput(chunk)
            val completed = finished.await()
            ProcessResult(
                exitCode = if (completed) process.exitValue() else -1,
                stdout = stdoutTail.snapshot(),
                stderr = stderrTail.snapshot(),
                timedOut = !completed,
            )
        } finally {
            // Every exit short of a finished wait - a cancellation before or while waiting, or a
            // failing output callback - must not leave the process tree or its readers behind,
            // not even when the waiting coroutine was cancelled before it ever ran.
            if (!finished.isCompleted) {
                killProcessTree(process)
            }
            chunks.close()
            readerScope.cancel()
        }
    }

    /**
     * Kills the whole process tree so backgrounded children cannot outlive
     * the shell and keep the streams open.
     */
    private fun killProcessTree(process: Process) {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!process.waitFor(KILL_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        }
    }

    /**
     * Awaits both stream readers with a deadline. Returns whether both
     * finished; on timeout the readers stay running (they are detached by the
     * caller) and their captured output remains available via the tails.
     */
    private suspend fun drainReaders(
        stdout: Deferred<*>,
        stderr: Deferred<*>,
        graceMillis: Long,
    ): Boolean = withTimeoutOrNull(graceMillis) {
        stdout.join()
        stderr.join()
        true
    } ?: false
}

/**
 * Runs [command] through the turn's [CommandRunner] and renders the result text shared by the
 * `bash` and `run` tools. [args] is passed through to the runner as positional parameters (the
 * `run` tool's argv delivery, issue #4); `bash` passes none. A non-zero exit whose stderr is the
 * sandbox helper's own diagnostics becomes the same named failure the probe produces, so a host
 * that changed after the check still reports the remedy instead of a bare exit code. Failure
 * conversion is centralized in [executeSafely]: a cancelled turn (`session/cancel`) rethrows and
 * aborts the tool call (never a bogus failed tool result), every other failure becomes an error
 * [ToolResult] prefixed with [failureLabel].
 */
internal suspend fun runShellCommand(
    command: String,
    context: ToolContext,
    failureLabel: String,
    args: List<String> = emptyList(),
): ToolResult =
    executeSafely(failureLabel) {
        val sink = context.commandOutput
        val result = context.commandRunner.run(command, args, sink)
        // The exit code the terminal channel reports: null when the timeout killed the process.
        sink?.markExited(if (result.timedOut) null else result.exitCode)
        if (result.exitCode != 0 && !result.timedOut) {
            innerSandboxFailure(result.stderr)?.let { return@executeSafely ToolResult(it, true) }
        }
        val output = buildString {
            if (result.timedOut) {
                append("(command timed out after ${context.bashTimeoutSeconds}s and was terminated)\n")
            }
            if (result.stdout.isNotBlank()) append(result.stdout)
            if (result.stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append("STDERR:\n").append(result.stderr)
            }
        }
        ToolResult(
            text = if (output.isBlank()) "(no output, exit ${result.exitCode})" else output,
            isError = result.exitCode != 0 || result.timedOut,
        )
    }
