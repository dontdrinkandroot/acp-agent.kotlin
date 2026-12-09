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
 * The install/prune semantics of `bin/agent-install.sh`, driven through its own functions: a
 * reinstall must never remove the release a running launcher is using, while a superseded release
 * whose launchers are gone must not linger.
 */
@Pins("docker-sandbox", "An installed release outlives the install that replaces it")
class AgentInstallScriptTest {

    private val helper: Path = Path.of("bin/agent-install.sh").toAbsolutePath()

    private class Run(val exitCode: Int, val stdout: String, val stderr: String)

    private fun tempWorkspace(prefix: String): Path =
        Files.createTempDirectory(Path.of("build").toAbsolutePath(), "agent-install-$prefix-")

    /** A stand-in for `build/install/acp-agent`, satisfying the launcher's executable check. */
    private fun fakeDistribution(workspace: Path, name: String): Path {
        val distribution = workspace.resolve(name)
        val binary = distribution.resolve("bin/acp-agent")
        Files.createDirectories(binary.parent)
        binary.toFile().writeText("#!/bin/bash\nexit 0\n")
        Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwxr-xr-x"))
        return distribution
    }

    /** Runs a driver script with the helper sourced; the driver sees the workspace as `$1`. */
    private fun runHelper(workspace: Path, body: String, vararg args: Path): Run {
        val driver = workspace.resolve("driver.sh")
        driver.toFile().writeText("#!/bin/bash\nset -euo pipefail\n. \"$helper\"\n$body")
        val process = ProcessBuilder(listOf("bash", driver.toString(), workspace.toString()) + args.map(Path::toString))
            .directory(workspace.toFile())
            .start()
        process.outputStream.close()
        val stderr = process.errorStream.bufferedReader().readText()
        val stdout = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the driver did not exit")
        return Run(process.exitValue(), stdout.trim(), stderr.trim())
    }

    @Test
    fun `a release leased by a live launcher survives a reinstall`() {
        val workspace = tempWorkspace("leased")
        val first = fakeDistribution(workspace, "first")
        val second = fakeDistribution(workspace, "second")

        val run = runHelper(
            workspace,
            """
            root="${'$'}1/dist/agent"
            a=${'$'}(agent_install_release "${'$'}root" "${'$'}2" 20260101T000000Z)
            agent_lease_current "${'$'}root" test >/dev/null
            b=${'$'}(agent_install_release "${'$'}root" "${'$'}3" 20260102T000000Z)
            agent_prune_releases "${'$'}root"
            printf '%s %s %s\n' "${'$'}a" "${'$'}b" "${'$'}(readlink "${'$'}root/current")"
            """.trimIndent(),
            first, second,
        )

        assertEquals(0, run.exitCode, run.stderr)
        val root = workspace.resolve("dist/agent")
        assertTrue(Files.isDirectory(root.resolve("20260101T000000Z")), "the leased release must survive")
        assertTrue(Files.isDirectory(root.resolve("20260102T000000Z")))
        assertEquals("20260102T000000Z", Files.readSymbolicLink(root.resolve("current")).toString())
    }

    @Test
    fun `a superseded release of a dead launcher is pruned`() {
        val workspace = tempWorkspace("dead")
        val first = fakeDistribution(workspace, "first")
        val second = fakeDistribution(workspace, "second")

        val run = runHelper(
            workspace,
            """
            root="${'$'}1/dist/agent"
            agent_install_release "${'$'}root" "${'$'}2" 20260101T000000Z >/dev/null
            mkdir -p "${'$'}root/leases/20260101T000000Z"
            : >"${'$'}root/leases/20260101T000000Z/2147483646"
            agent_install_release "${'$'}root" "${'$'}3" 20260102T000000Z >/dev/null
            agent_prune_releases "${'$'}root"
            """.trimIndent(),
            first, second,
        )

        assertEquals(0, run.exitCode, run.stderr)
        val root = workspace.resolve("dist/agent")
        assertFalse(Files.exists(root.resolve("20260101T000000Z")), "the dead release must be pruned")
        assertTrue(Files.isDirectory(root.resolve("20260102T000000Z")))
        assertEquals("20260102T000000Z", Files.readSymbolicLink(root.resolve("current")).toString())
    }

    @Test
    fun `the current release is kept without any lease`() {
        val workspace = tempWorkspace("current")
        val distribution = fakeDistribution(workspace, "first")

        val run = runHelper(
            workspace,
            """
            root="${'$'}1/dist/agent"
            agent_install_release "${'$'}root" "${'$'}2" 20260101T000000Z >/dev/null
            agent_prune_releases "${'$'}root"
            """.trimIndent(),
            distribution,
        )

        assertEquals(0, run.exitCode, run.stderr)
        assertTrue(Files.isDirectory(workspace.resolve("dist/agent/20260101T000000Z")))
    }
}
