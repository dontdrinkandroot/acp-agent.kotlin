package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.mounts.HostFacts
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The process-scoped sandbox object: the lazy bounded probe (version plus one real start), its
 * memoization, the mask source and the `bwrap:` spawn-time recognition. The helper is a fixture
 * script on a private `PATH`, so the cases are independent of the host's bubblewrap.
 */
@Pins("inner-sandbox", "An unusable sandbox fails the first command loudly")
@Pins("inner-sandbox", "A start that fails after the check keeps the helper's diagnostics")
class CommandSandboxTest {

    private val root: Path = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "command-sandbox-")
    private val fakeBin: Path = root.resolve("bin").createDirectories()
    private val stateDir: Path = root.resolve("state/ddr-acp-agent").createDirectories()
    private val log: Path = root.resolve("helper.log")

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    /** Installs a `bwrap` script; [version] and [startExit] decide the two probe answers. */
    private fun fakeHelper(version: String = "bwrap 0.11.1", startExit: Int = 0, startStderr: String = "") {
        val script = fakeBin.resolve("bwrap")
        script.writeText(
            """
            #!/bin/sh
            echo "${'$'}*" >> "${log}"
            case "${'$'}1" in
              --version) echo "$version" ;;
              *) ${if (startStderr.isNotEmpty()) "echo '$startStderr' >&2;" else ""} exit $startExit ;;
            esac
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private fun base() = InnerSandboxBase(
        hostFacts = HostFacts(uid = 1001, gid = 1001, home = root.resolve("home").toString()),
        readableDirectories = emptyList(),
        writableDirectories = emptyList(),
        stateDir = stateDir.toString(),
        apiKeyFile = null,
        mountCaches = true,
    )

    private fun enabled() = CommandSandbox.enabled(base(), hostPath = fakeBin.toString())

    private fun invocations(): Int =
        if (Files.exists(log)) Files.readAllLines(log).size else 0

    @Test
    fun `the disabled state answers without starting a helper`() = runBlocking {
        fakeHelper()
        val sandbox = CommandSandbox.disabled()
        assertEquals(InnerSandboxState.Disabled, sandbox.resolveState())
        assertEquals("disabled (--no-inner-sandbox)", sandbox.resolveState().infoLine())
        assertEquals(0, invocations(), "the disabled state must probe nothing")
        assertFalse(sandbox.enabled)
    }

    @Test
    fun `a usable helper answers active with its version`() = runBlocking {
        fakeHelper(version = "bwrap 0.11.1")
        val sandbox = enabled()
        val state = assertIs<InnerSandboxState.Active>(sandbox.resolveState())
        assertTrue(state.helperVersion.contains("0.11.1"), state.helperVersion)
        assertEquals("active (bwrap 0.11.1)", sandbox.resolveState().infoLine())
        // Version query plus one real start.
        assertEquals(2, invocations(), "the probe is the version query plus one real start")
        assertEquals(fakeBin.resolve("bwrap").toString(), sandbox.requireHelper())
    }

    @Test
    fun `a missing helper is named with the remedy and the escape`() = runBlocking {
        val state = assertIs<InnerSandboxState.Unavailable>(enabled().resolveState())
        assertTrue(state.cause.contains("bwrap") && state.cause.contains("not on PATH"), state.cause)
        assertTrue(state.remedy.contains("bubblewrap"), state.remedy)
        val failure = assertFailsWith<InnerSandboxUnavailableException> { enabled().requireHelper() }
        assertTrue(failure.message!!.contains("--no-inner-sandbox"), failure.message)
    }

    @Test
    fun `a too old helper is refused by the version floor`() = runBlocking {
        fakeHelper(version = "bwrap 0.6.0")
        val state = assertIs<InnerSandboxState.Unavailable>(enabled().resolveState())
        assertTrue(state.cause.contains("0.6.0") && state.cause.contains("0.7.0"), state.cause)
        assertEquals(1, invocations(), "a version below the floor fails before the real start")
    }

    @Test
    fun `a helper refusing the namespaces keeps its own diagnostic`() = runBlocking {
        fakeHelper(startExit = 1, startStderr = "bwrap: Creating new namespace failed: Permission denied")
        val state = assertIs<InnerSandboxState.Unavailable>(enabled().resolveState())
        assertTrue(state.cause.contains("namespaces"), state.cause)
        assertTrue(state.cause.contains("Permission denied"), "the helper's line must be kept: ${state.cause}")
        assertTrue(state.remedy.contains("AppArmor"), state.remedy)
    }

    @Test
    fun `the probe is memoized so a second command does not repeat it`() = runBlocking {
        fakeHelper()
        val sandbox = enabled()
        sandbox.resolveState()
        val afterFirst = invocations()
        sandbox.resolveState()
        sandbox.resolveState()
        assertEquals(afterFirst, invocations(), "the result, success included, is reused")
    }

    @Test
    fun `concurrent first uses run the probe exactly once`() = runBlocking {
        fakeHelper()
        val sandbox = enabled()
        // A `/info` and a command can race on the first use; the check must run once per
        // process, and both callers must see the same verdict.
        val states = (1..8).map { async(Dispatchers.IO) { sandbox.resolveState() } }.awaitAll()
        assertEquals(1, states.distinct().size, "every caller must see the same state, saw $states")
        assertEquals(2, invocations(), "the version query plus one start - and no second probe")
    }

    @Test
    fun `a hanging helper is bounded and named`() = runBlocking {
        val script = fakeBin.resolve("bwrap")
        script.writeText("#!/bin/sh\nsleep 30\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        val started = System.currentTimeMillis()
        val state = assertIs<InnerSandboxState.Unavailable>(enabled().resolveState())
        val elapsed = System.currentTimeMillis() - started
        assertTrue(state.cause.contains("did not answer within 5 s"), state.cause)
        assertTrue(state.cause.contains("10 s"), "the cause must name the total budget too: ${state.cause}")
        assertTrue(elapsed < 20_000, "the probe budget must bound the wait, took ${elapsed}ms")
        assertTrue(
            assertFailsWith<InnerSandboxUnavailableException> { enabled().requireHelper() }
                .message!!.contains("--no-inner-sandbox"),
            "a hanging helper must fail the command, never run it unsandboxed",
        )
    }

    @Test
    fun `a failed probe is not retried`() = runBlocking {
        // No helper: the first answer is unavailable and stays so, which is what makes a fixed
        // host need a restart.
        val sandbox = CommandSandbox.enabled(base(), hostPath = root.resolve("empty-path").toString())
        val first = sandbox.resolveState()
        assertIs<InnerSandboxState.Unavailable>(first)
        assertEquals(first, sandbox.resolveState())
    }

    @Test
    fun `the empty mask file is prepared once per process with owner-only permissions`() {
        val sandbox = CommandSandbox.enabled(base(), hostPath = fakeBin.toString())
        val mask = sandbox.prepareEmptyMask()!!
        val path = Path.of(mask)
        assertEquals(EMPTY_MASK_FILE_NAME, path.fileName.toString())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
        assertEquals(0L, Files.size(path), "the mask must be empty")
        // Idempotent: a second call keeps the same file.
        assertEquals(mask, sandbox.prepareEmptyMask())
        assertTrue(Files.exists(path))
    }

    @Test
    fun `the disabled sandbox prepares no mask`() {
        assertEquals(null, CommandSandbox.disabled().prepareEmptyMask())
    }

    @Test
    fun `a helper failing at spawn time keeps its diagnostics`() {
        val message =
            innerSandboxFailure("bwrap: Can't bind mount / on /: Permission denied\nbwrap: setting up uid failed\n")
        assertNotNull(message, "a bwrap-prefixed stderr must be recognized")
        assertTrue(message.startsWith("bwrap: Can't bind mount / on /: Permission denied"), message)
        assertTrue(message.contains("bwrap: setting up uid failed"), message)
        assertTrue(message.contains("--no-inner-sandbox"), "the remedy and the escape must be appended: $message")
    }

    @Test
    fun `a command printing bwrap itself stays visible`() {
        // The command's own output hits the same branch - accepted, because the original text
        // stays visible and only two sentences are added.
        val message = innerSandboxFailure("bwrap: my own note\n")
        assertNotNull(message, "the command's own bwrap line is recognized too")
        assertTrue(message.contains("bwrap: my own note"))
        assertNull(
            innerSandboxFailure("bwrap: my own note\nand a plain line\n"),
            "a mixed stderr is the command's, not the helper's"
        )
        assertNull(innerSandboxFailure("plain failure\n"))
    }
}
