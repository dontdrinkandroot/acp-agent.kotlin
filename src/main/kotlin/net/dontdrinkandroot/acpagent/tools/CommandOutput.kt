package net.dontdrinkandroot.acpagent.tools

/**
 * One command tool call's live-output sink: `ToolCallExecutor` binds a sink per call on
 * [ToolContext.commandOutput], the command tools hand it to the [CommandRunner], and the runner
 * reports every decoded chunk and the process outcome while the command runs. Presentation only:
 * the model-visible result stays the tool's own bounded capture ([ProcessResult]).
 */
internal class CommandOutputSink(
    private val emitChunk: suspend (String) -> Unit,
) {
    /** True once a process was actually spawned; a spawn failure, a refusal or a denial stays false. */
    var started: Boolean = false
        private set

    /** The process exit code, or null when it was killed by the timeout (or never started). */
    var exitCode: Int? = null
        private set

    suspend fun output(chunk: String) {
        if (chunk.isNotEmpty()) emitChunk(chunk)
    }

    fun markStarted() {
        started = true
    }

    fun markExited(exitCode: Int?) {
        this.exitCode = exitCode
    }
}
