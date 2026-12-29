package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.dontdrinkandroot.acpagent.mounts.HostFacts
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The sandboxed command runner's composition seam: the view comes from the bounded off-handler
 * composer, so a blocking composition leaves the protocol handler's serialized dispatcher free.
 * The helper is a fixture script on a private `PATH`; no bubblewrap is needed.
 */
@Pins("inner-sandbox", "The view is composed per command without writing to the host")
class SandboxedCommandRunnerTest {

    private val root: Path = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "sandboxed-runner-")
    private val fakeBin: Path = root.resolve("bin").createDirectories()
    private val stateDir: Path = root.resolve("state/ddr-acp-agent").createDirectories()
    private val log: Path = root.resolve("helper.log")

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    private fun fakeHelper() {
        val script = fakeBin.resolve("bwrap")
        script.writeText(
            """
            #!/bin/sh
            echo "${'$'}*" >> "$log"
            case "${'$'}1" in
              --version) echo "bwrap 0.11.1" ;;
              *) exit 0 ;;
            esac
            """.trimIndent() + "\n",
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private fun invocations(): List<String> =
        if (Files.exists(log)) Files.readAllLines(log) else emptyList()

    private fun base() = InnerSandboxBase(
        hostFacts = HostFacts(home = root.resolve("home").toString()),
        stateDir = stateDir.toString(),
        apiKeyFile = null,
        mountCaches = false,
    )

    private fun session() = InnerSandboxSession(
        cwd = "/fixtures/project",
        readableDirectories = emptyList(),
        writableDirectories = emptyList(),
        scratchDir = "/fixtures/scratch",
        tempDir = "/fixtures/scratch/tmp/sess",
        emptyMaskFile = "$stateDir/empty-mask",
    )

    private fun stubView() = InnerSandboxView("/fixtures/project", emptyList(), emptyMap(), emptyList())

    private fun singleComposerThread(): Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "test-runner-view-composer").apply { isDaemon = true }
    }

    @Test
    fun `the runner awaits the injected composer off the handler dispatcher`() = runBlocking {
        fakeHelper()
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val executor = singleComposerThread()
        try {
            val composer = SandboxViewComposer(deadlineMillis = 5_000, executor = executor) { _, _ ->
                started.complete(Unit)
                release.await()
                stubView()
            }
            val runner = SandboxedCommandRunner(
                sandbox = CommandSandbox.enabled(base(), hostPath = fakeBin.toString()),
                base = base(),
                session = session(),
                timeoutSeconds = 5,
                viewComposer = composer,
            )
            val handler = Dispatchers.Default.limitedParallelism(1)
            val command = async(handler) { runner.run("true") }
            started.await()
            val answered = withTimeout(1_000) { withContext(handler) { "answered" } }
            assertEquals("answered", answered)
            release.countDown()
            assertEquals(0, command.await().exitCode)
        } finally {
            release.countDown()
            (executor as ExecutorService).shutdownNow()
        }
    }

    @Test
    fun `cancelling while the composition is pending starts no command process`() = runBlocking {
        fakeHelper()
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val executor = singleComposerThread()
        try {
            val composer = SandboxViewComposer(deadlineMillis = 60_000, executor = executor) { _, _ ->
                started.complete(Unit)
                release.await()
                stubView()
            }
            val runner = SandboxedCommandRunner(
                sandbox = CommandSandbox.enabled(base(), hostPath = fakeBin.toString()),
                base = base(),
                session = session(),
                timeoutSeconds = 5,
                viewComposer = composer,
            )
            val call = launch(Dispatchers.Default) { runner.run("true") }
            started.await()
            withTimeout(1_000) { call.cancelAndJoin() }
            assertTrue(call.isCancelled, "the pending composition wait must be cancelled")
            assertTrue(
                invocations().none { it.contains("--clearenv") },
                "only the helper probe may have run, never the composed command sandbox: ${invocations()}",
            )
        } finally {
            release.countDown()
            (executor as ExecutorService).shutdownNow()
        }
    }
}
