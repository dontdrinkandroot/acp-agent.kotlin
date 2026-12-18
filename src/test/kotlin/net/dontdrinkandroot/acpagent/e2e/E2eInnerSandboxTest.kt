package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.model.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.spec.Pins
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The inner sandbox's observable contract through a real agent process: a command cannot reach
 * the API key file, a coded env secret, an `.aiignore` target or a path outside the view, and its
 * `/proc` does not show the agent's root.
 *
 * The suite's harness disables the layer ([E2eAgentTest.agentArguments]) because it must test
 * the agent, not the host's namespace permissions; this class is the one that enables it and
 * skips with a stated reason when the host cannot run it (no usable helper, or the test process
 * already runs inside a namespace, where a nested sandbox is not a supported configuration).
 */
@OptIn(ExperimentalCoroutinesApi::class, UnstableApi::class)
@Pins("inner-sandbox", "Commands run inside an inner sandbox unless it is disabled")
@Pins("inner-sandbox", "The credentials stay out of the view")
@Pins("inner-sandbox", "Exclusions bound the command view")
class E2eInnerSandboxTest : E2eAgentTest() {

    /** The layer is on: the base class's `--no-inner-sandbox` is deliberately not passed. */
    override fun agentArguments(): List<String> = emptyList()

    private class Fixture(val projectDir: File, val stateDir: Path)

    /** Creates the project and state dirs, runs [setup] in the project, and tears both down. */
    private suspend fun withSandboxedFixture(
        prefix: String,
        setup: (File) -> Unit = {},
        block: suspend (Fixture) -> Unit,
    ) {
        val projectDir = Files.createTempDirectory("acp-agent-e2e-$prefix").toFile()
        val stateDir = Files.createTempDirectory("acp-agent-e2e-$prefix-state")
        try {
            setup(projectDir)
            block(Fixture(projectDir, stateDir))
        } finally {
            stateDir.toFile().deleteRecursively()
            projectDir.deleteRecursively()
        }
    }

    /** Runs one `bash` command through a fresh agent process and returns its captured output. */
    private suspend fun bashResult(
        fixture: Fixture,
        command: String,
        configJson: String? = null,
        configHome: File? = null,
    ): String {
        val server = MockOpenAiServer(
            fixture.projectDir.resolve("unused.txt").absolutePath,
            toolCall = MockToolCall("bash", buildJsonObject { put("command", command) }),
        )
        server.start()
        try {
            val connection = startConnectedAgent(
                server.port,
                fixture.stateDir.toFile(),
                configJson = configJson,
                workingDir = fixture.projectDir,
                configHome = configHome,
            )
            return try {
                connection.client.initialize(testClientInfo())
                val session = newSession(connection.client, fixture.projectDir, TestClientOperations())
                session.setConfigOption(SessionConfigId("mode"), SessionConfigOptionValue.of("bash"))
                val events = collectPrompt(session, listOf(ContentBlock.Text("Run it")))
                val updates = events.filterIsInstance<Event.SessionUpdateEvent>().map { it.update }
                val update = updates.filterIsInstance<SessionUpdate.ToolCallUpdate>().last()
                assertEquals(ToolCallStatus.COMPLETED, update.status, "the command must run: $update")
                (update.content ?: emptyList())
                    .filterIsInstance<ToolCallContent.Content>()
                    .map { it.content }
                    .filterIsInstance<ContentBlock.Text>()
                    .joinToString("") { it.text }
            } finally {
                connection.close()
            }
        } finally {
            server.stop()
        }
    }

    /** The reason this host cannot run the sandboxed scenarios, or null when it can. */
    private fun unavailableReason(): String? {
        val helper = System.getenv("PATH").orEmpty().split(':')
            .filter { it.isNotEmpty() }
            .map { Path.of(it, "bwrap") }
            .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
            ?: return "no bubblewrap helper on PATH"
        val version = run(helper.toString(), "--version")
        val parsed = Regex("""(\d+)\.(\d+)\.(\d+)""").find(version.output)?.groupValues?.drop(1)?.map(String::toInt)
        if (parsed == null || parsed[0] == 0 && parsed[1] < 7) return "bubblewrap is older than 0.7.0 (${version.output})"
        val start = run(helper.toString(), "--ro-bind", "/", "/", "/bin/true")
        if (start.exitCode != 0) return "bubblewrap cannot create its namespaces here: ${start.output}"
        // A nested sandbox is not a supported configuration: inside a container the outer
        // namespace already exists, and Docker's default seccomp profile denies the flags.
        val own = namespaceOf("self") ?: return "cannot read the test process's user namespace"
        val pidOne = namespaceOf("1")
        if (pidOne != null && pidOne != own) return "the test process already runs inside a user namespace ($own)"
        return null
    }

    private fun namespaceOf(pid: String): String? =
        runCatching { Files.readSymbolicLink(Path.of("/proc/$pid/ns/user")).toString() }.getOrNull()

    private class Outcome(val exitCode: Int, val output: String)

    private fun run(vararg argv: String): Outcome {
        val process = ProcessBuilder(argv.toList()).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = runCatching { process.inputStream.bufferedReader().readText() }.getOrDefault("")
        process.waitFor(10, TimeUnit.SECONDS)
        return Outcome(exitCode = if (process.isAlive) -1 else process.exitValue(), output = output)
    }

    /** The skip decision, stated per case so the log says which reason applied. */
    private fun skipIfUnusable(): Boolean {
        val reason = unavailableReason() ?: return false
        println("[skip] inner sandbox unavailable: $reason")
        return true
    }

    @Test
    fun `the API key file is unreachable from a command even inside a tier`() = runBlocking {
        if (skipIfUnusable()) return@runBlocking
        withSandboxedFixture("inner-key") { fixture ->
            // A tier around the agent's config directory is the shape that would hand the key
            // over; the view masks the directory, so the file is simply absent inside.
            val configHome = Files.createTempDirectory("acp-e2e-inner-key-home").toFile()
            try {
                val keyFile = configHome.resolve(Config.APP_CONFIG_DIR).resolve(Config.DEFAULT_API_KEY_FILE_NAME)
                val result = bashResult(
                    fixture,
                    "cat '$keyFile' 2>&1 || echo ABSENT; echo x > '$keyFile' 2>&1 || echo WRITE-REFUSED",
                    configJson = """{"permissions": {"readableDirectories": ["${configHome.absolutePath}"]}}""",
                    configHome = configHome,
                )
                assertTrue(!result.contains("sk-test-phase4"), "the key value must be unreachable: $result")
                assertTrue(result.contains("WRITE-REFUSED"), "the key file must refuse a write: $result")
                assertTrue(keyFile.isFile, "the host key file must survive unharmed")
                println("[ok] the API key file is unreachable from a command, even inside a tier")
            } finally {
                configHome.deleteRecursively()
            }
        }
    }

    @Test
    fun `an env local and an aiignore target read empty and refuse writes`() = runBlocking {
        if (skipIfUnusable()) return@runBlocking
        withSandboxedFixture(
            "inner-excluded",
            setup = { projectDir ->
                projectDir.resolve(".env.local").writeText("SECRET_KEY=super-secret-value\n")
                projectDir.resolve(".aiignore").writeText("secret.txt\n")
                projectDir.resolve("sub").mkdirs()
                projectDir.resolve("sub/.env.local").writeText("NESTED=super-secret-value\n")
                projectDir.resolve("secret.txt").writeText("SECRET_KEY=super-secret-value\n")
            },
        ) { fixture ->
            val flat = bashResult(fixture, "cat .env.local; echo '---'; cat sub/.env.local")
            assertTrue(!flat.contains("super-secret-value"), "both secrets must read empty: $flat")
            val ruleTarget = bashResult(fixture, "cat secret.txt")
            assertTrue(!ruleTarget.contains("super-secret-value"), "a rule target must read empty: $ruleTarget")
            val write = bashResult(fixture, "echo x >> .env.local 2>&1 || echo WRITE-REFUSED")
            assertTrue(write.contains("WRITE-REFUSED"), "a masked file must refuse a write: $write")
            println("[ok] coded env secrets and .aiignore targets are masked in the command view")
        }
    }

    @Test
    fun `a path outside the view is unreachable and proc shows no agent root`() = runBlocking {
        if (skipIfUnusable()) return@runBlocking
        val outside = Files.createTempDirectory("acp-e2e-inner-outside").toFile()
        try {
            outside.resolve("host-only.txt").writeText("HOST-ONLY\n")
            withSandboxedFixture("inner-escape") { fixture ->
                val escape = bashResult(fixture, "cat '${outside.resolve("host-only.txt")}' 2>&1 || echo ABSENT")
                assertTrue(!escape.contains("HOST-ONLY"), "a path outside cwd and tiers must be unreachable: $escape")
                val write = bashResult(fixture, "touch '${outside.resolve("written.txt")}' 2>&1 || echo WRITE-REFUSED")
                assertTrue(write.contains("WRITE-REFUSED"), "a write outside the view must fail: $write")
                assertTrue(!outside.resolve("written.txt").exists(), "nothing may be created outside the view")
                val processes = bashResult(fixture, "ls /proc | grep -c '^[0-9]*$'")
                val processCount = processes.trim().toIntOrNull() ?: Int.MAX_VALUE
                assertTrue(processCount < 10, "the private /proc shows only the command's tree, saw $processCount")
                println("[ok] a host path stays unreachable and /proc shows no agent root")
            }
        } finally {
            outside.deleteRecursively()
        }
    }
}
