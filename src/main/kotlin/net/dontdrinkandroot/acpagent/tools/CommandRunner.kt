package net.dontdrinkandroot.acpagent.tools

/**
 * The spawn seam of the command tools ([ToolContext.commandRunner]): one interface for both
 * modes, chosen by [CommandSandbox.commandRunner]. Deliberately required on the context - an
 * optional collaborator a construction path forgot would silently spawn unsandboxed.
 */
internal interface CommandRunner {
    suspend fun run(
        command: String,
        args: List<String> = emptyList(),
        output: CommandOutputSink? = null,
    ): ProcessResult
}

/**
 * The one `sh -c` builder both runners use: `<command>` is the shell string, the model's `args`
 * are positional parameters after the `$0` placeholder (`sh -c <command> sh <args...>`), so one
 * element stays one argument - never re-quoted, re-split or substituted by the outer layer
 * (issue #4's injection channel).
 */
internal fun shellArgv(command: String, args: List<String>): List<String> =
    listOf("/bin/sh", "-c", command, "sh") + args

/** The direct spawn selected explicitly by `--no-sandbox`. */
internal class DirectCommandRunner(
    private val cwd: String,
    private val timeoutSeconds: Long,
) : CommandRunner {
    override suspend fun run(command: String, args: List<String>, output: CommandOutputSink?): ProcessResult =
        ProcessRunner.run(
            argv = shellArgv(command, args),
            cwd = cwd,
            timeoutSeconds = timeoutSeconds,
            onStarted = { output?.markStarted() },
            onOutput = { chunk -> output?.output(chunk) },
        )
}

/**
 * The sandboxed spawn: bound to the session facts and composing the view **per command**, so an
 * entry that appears while a command runs is masked for the next one and an `.aiignore` edit
 * applies from the next command rather than from the turn's cached verdicts. The composition runs
 * off the protocol handler under a deadline ([SandboxViewComposer]): it walks host trees with
 * blocking queries, which must neither freeze the serialized request dispatcher nor outlive a
 * stalled mount.
 */
internal class SandboxedCommandRunner(
    private val sandbox: CommandSandbox,
    private val base: InnerSandboxBase,
    private val session: InnerSandboxSession,
    private val timeoutSeconds: Long,
    private val viewComposer: SandboxViewComposer = SandboxViewComposer(),
) : CommandRunner {
    override suspend fun run(command: String, args: List<String>, output: CommandOutputSink?): ProcessResult {
        val helper = sandbox.requireHelper()
        val view = viewComposer.compose(base, session)
        sandbox.reportFindings(view.findings)
        return ProcessRunner.run(
            argv = renderInnerSandboxArgv(helper, view, command, args),
            cwd = null,
            timeoutSeconds = timeoutSeconds,
            environment = view.environment,
            onStarted = { output?.markStarted() },
            onOutput = { chunk -> output?.output(chunk) },
        )
    }
}

/**
 * Recognizes a sandbox start that failed *after* the probe passed: bubblewrap prefixes every
 * diagnostic of its own with `bwrap:` and nothing else uses that prefix, so a non-zero exit
 * whose stderr is a `bwrap:` block becomes the same named failure - the helper's original lines
 * verbatim, cause, remedy and `--no-sandbox` appended. A command that merely prints
 * `bwrap:` itself hits the same branch; the original text stays visible and only two sentences
 * are added.
 */
internal fun innerSandboxFailure(stderr: String): String? {
    val lines = stderr.lines().filter { it.isNotBlank() }
    if (lines.isEmpty() || lines.any { !it.startsWith("bwrap:") }) return null
    return stderr.trimEnd() +
            "\n\nThe inner sandbox could not be started: the host changed after the helper check, " +
            "or one mount of the view cannot be created. " +
            "Start the agent with --no-sandbox to run commands without it."
}
