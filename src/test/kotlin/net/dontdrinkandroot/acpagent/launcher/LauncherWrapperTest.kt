package net.dontdrinkandroot.acpagent.launcher

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The launch wrapper's contract, exercised against a throwaway checkout: a launch execs the
 * installed release and never builds one. The fixture has no `gradlew`, so any attempt to build
 * would fail with a different message than the named remedy - and the copy would be made under
 * `build/install`, which the test asserts stays absent.
 */
@Pins("agent-process", "The direct launcher executes an installed release")
class LauncherWrapperTest {

    private val sourceBin: Path = Path.of("bin").toAbsolutePath()

    private class Run(val exitCode: Int, val stdout: String, val stderr: String)

    /** A throwaway checkout: the real launcher scripts, no Gradle, an install root of its own. */
    private fun checkout(prefix: String): Path {
        val workspace = Files.createTempDirectory(Path.of("build").toAbsolutePath(), "launcher-$prefix-")
        val bin = Files.createDirectories(workspace.resolve("bin"))
        for (script in listOf("acp-agent", "agent-install.sh")) {
            Files.copy(sourceBin.resolve(script), bin.resolve(script))
        }
        return workspace
    }

    /** A release the wrapper can exec: the fixture binary reports its argv instead of starting ACP. */
    private fun installStubRelease(workspace: Path, label: String, exitCode: Int = 0): Path {
        val release = workspace.resolve("dist/agent").resolve(label)
        val binary = release.resolve("bin/acp-agent")
        Files.createDirectories(binary.parent)
        binary.toFile().writeText("#!/bin/bash\nprintf 'stub:%s\\n' \"\$*\"\nexit $exitCode\n")
        Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createSymbolicLink(workspace.resolve("dist/agent/current"), Path.of(label))
        return release
    }

    private fun run(workspace: Path, args: List<String>): Run {
        val process = ProcessBuilder(listOf(workspace.resolve("bin/acp-agent").toString()) + args)
            .directory(workspace.toFile())
            .start()
        process.outputStream.close()
        val stderr = process.errorStream.bufferedReader().readText()
        val stdout = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the wrapper did not exit")
        return Run(process.exitValue(), stdout.trim(), stderr.trim())
    }

    @Test
    fun `a launch without an installed release fails naming the remedy and builds nothing`() {
        val workspace = checkout("missing")

        val run = run(workspace, listOf("--profile", "work"))

        assertEquals(1, run.exitCode)
        assertTrue(run.stderr.contains("no agent release installed"), "unexpected stderr: ${run.stderr}")
        assertTrue(run.stderr.contains("run ./bin/build-agent"), "unexpected stderr: ${run.stderr}")
        assertEquals("", run.stdout, "the launcher must not write to the protocol stream")
        assertFalse(Files.exists(workspace.resolve("build/install")), "the launch must not build")
    }

    @Test
    fun `a launch execs the installed release, forwards the arguments and leases it`() {
        val workspace = checkout("exec")
        installStubRelease(workspace, "20260101T000000Z")

        val run = run(workspace, listOf("--profile", "work"))

        assertEquals(0, run.exitCode)
        assertEquals("stub:--profile work", run.stdout)
        val leases = workspace.resolve("dist/agent/leases/20260101T000000Z")
        assertEquals(1, leases.toFile().listFiles()?.size, "the launcher must lease the release it execs")
        assertFalse(Files.exists(workspace.resolve("build/install")), "the launch must not build")
    }

    @Test
    fun `an unknown argument reaches the agent and keeps its exit code`() {
        val workspace = checkout("unknown")
        installStubRelease(workspace, "20260101T000000Z", exitCode = 2)

        val run = run(workspace, listOf("--no-inner-sandbox"))

        assertEquals(2, run.exitCode)
        assertEquals("stub:--no-inner-sandbox", run.stdout)
    }

    @Test
    fun `only the direct launch wrapper remains`() {
        assertTrue(Files.isExecutable(sourceBin.resolve("acp-agent")))
        assertTrue(Files.isExecutable(sourceBin.resolve("build-agent")))
        assertFalse(Files.exists(sourceBin.resolve("acp-agent-sandbox")))
    }
}
