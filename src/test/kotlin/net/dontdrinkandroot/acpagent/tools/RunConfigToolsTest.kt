package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ClientCapabilities
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.SessionModeId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.llm.llmWireJson
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import kotlin.test.*

@Pins("run-configurations", "Run configurations live in a project file")
@Pins("run-configurations", "Run-configuration writes need build or bash mode")
@Pins("run-configurations", "The create tool validates name and command")
@Pins("run-configurations", "The delete tool removes one entry")
@Pins("run-configurations", "The generic file tools cannot write the configuration file")
@Pins("run-configurations", "The update tool is field-level")
class RunConfigToolsTest {

    private fun tempDir(): String = Files.createTempDirectory("acp-run-cfg").toString()

    private fun runJsonPath(dir: String): java.nio.file.Path =
        java.nio.file.Path.of(dir, ".ddr-acp-agent", "run.json")

    private fun writeRunJson(dir: String, text: String) {
        val path = runJsonPath(dir)
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    private fun configs(dir: String): List<RunConfig> = loadRunConfigs(dir)

    private fun entryExtra(dir: String, name: String): Int {
        val root = parseRunConfigRoot(Files.readString(runJsonPath(dir)))
        val entry = root[name] as kotlinx.serialization.json.JsonObject
        return (entry["extra"] as kotlinx.serialization.json.JsonPrimitive).content.toInt()
    }

    private fun context(cwd: String) = ToolContext(
        cwd = cwd,
        client = null,
        clientCapabilities = ClientCapabilities(),
        sessionId = SessionId("sess_test"),
        fileExclusions = testExclusions(cwd),
        commandRunner = DirectCommandRunner(cwd, 600),
    )

    @Test
    fun `create adds an entry`() {
        val dir = tempDir()
        val config = createRunConfig(dir, "test", "npm test", "Run unit tests")
        assertEquals(RunConfig("test", "npm test", "Run unit tests"), config)
        assertEquals(config, configs(dir).single())
    }

    @Test
    fun `writes to the run json are pretty printed`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "Run unit tests")
        val text = Files.readString(runJsonPath(dir))
        assertTrue(text.startsWith("{\n"), text)
        assertTrue(text.contains("\n    \"test\": {\n"), text)
        assertEquals(RunConfig("test", "npm test", "Run unit tests"), configs(dir).single())
    }

    @Test
    fun `create is rejected for an existing name`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val e = assertFailsWith<RunConfigException> { createRunConfig(dir, "test", "other", null) }
        assertTrue(e.message!!.contains("already exists"), e.message)
    }

    @Test
    fun `create is rejected for a blank command and writes nothing`() {
        val dir = tempDir()
        val e = assertFailsWith<RunConfigException> { createRunConfig(dir, "test", "   ", null) }
        assertTrue(e.message!!.contains("requires a command"), e.message)
        assertTrue(!Files.exists(runJsonPath(dir)), "no file must be written on failure")
    }

    @Test
    fun `create on a missing file creates it`() {
        val dir = tempDir()
        createRunConfig(dir, "a", "echo a", null)
        assertTrue(Files.exists(runJsonPath(dir)))
        assertEquals("echo a", configs(dir).single().command)
    }

    @Test
    fun `update changes only the command`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "desc")
        val updated = updateRunConfig(dir, "test", "npm test -- --watch", null)
        assertEquals("npm test -- --watch", updated.command)
        assertEquals("desc", updated.description)
        assertEquals(RunConfig("test", "npm test -- --watch", "desc"), configs(dir).single())
    }

    @Test
    fun `update changes only the description`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "old")
        val updated = updateRunConfig(dir, "test", null, "new")
        assertEquals("npm test", updated.command)
        assertEquals("new", updated.description)
        assertEquals(RunConfig("test", "npm test", "new"), configs(dir).single())
    }

    @Test
    fun `update clears the description with an empty string`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "old")
        val updated = updateRunConfig(dir, "test", null, "  ")
        assertNull(updated.description)
        assertEquals(RunConfig("test", "npm test", null), configs(dir).single())
    }

    @Test
    fun `update rejects a blank command`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val e = assertFailsWith<RunConfigException> { updateRunConfig(dir, "test", "  ", null) }
        assertTrue(e.message!!.contains("blank command"), e.message)
    }

    @Test
    fun `update rejects when nothing is provided`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val e = assertFailsWith<RunConfigException> { updateRunConfig(dir, "test", null, null) }
        assertTrue(e.message!!.contains("Nothing to update"), e.message)
    }

    @Test
    fun `update rejects an unknown name`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val e = assertFailsWith<RunConfigException> { updateRunConfig(dir, "nope", null, "x") }
        assertTrue(e.message!!.contains("Unknown run configuration \"nope\""), e.message)
    }

    @Test
    fun `delete removes the entry`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "d")
        val deleted = deleteRunConfig(dir, "test")
        assertEquals("test", deleted.name)
        assertTrue(configs(dir).isEmpty())
    }

    @Test
    fun `delete rejects an unknown name`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val e = assertFailsWith<RunConfigException> { deleteRunConfig(dir, "nope") }
        assertTrue(e.message!!.contains("Unknown run configuration \"nope\""), e.message)
    }

    @Test
    fun `corrupt file refuses create and leaves it unchanged`() {
        val dir = tempDir()
        writeRunJson(dir, "{not json")
        val e = assertFailsWith<RunConfigException> { createRunConfig(dir, "test", "npm test", null) }
        assertTrue(e.message!!.contains("refusing to modify"), e.message)
        assertEquals("{not json", Files.readString(runJsonPath(dir)))
    }

    @Test
    fun `unknown entry fields survive a create round trip`() {
        val dir = tempDir()
        writeRunJson(dir, """{"existing":{"command":"x","extra":42}}""")
        createRunConfig(dir, "new", "y", null)
        assertEquals(42, entryExtra(dir, "existing"))
    }

    @Test
    fun `tool modes and mutation flags are correct`() {
        val expect = listOf(SessionModeId("build"), SessionModeId("bash"))
        assertTrue(ListRunConfigsTool("/tmp").modes.isEmpty())
        assertTrue(!ListRunConfigsTool("/tmp").mutating)
        assertTrue(CreateRunConfigTool("/tmp").mutating)
        assertTrue(UpdateRunConfigTool("/tmp").mutating)
        assertTrue(DeleteRunConfigTool("/tmp").mutating)
        assertEquals(expect, CreateRunConfigTool("/tmp").modes)
        assertEquals(expect, UpdateRunConfigTool("/tmp").modes)
        assertEquals(expect, DeleteRunConfigTool("/tmp").modes)
    }

    @Test
    fun `schemas pin the four tools with the create vs update command difference`() {
        assertEquals(
            """{"type":"object","properties":{},"required":[]}""",
            llmWireJson.encodeToString(ListRunConfigsTool("/tmp").parameters),
        )
        val name = """{"type":"string","description":"Name of the run configuration"}"""
        val command = """{"type":"string","description":"Shell command to run once the configuration is executed"}"""
        val description = """{"type":"string","description":"Optional human-readable description of the configuration"}"""
        assertEquals(
            """{"type":"object","properties":{"name":$name,"command":$command,"description":$description},"required":["name","command"]}""",
            llmWireJson.encodeToString(CreateRunConfigTool("/tmp").parameters),
        )
        assertEquals(
            """{"type":"object","properties":{"name":$name,"command":$command,"description":$description},"required":["name"]}""",
            llmWireJson.encodeToString(UpdateRunConfigTool("/tmp").parameters),
        )
        assertEquals(
            """{"type":"object","properties":{"name":{"type":"string","description":"Name of the run configuration to delete"}},"required":["name"]}""",
            llmWireJson.encodeToString(DeleteRunConfigTool("/tmp").parameters),
        )
    }

    @Test
    fun `titles show the write arguments`() {
        // Behavioral change: titles lead with the config name now and are
        // order-independent, so client-side elision cannot hide which config
        // a write tool touches.
        assertEquals(
            "create_run_config(test: echo hello, description: unit)",
            CreateRunConfigTool("/tmp").title(
                buildJsonObject {
                    put("name", "test")
                    put("command", "echo hello")
                    put("description", "unit")
                },
            ),
        )
        assertEquals(
            "update_run_config(test: echo new)",
            UpdateRunConfigTool("/tmp").title(
                buildJsonObject {
                    put("name", "test")
                    put("command", "echo new")
                },
            ),
        )
        assertEquals(
            "delete_run_config(test)",
            DeleteRunConfigTool("/tmp").title(buildJsonObject { put("name", "test") }),
        )
    }

    @Test
    fun `list tool output names configs`() = runBlocking {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", "unit")
        val result = ListRunConfigsTool(dir).execute(buildJsonObject {}, context(dir))
        assertTrue(!result.isError, result.text)
        assertTrue(result.text.contains("test - unit"), result.text)
        assertTrue(result.text.contains("npm test"), result.text)
    }

    @Test
    fun `list tool notes when empty`() = runBlocking {
        val dir = tempDir()
        val result = ListRunConfigsTool(dir).execute(buildJsonObject {}, context(dir))
        assertTrue(result.text.contains("No run configurations"), result.text)
    }

    @Test
    fun `dedicated read and write tools keep access to the excluded run config file`() = runBlocking {
        // Issue #70: `.ddr-acp-agent/run.json` is excluded from the generic file tools,
        // the dedicated tools are the only sanctioned writers.
        val dir = tempDir()
        val create = CreateRunConfigTool(dir).execute(
            buildJsonObject { put("name", "executable"); put("command", "chmod +x bin/*") },
            context(dir),
        )
        assertFalse(create.isError, create.text)
        assertTrue(runJsonPath(dir).toFile().isFile, "create_run_config must keep writing the excluded file")

        val listed = ListRunConfigsTool(dir).execute(buildJsonObject {}, context(dir))
        assertFalse(listed.isError, listed.text)
        assertTrue(listed.text.contains("chmod +x bin/*"), listed.text)

        val update = UpdateRunConfigTool(dir).execute(
            buildJsonObject { put("name", "executable"); put("command", "find bin -type f -exec chmod +x {} +") },
            context(dir),
        )
        assertFalse(update.isError, update.text)

        val delete = DeleteRunConfigTool(dir).execute(buildJsonObject { put("name", "executable") }, context(dir))
        assertFalse(delete.isError, delete.text)
        assertTrue(configs(dir).isEmpty(), delete.text)
    }

    @Test
    fun `the dedicated tools keep working while a project rule hides the file`() = runBlocking {
        // The dedicated tools touch the file directly, never through the
        // policy: hiding the file from the generic tools does not take the
        // supported management path away.
        val dir = tempDir()
        java.io.File(dir, ".aiignore").writeText(".ddr-acp-agent/run.json\n")
        val create = CreateRunConfigTool(dir).execute(
            buildJsonObject { put("name", "test"); put("command", "npm test") },
            context(dir),
        )
        assertFalse(create.isError, create.text)
        val listed = ListRunConfigsTool(dir).execute(buildJsonObject {}, context(dir))
        assertFalse(listed.isError, listed.text)
        assertTrue(listed.text.contains("npm test"), listed.text)
    }

    @Test
    fun `a legacy ai run json reads as no configurations while the tools write the new path`() {
        val dir = tempDir()
        val legacy = java.nio.file.Path.of(dir, ".ai", "run.json")
        Files.createDirectories(legacy.parent)
        val legacyText = """{"legacy":{"command":"echo legacy"}}"""
        Files.writeString(legacy, legacyText)

        assertTrue(loadRunConfigs(dir).isEmpty(), "the legacy .ai/run.json is ignored")

        createRunConfig(dir, "test", "npm test", null)
        assertTrue(runJsonPath(dir).toFile().isFile, "the tools write .ddr-acp-agent/run.json")
        assertEquals(legacyText, Files.readString(legacy), "the legacy file is untouched")
    }

    @Test
    fun `explicit json null command is rejected by create and update`() = runBlocking {
        val dir = tempDir()
        val create = CreateRunConfigTool(dir).execute(
            buildJsonObject { put("name", "test"); put("command", JsonNull) },
            context(dir),
        )
        assertTrue(create.isError)
        assertEquals("'command' must not be null", create.text)
        assertTrue(configs(dir).isEmpty(), "a null command must not write anything")

        createRunConfig(dir, "test", "npm test", null)
        val update = UpdateRunConfigTool(dir).execute(
            buildJsonObject { put("name", "test"); put("command", JsonNull) },
            context(dir),
        )
        assertTrue(update.isError)
        assertEquals("'command' must not be null", update.text)
    }

    @Test
    fun `update rejects a blank name with the clean error result`() = runBlocking {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val create = CreateRunConfigTool(dir).execute(
            buildJsonObject { put("name", " "); put("command", "x") },
            context(dir),
        )
        val update = UpdateRunConfigTool(dir).execute(
            buildJsonObject { put("name", " "); put("command", "x") },
            context(dir),
        )
        // #47: blank-name validation must map through runConfigResult like create
        assertTrue(update.isError, update.text)
        assertEquals("Run configuration name must not be blank", update.text)
        assertEquals(create.text, update.text)
        assertEquals(RunConfig("test", "npm test", null), configs(dir).single())
    }

    @Test
    fun `delete rejects a blank name with the clean error result`() = runBlocking {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        val delete = DeleteRunConfigTool(dir).execute(
            buildJsonObject { put("name", " ") },
            context(dir),
        )
        // #47: blank-name validation must map through runConfigResult like create
        assertTrue(delete.isError, delete.text)
        assertEquals("Run configuration name must not be blank", delete.text)
        assertEquals(RunConfig("test", "npm test", null), configs(dir).single())
    }

    @Test
    fun `blank names are rejected as RunConfigException by all write helpers`() {
        val dir = tempDir()
        createRunConfig(dir, "test", "npm test", null)
        // #47: the write helpers' name validation must use RunConfigException so
        // runConfigResult maps it to the clean error result in all three tools
        assertFailsWith<RunConfigException> { createRunConfig(dir, " ", "x", null) }
        assertFailsWith<RunConfigException> { updateRunConfig(dir, " ", "x", null) }
        assertFailsWith<RunConfigException> { deleteRunConfig(dir, " ") }
    }
}
