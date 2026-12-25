package net.dontdrinkandroot.acpagent.e2e

import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The process-level startup contract (issue #84): the agent's argument parser is strict, and
 * `--profile <name>` is the only accepted input - a mistyped flag must never fall back to the
 * default profile, and a selected profile is really the file that gets read.
 *
 * These cases cannot go through the ACP client (the process exits before `initialize`), so
 * they launch the installed binary directly and inspect its exit code and stderr.
 */
@Pins("agent-process", "Startup arguments are strict")
@Pins("configuration", "A profile selects another configuration file")
@Pins("docker-sandbox", "The sandbox has its own entry point")
class E2eStartupArgumentsTest {

    private val binaryPath: String
        get() = System.getProperty("acp.agent.binary") ?: error("acp.agent.binary system property not set")

    /**
     * Runs the installed agent and returns its exit code plus the merged stderr/stdout. The
     * process exits before `initialize`, so these cases cannot go through the ACP client.
     */
    private fun runAgent(args: List<String>, configHome: File? = null): Pair<Int, String> {
        val process = ProcessBuilder(listOf(binaryPath) + args)
            .apply {
                environment().keys.removeIf { it.startsWith("DDR_ACP_AGENT_") }
                if (configHome != null) environment()["XDG_CONFIG_HOME"] = configHome.absolutePath
            }
            .redirectErrorStream(true)
            .start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the agent did not exit")
        return process.exitValue() to output
    }

    @Test
    fun `an unknown argument fails loudly instead of running on the default profile`() {
        val (exit, output) = runAgent(listOf("--profil", "work"))
        assertEquals(2, exit, "a mistyped argument must refuse startup: $output")
        assertTrue(
            output.contains("acp-agent: unknown argument '--profil'"),
            "the error must name the offending argument: $output",
        )
        assertTrue(
            output.contains("--profile <name>, --no-inner-sandbox and --consume-api-key"),
            "the error must state the accepted forms: $output",
        )
    }

    @Test
    fun `the two startup switches are accepted and repeatable`() {
        val configHome = isolatedConfigHome("{}")
        val (exit, output) = runAgent(
            listOf("--no-inner-sandbox", "--no-inner-sandbox", "--consume-api-key"),
            configHome,
        )
        // The process starts and then waits for the transport; killing it after the config was
        // read is enough to prove the arguments parsed (a refused parse exits 2 immediately).
        assertTrue(exit != 2, "the switches must parse: $output")
        assertTrue(!output.contains("unknown argument"), output)
        assertTrue(!output.contains("only together with"), output)
    }

    @Test
    fun `the consumed key file is gone after startup`() {
        val configHome = isolatedConfigHome("{}")
        val keyFile = configHome.resolve(Config.APP_CONFIG_DIR).resolve(Config.DEFAULT_API_KEY_FILE_NAME)
        assertTrue(keyFile.isFile, "the fixture key must exist before the start")
        val (exit, output) = runAgent(listOf("--no-inner-sandbox", "--consume-api-key"), configHome)
        assertTrue(exit != 2, "consumption is valid with the disabled inner sandbox: $output")
        assertTrue(!keyFile.exists(), "the resolved key file must be deleted after loading it")
    }

    @Test
    fun `a lone consume-api-key exits 2 without touching the file`() {
        val configHome = isolatedConfigHome("{}")
        val keyFile = configHome.resolve(Config.APP_CONFIG_DIR).resolve(Config.DEFAULT_API_KEY_FILE_NAME)
        val (exit, output) = runAgent(listOf("--consume-api-key"), configHome)
        assertEquals(2, exit, "the pairing rule must refuse the lone flag: $output")
        assertTrue(
            output.contains("--consume-api-key") && output.contains("--no-inner-sandbox"),
            "the refusal must name both flags: $output",
        )
        assertTrue(keyFile.isFile, "a refused startup must never delete the key")
    }

    @Test
    fun `the removed launcher flag is not special-cased`() {
        val (exit, output) = runAgent(listOf("--skip-pull"))
        assertEquals(2, exit, "the removed flag must fail the strict parser: $output")
        assertTrue(output.contains("unknown argument '--skip-pull'"), "the error must name the flag: $output")
    }

    /**
     * An isolated config home with a valid key file and `config.json`, so a scenario's
     * failure can only come from what the scenario itself sets - never from the ambient
     * configuration of the machine running the tests.
     */
    private fun isolatedConfigHome(configJson: String = "{}"): File {
        val configHome = Files.createTempDirectory("acp-e2e-startup-home").toFile().apply { deleteOnExit() }
        val configDir = configHome.resolve(Config.APP_CONFIG_DIR).apply { mkdirs() }
        val keyFile = configDir.resolve(Config.DEFAULT_API_KEY_FILE_NAME)
        keyFile.writeText("sk-test\n")
        Files.setPosixFilePermissions(keyFile.toPath(), PosixFilePermissions.fromString("rw-------"))
        configDir.resolve(Config.CONFIG_FILE_NAME).writeText(configJson)
        return configHome
    }

    @Test
    fun `the reserved default profile name is refused at startup`() {
        val (exit, output) = runAgent(listOf("--profile", "default"))
        assertEquals(2, exit, "the reserved profile name must fail startup: $output")
        assertTrue(
            output.contains("--profile must not be 'default'"),
            "the error must name the reserved profile: $output",
        )
    }

    @Test
    fun `a selected profile is the file that gets read`() {
        val configHome = isolatedConfigHome("""{"tools": {"maxTurnRequests": 7}}""")
        // The default file is valid; the selected profile is broken, so only reading the
        // profile can produce this failure - a silent fallback to the default would start.
        configHome.resolve(Config.APP_CONFIG_DIR).resolve("work.json")
            .writeText("""{"tools": {"maxTurnRequests": 0}}""")

        val (exit, output) = runAgent(listOf("--profile", "work"), configHome)
        assertEquals(2, exit, "a broken config file is a startup input error, not a crash: $output")
        assertTrue(
            output.contains("work.json") && output.contains("tools.maxTurnRequests must be at least 1"),
            "the failure must name the selected profile and the broken key: $output",
        )
    }
}
