package net.dontdrinkandroot.acpagent.tools

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

private val logger = KotlinLogging.logger {}

/** The helper resolution and the probe budgets (design decision 9): 5 s per invocation, 10 s total. */
private const val PROBE_INVOCATION_SECONDS = 5L
private const val PROBE_TOTAL_MILLIS = 10_000L

/** The first release with `--size`, which the sized tmpfs mounts need. */
private val MINIMUM_HELPER_VERSION = listOf(0, 7, 0)

/** The name of the empty regular file bound over a read-axis file entry (design decision 4). */
internal const val EMPTY_MASK_FILE_NAME = "empty-mask"

/** The inner sandbox's state: one answer for `/info` and for every command. */
internal sealed interface InnerSandboxState {
    /** `--no-inner-sandbox` was given: commands run directly, no helper is started. */
    data object Disabled : InnerSandboxState

    /** The helper answered and can start a sandbox. */
    data class Active(val helperVersion: String, val helperPath: String) : InnerSandboxState

    /**
     * The helper is missing, too old, refused by the kernel or hung. [cause] is the short
     * observation, [remedy] the way out of the host problem; the startup flag is appended by
     * [unavailableMessage].
     */
    data class Unavailable(val cause: String, val remedy: String) : InnerSandboxState
}

/** The one-line form `/info` reports. */
internal fun InnerSandboxState.infoLine(): String = when (this) {
    InnerSandboxState.Disabled -> "disabled (--no-inner-sandbox)"
    is InnerSandboxState.Active -> "active ($helperVersion)"
    is InnerSandboxState.Unavailable -> "unavailable ($cause)"
}

/**
 * The tool-facing failure of an unusable sandbox: the cause, a remedy and
 * `--no-inner-sandbox`. It never degrades into an unsandboxed run.
 */
internal fun unavailableMessage(state: InnerSandboxState.Unavailable): String =
    "The inner sandbox cannot be used: ${state.cause}. ${state.remedy} " +
            "Start the agent with --no-inner-sandbox to run commands without it."

internal class InnerSandboxUnavailableException(message: String) : Exception(message)

/**
 * The process-scoped inner-sandbox object (design decision 20): the memoized probe, the
 * `<state dir>/empty-mask` and the once-per-process dedupe of the composition findings live
 * here, because they are process-wide and not per session. `--no-inner-sandbox` constructs the
 * same object in the disabled state, so `/info` and the spawn path have one shape.
 */
internal class CommandSandbox private constructor(
    private val base: InnerSandboxBase?,
    private val pathVariable: String,
) {

    /** True unless the agent was started with `--no-inner-sandbox`. */
    val enabled: Boolean get() = base != null

    private val probeMutex = Mutex()
    private var probed: InnerSandboxState? = null

    private val reportedFindings = mutableSetOf<String>()

    /**
     * The sandbox's state, resolved on first use - the first command or the first `/info`,
     * whichever comes first. The lock is held across the probe (bounded at 10 s), so a
     * concurrent `/info` and command run the check **once** and cannot disagree. A failure
     * needs a restart; the probe is not retried.
     */
    suspend fun resolveState(): InnerSandboxState {
        if (base == null) return InnerSandboxState.Disabled
        return probeMutex.withLock {
            probed ?: withContext(Dispatchers.IO) { probeHelper() }.also { probed = it }
        }
    }

    /**
     * The helper's executable path, or a named failure. Every command resolves the state first,
     * so no command of a process whose helper is unusable ever runs outside the sandbox.
     */
    suspend fun requireHelper(): String {
        val state = resolveState()
        return when (state) {
            is InnerSandboxState.Active -> state.helperPath
            InnerSandboxState.Disabled -> error("the inner sandbox is disabled; no helper is required")
            is InnerSandboxState.Unavailable -> throw InnerSandboxUnavailableException(unavailableMessage(state))
        }
    }

    /**
     * The helper's executable path: resolved from `PATH` exactly like the supervisor resolves
     * `docker` - no absolute-path ladder and no configuration key, because the layer is a
     * startup fact and a file must not be able to select the boundary.
     */
    private fun helperExecutable(): String? {
        val name = "bwrap"
        return pathVariable.split(':')
            .filter { it.isNotEmpty() }
            .map { Path.of(it, name) }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?.toString()
    }

    /**
     * The probe: the helper's version plus one real sandbox start (a read-only bind of the host
     * root running `/bin/true`, so namespace, mount and exec capability are all exercised). The
     * start is the authoritative part - a feature gap fails like a missing binary does.
     */
    private fun probeHelper(): InnerSandboxState {
        val helper = helperExecutable()
            ?: return InnerSandboxState.Unavailable(
                cause = "the helper 'bwrap' is not on PATH",
                remedy = "Install bubblewrap (0.7.0 or newer).",
            )
        val version = runProbe(listOf(helper, "--version"), PROBE_INVOCATION_SECONDS)
        if (version.timedOut) return timedOutState()
        if (version.exitCode != 0) {
            return InnerSandboxState.Unavailable(
                cause = "the helper 'bwrap' cannot report its version: ${diagnostics(version)}",
                remedy = "Check the bubblewrap installation.",
            )
        }
        val reported = (version.stdout + "\n" + version.stderr).trim()
        val parsed = VERSION_PATTERN.find(reported)?.groupValues?.drop(1)?.map(String::toInt)
        if (parsed == null || !isAtLeastMinimumVersion(parsed)) {
            return InnerSandboxState.Unavailable(
                cause = "the helper 'bwrap' is too old (reports '${reported.ifEmpty { "no version" }}', " +
                        "0.7.0 or newer is required)",
                remedy = "Upgrade bubblewrap.",
            )
        }
        val startedAt = System.currentTimeMillis()
        val start = runProbe(listOf(helper, "--ro-bind", "/", "/", "/bin/true"), PROBE_INVOCATION_SECONDS)
        if (start.timedOut) return timedOutState()
        if (start.exitCode != 0) {
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed >= PROBE_TOTAL_MILLIS) return timedOutState()
            return InnerSandboxState.Unavailable(
                cause = "the helper 'bwrap' cannot create its namespaces: ${diagnostics(start)}",
                remedy = "On Ubuntu 24.04 the default AppArmor confinement denies unprivileged user namespaces " +
                        "(load the bwrap-userns-restrict profile); otherwise enable unprivileged user namespaces.",
            )
        }
        return InnerSandboxState.Active(
            helperVersion = reported.lineSequence().first(),
            helperPath = helper,
        )
    }

    private fun timedOutState(): InnerSandboxState.Unavailable = InnerSandboxState.Unavailable(
        cause = "the helper 'bwrap' did not answer within $PROBE_INVOCATION_SECONDS s per invocation " +
                "(${PROBE_TOTAL_MILLIS / 1000} s in total)",
        remedy = "Check the host; a hanging helper cannot be used.",
    )

    /**
     * Reports the composition's findings once per process (keyed by message, so a per-command
     * composition does not repeat a line); the composer itself stays free of global state.
     */
    fun reportFindings(findings: List<String>) {
        findings.forEach { finding ->
            val first = synchronized(reportedFindings) { reportedFindings.add(finding) }
            if (first) logger.warn { finding }
        }
    }

    /**
     * Prepares the process-wide mask source `<state dir>/empty-mask` (`0600`, idempotent):
     * session assembly calls this, never a composition. The state directory is masked in the
     * view, so a command can never write into the mask's *source*, and an empty regular file is
     * used rather than `/dev/null` because bubblewrap remounts every bind `nodev`.
     */
    fun prepareEmptyMask(): String? {
        val stateDir = base?.stateDir ?: return null
        val directory = Path.of(stateDir)
        runCatching { Files.createDirectories(directory) }
        val mask = directory.resolve(EMPTY_MASK_FILE_NAME)
        if (!Files.exists(mask, LinkOption.NOFOLLOW_LINKS)) {
            Files.createFile(mask, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        if (!Files.isRegularFile(mask, LinkOption.NOFOLLOW_LINKS)) {
            throw InnerSandboxException("the empty mask file '$mask' is not a regular file")
        }
        runCatching { Files.setPosixFilePermissions(mask, PosixFilePermissions.fromString("rw-------")) }
        return mask.toString()
    }

    /**
     * The runner of one session: the direct spawn when the layer is disabled, the per-command
     * view otherwise. There is no unsandboxed fallback - an unusable helper fails every command.
     * The session facts are required by the enabled branch only; a session without a prepared
     * scratch and temp directory cannot compose a view. The permission tiers are session facts
     * too: each session layers its own project overlay over the process configuration.
     */
    fun commandRunner(
        cwd: String,
        readableDirectories: List<String>,
        writableDirectories: List<String>,
        scratchDir: String?,
        tempDir: String?,
        emptyMaskFile: String?,
        timeoutSeconds: Long,
    ): CommandRunner {
        val base = base ?: return DirectCommandRunner(cwd, timeoutSeconds)
        val session = InnerSandboxSession(
            cwd = cwd,
            readableDirectories = readableDirectories,
            writableDirectories = writableDirectories,
            scratchDir = scratchDir ?: throw InnerSandboxException("the session has no prepared scratch directory"),
            tempDir = tempDir ?: throw InnerSandboxException("the session has no prepared temp directory"),
            emptyMaskFile = emptyMaskFile ?: throw InnerSandboxException("the empty mask file was not prepared"),
        )
        return SandboxedCommandRunner(this, base, session, timeoutSeconds)
    }

    companion object {
        private val VERSION_PATTERN = Regex("""(\d+)\.(\d+)\.(\d+)""")

        /** The enabled sandbox; [hostPath] is where `bwrap` is resolved from. */
        fun enabled(base: InnerSandboxBase, hostPath: String): CommandSandbox = CommandSandbox(base, hostPath)

        /** The `--no-inner-sandbox` state: one shape for `/info` and the spawn path. */
        fun disabled(): CommandSandbox = CommandSandbox(null, pathVariable = "")
    }
}

private fun isAtLeastMinimumVersion(parsed: List<Int>): Boolean {
    for (index in MINIMUM_HELPER_VERSION.indices) {
        val actual = parsed.getOrElse(index) { 0 }
        if (actual != MINIMUM_HELPER_VERSION[index]) return actual > MINIMUM_HELPER_VERSION[index]
    }
    return true
}

/** One bounded helper invocation. */
private class ProbeOutput(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

/**
 * Runs one probe invocation with a hard timeout: the helper cannot hang the agent, and `/info`
 * stays answerable. The streams are read after the process ended; a timed-out helper is killed
 * first, so the reads cannot block on a live child.
 */
private fun runProbe(argv: List<String>, timeoutSeconds: Long): ProbeOutput {
    val process = try {
        ProcessBuilder(argv).redirectErrorStream(false).start()
    } catch (e: IOException) {
        return ProbeOutput(
            exitCode = -1,
            stdout = "",
            stderr = e.message ?: "cannot start the helper",
            timedOut = false
        )
    }
    val finished = runCatching { process.waitFor(timeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)
    if (!finished) {
        runCatching { process.descendants().forEach { it.destroyForcibly() } }
        runCatching { process.destroyForcibly() }
        runCatching { process.waitFor(2, TimeUnit.SECONDS) }
    }
    val stdout = runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault("")
    val stderr = runCatching { process.errorStream.bufferedReader().readText() }.getOrDefault("")
    return ProbeOutput(
        exitCode = if (finished) process.exitValue() else -1,
        stdout = stdout,
        stderr = stderr,
        timedOut = !finished,
    )
}

/** The helper's own diagnostic lines, verbatim; the last resort names the exit code. */
private fun diagnostics(output: ProbeOutput): String {
    val lines = (output.stderr + "\n" + output.stdout).lines().filter { it.isNotBlank() }
    return if (lines.isEmpty()) "exit code ${output.exitCode}" else lines.joinToString(" / ") { it.trim() }
}
