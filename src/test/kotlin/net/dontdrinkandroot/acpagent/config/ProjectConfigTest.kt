package net.dontdrinkandroot.acpagent.config

import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The project overlay (issue #85): `<cwd>/.ddr-acp-agent/config.json` may carry a `permissions`
 * group and the `tools.agentsMdBudget` group, and is strict at every level - unlike the global
 * file, an unknown key fails loudly, because this file's only job is to widen (or narrow) trust
 * and to pin the one budget a checkout sets for itself, and a silently ignored key would look
 * like a grant that is not there.
 */
@Pins("configuration", "The project overlay is resolved per session")
@Pins("configuration", "The project overlay overrides the AGENTS.md budget field by field")
@Pins("configuration", "The sandbox group controls command cache sharing")
class ProjectConfigTest {

    private val cwd: Path = Files.createTempDirectory("acp-project-cwd")

    private fun projectFile(): Path = cwd.resolve(PROJECT_CONFIG_DIR).resolve(PROJECT_CONFIG_FILE)

    private fun write(json: String): Path {
        cwd.resolve(PROJECT_CONFIG_DIR).createDirectories()
        return projectFile().apply { writeText(json) }
    }

    /** Asserts the read fails, names the file, and returns the message after the prefix. */
    private fun refusal(json: String): String {
        write(json)
        val message = assertFailsWith<IllegalArgumentException> { readProjectConfig(cwd) }.message!!
        val prefix = "project file '${projectFile()}': "
        assertTrue(message.startsWith(prefix), "the failure must name the file, was: $message")
        return message.removePrefix(prefix)
    }

    @Test
    fun `a missing project file means no change`() {
        assertNull(readProjectConfig(cwd), "a project without an overlay must behave exactly as before")
    }

    @Test
    fun `a legacy ai overlay location is ignored`() {
        cwd.resolve(".ai").createDirectories().resolve("ddr-acp-agent.json")
            .writeText("""{"permissions": {"unlistedPaths": "deny"}}""")
        assertNull(readProjectConfig(cwd), "only .ddr-acp-agent/config.json is read")
    }

    @Test
    fun `an empty overlay is legal and changes nothing`() {
        assertEquals(ConfigFile.Permissions(), parseProjectConfig("{}").permissions)
        assertEquals(ConfigFile.Permissions(), parseProjectConfig("""{"permissions": {}}""").permissions)
        assertEquals(
            ConfigFile.Permissions(),
            parseProjectConfig("""{"permissions": null}""").permissions,
            "an explicit null group is 'not configured', like the global parser",
        )
    }

    @Test
    fun `an unknown top-level key is refused`() {
        assertEquals(
            "unknown key 'permission': a project file may only carry a permissions group, a " +
                    "tools.agentsMdBudget group and the \$schema directive",
            refusal("""{"permission": {}}"""),
        )
    }

    @Test
    fun `a known global group is refused with a pointer to config json`() {
        val message = refusal("""{"openRouter": {"defaultModel": "m/n"}}""")
        assertTrue(message.contains("'openRouter' cannot be set in a project file"), message)
        assertTrue(
            message.contains("only permissions.* and tools.agentsMdBudget are project-overridable"),
            "the message must state what this file may carry: $message",
        )
        assertTrue(message.contains("config.json"), "the message must name the place the key belongs: $message")
    }

    @Test
    fun `a tool setting outside the budget group is refused with its home`() {
        assertEquals(
            "'tools.maxTurnRequests' cannot be set in a project file: only tools.agentsMdBudget is " +
                    "project-overridable (configure 'tools' in config.json)",
            refusal("""{"tools": {"maxTurnRequests": 3}}"""),
        )
    }

    @Test
    fun `every global-only root key is refused`() {
        // `tools` is no longer among them: it is accepted for the one budget group, and its
        // other keys are refused inside it (see the tool-setting case above).
        listOf("openRouter", "mcp", "scratchDir", "sandbox").forEach { key ->
            assertTrue(
                refusal("""{"$key": {}}""").contains("'$key' cannot be set in a project file"),
                "expected '$key' to be refused with the config.json pointer",
            )
        }
    }

    @Test
    fun `the overlay carries the agents md budget group`() {
        val config = parseProjectConfig(
            """{"permissions": {"unlistedPaths": "deny"}, "tools": {"agentsMdBudget": {"lines": 300}}}"""
        )
        assertEquals(UnlistedPaths.DENY, config.permissions.unlistedPaths)
        assertEquals(ConfigFile.Tools.AgentsMdBudget(lines = 300), config.agentsMdBudget)
    }

    @Test
    fun `an empty tools group changes nothing`() {
        val config = parseProjectConfig("""{"tools": {}}""")
        assertNull(config.agentsMdBudget, "an empty group inherits the whole budget")
        assertEquals(ConfigFile.Permissions(), config.permissions)
    }

    @Test
    fun `an unknown budget field is refused naming the fields the group defines`() {
        assertEquals(
            "unknown key 'tools.agentsMdBudget.bytes': only lines, kib can be set in a project file",
            refusal("""{"tools": {"agentsMdBudget": {"bytes": 49152}}}"""),
        )
    }

    @Test
    fun `an unusable budget value is refused like in config json`() {
        assertEquals(
            "tools.agentsMdBudget.kib must be at least 1, got 0",
            refusal("""{"tools": {"agentsMdBudget": {"kib": 0}}}"""),
        )
    }

    @Test
    fun `an unknown key inside permissions is refused`() {
        assertEquals(
            "unknown key 'permissions.readableDirectorie': only readableDirectories, writableDirectories, " +
                    "unlistedPaths can be set in a project file",
            refusal("""{"permissions": {"readableDirectorie": ["/srv"]}}"""),
        )
    }

    @Test
    fun `permissions must be an object`() {
        assertEquals("permissions must be an object", refusal("""{"permissions": []}"""))
    }

    @Test
    fun `the top level must be an object`() {
        assertEquals("top level must be a JSON object", refusal("""[]"""))
    }

    @Test
    fun `invalid json is refused`() {
        assertTrue(refusal("{oops").startsWith("not valid JSON"), "expected a parse failure naming the file")
    }

    @Test
    fun `a relative path is refused`() {
        assertEquals(
            "permissions.readableDirectories entries must be absolute paths, got 'srv/git'",
            refusal("""{"permissions": {"readableDirectories": ["srv/git"]}}"""),
        )
    }

    @Test
    fun `the filesystem root is refused`() {
        assertEquals(
            "permissions.writableDirectories entries must not be the filesystem root",
            refusal("""{"permissions": {"writableDirectories": ["/"]}}"""),
        )
    }

    @Test
    fun `a named directory that is missing is not a parse error`() {
        // The directory check lives where the tiers are resolved (global and project alike),
        // not in the parser: a missing or non-directory entry is warned about and ignored.
        val missing = cwd.resolve("missing-tier")
        write("""{"permissions": {"readableDirectories": ["$missing"]}}""")
        val source = readProjectConfig(cwd)
        assertEquals(
            listOf(missing.toString()),
            source?.config?.permissions?.readableDirectories,
            "the parser keeps the entry; the resolver decides whether it is usable",
        )
    }

    @Test
    fun `a named path that is a file is not a parse error`() {
        val file = cwd.resolve("not-a-tier").apply { writeText("x") }
        write("""{"permissions": {"writableDirectories": ["$file"]}}""")
        assertEquals(
            listOf(file.toString()),
            readProjectConfig(cwd)?.config?.permissions?.writableDirectories,
        )
    }

    @Test
    fun `duplicates and trailing slashes collapse`() {
        val directory = Files.createTempDirectory("acp-project-tier").toString()
        val permissions = parseProjectConfig(
            """{"permissions": {"readableDirectories": ["$directory/", "$directory", "$directory//"]}}"""
        ).permissions
        assertEquals(listOf(directory), permissions.readableDirectories)
    }

    @Test
    fun `unlisted paths parse case-insensitively`() {
        assertEquals(
            UnlistedPaths.DENY,
            parseProjectConfig("""{"permissions": {"unlistedPaths": "DENY"}}""").permissions.unlistedPaths,
        )
    }

    @Test
    fun `the source names the file it was read from`() {
        val file = write("""{"permissions": {"unlistedPaths": "deny"}}""")
        val source = readProjectConfig(cwd)
        assertEquals(file, source?.file)
        assertEquals(UnlistedPaths.DENY, source?.config?.permissions?.unlistedPaths)
    }

    @Test
    fun `an editor directive is accepted and changes nothing`() {
        val config = parseProjectConfig(
            """{"${SCHEMA_DIRECTIVE}": "https://example.test/project.json",
               "permissions": {"unlistedPaths": "deny"}}"""
        )
        assertEquals(UnlistedPaths.DENY, config.permissions.unlistedPaths)
        assertNull(config.agentsMdBudget, "the directive must not become configuration")
        assertEquals(
            ConfigFile.Permissions(),
            parseProjectConfig("""{"${SCHEMA_DIRECTIVE}": null}""").permissions,
            "an explicit null directive is 'not configured', like every other nullable key",
        )
    }

    @Test
    fun `a malformed editor directive is refused naming the key`() {
        assertEquals(
            "\$schema must be a string",
            refusal("""{"${SCHEMA_DIRECTIVE}": 1}"""),
            "the directive is only exempt from being unknown, not from being typed",
        )
    }

    @Test
    fun `the published schema's example is a legal overlay`() {
        // The example the schema documents must be a file the parser accepts, or the completion
        // would guide the user into a startup failure.
        val directory = Files.createTempDirectory("acp-project-tier").toString()
        val config = parseProjectConfig(
            """{
              "${SCHEMA_DIRECTIVE}": "https://raw.githubusercontent.com/dontdrinkandroot/acp-agent.kotlin/main/schemas/project-config.schema.json",
              "permissions": {
                "readableDirectories": ["$directory"],
                "writableDirectories": ["$directory"],
                "unlistedPaths": "prompt"
              },
              "tools": {"agentsMdBudget": {"lines": 300, "kib": 24}}
            }"""
        )
        assertEquals(listOf(directory), config.permissions.readableDirectories)
        assertEquals(listOf(directory), config.permissions.writableDirectories)
        assertEquals(ConfigFile.Tools.AgentsMdBudget(lines = 300, kib = 24), config.agentsMdBudget)
    }
}
