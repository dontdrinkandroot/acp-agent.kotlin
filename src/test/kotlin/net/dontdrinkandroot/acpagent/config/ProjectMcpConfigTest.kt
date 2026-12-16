package net.dontdrinkandroot.acpagent.config

import com.agentclientprotocol.model.EnvVariable
import com.agentclientprotocol.model.HttpHeader
import com.agentclientprotocol.model.McpServer
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.*

/**
 * The project MCP declaration (`<cwd>/.ddr-acp-agent/mcp.json`): a strict, literal, name-keyed
 * mirror of the client's `mcpServers` shape, resolved from the session cwd.
 */
@Pins("mcp-consumption", "The project MCP declaration is strict and literal")
class ProjectMcpConfigTest {

    private val cwd: Path = Files.createTempDirectory("acp-project-mcp-cwd")

    private fun projectFile(): Path = cwd.resolve(PROJECT_CONFIG_DIR).resolve(PROJECT_MCP_FILE)

    private fun write(json: String): Path {
        cwd.resolve(PROJECT_CONFIG_DIR).createDirectories()
        return projectFile().apply { writeText(json) }
    }

    /** Asserts the read fails, names the file, and returns the message after the prefix. */
    private fun refusal(json: String): String {
        write(json)
        val message = assertFailsWith<IllegalArgumentException> { readProjectMcpConfig(cwd) }.message!!
        val prefix = "project MCP file '${projectFile()}': "
        assertTrue(message.startsWith(prefix), "the failure must name the file, was: $message")
        return message.removePrefix(prefix)
    }

    @Test
    fun `a missing project MCP file means no change`() {
        assertNull(readProjectMcpConfig(cwd), "a project without an MCP file must behave exactly as before")
    }

    @Test
    fun `a legacy ai MCP location is ignored`() {
        cwd.resolve(".ai").createDirectories().resolve("mcp.json")
            .writeText("""{"mcpServers": {"db": {"type": "stdio", "command": "db"}}}""")
        assertNull(readProjectMcpConfig(cwd), "only .ddr-acp-agent/mcp.json is read")
    }

    @Test
    fun `a stdio server is parsed with literal values`() {
        val config = parseProjectMcpConfig(
            """{
              "mcpServers": {
                "db": {
                  "type": "stdio",
                  "command": "npx",
                  "args": ["-y", " db-mcp ", "${'$'}{TOKEN}"],
                  "env": {"PGURL": "${'$'}{PGURL}", "EMPTY": ""}
                }
              }
            }"""
        )
        assertEquals(
            listOf(
                McpServer.Stdio(
                    name = "db",
                    command = "npx",
                    args = listOf("-y", " db-mcp ", "${'$'}{TOKEN}"),
                    env = listOf(EnvVariable("PGURL", "${'$'}{PGURL}"), EnvVariable("EMPTY", "")),
                )
            ),
            config,
        )
    }

    @Test
    fun `http and sse servers are parsed with headers`() {
        val config = parseProjectMcpConfig(
            """{
              "mcpServers": {
                "docs": {
                  "type": "http",
                  "url": "https://example.test/mcp",
                  "headers": {"Authorization": "Bearer literal", "X-Token": "${'$'}{TOKEN}"}
                },
                "events": {
                  "type": "sse",
                  "url": "http://127.0.0.1:64442/sse",
                  "headers": {"IJ_MCP_SERVER_PROJECT_PATH": "/srv/project"}
                }
              }
            }"""
        )
        assertEquals(
            listOf(
                McpServer.Http(
                    name = "docs",
                    url = "https://example.test/mcp",
                    headers = listOf(
                        HttpHeader("Authorization", "Bearer literal"),
                        HttpHeader("X-Token", "${'$'}{TOKEN}"),
                    ),
                ),
                McpServer.Sse(
                    name = "events",
                    url = "http://127.0.0.1:64442/sse",
                    headers = listOf(HttpHeader("IJ_MCP_SERVER_PROJECT_PATH", "/srv/project")),
                ),
            ),
            config,
        )
    }

    @Test
    fun `an empty mcpServers group is legal and adds no server`() {
        assertEquals(emptyList(), parseProjectMcpConfig("""{"mcpServers": {}}"""))
    }

    @Test
    fun `an editor directive is accepted and adds no server`() {
        assertEquals(
            emptyList(),
            parseProjectMcpConfig(
                """{"${SCHEMA_DIRECTIVE}": "https://example.test/project-mcp.json", "mcpServers": {}}"""
            ),
            "the directive must not become a server",
        )
        assertEquals(
            emptyList(),
            parseProjectMcpConfig("""{"${SCHEMA_DIRECTIVE}": null, "mcpServers": {}}"""),
            "an explicit null directive is 'not configured', like every other nullable key",
        )
    }

    @Test
    fun `a malformed editor directive is refused naming the key`() {
        assertEquals(
            "\$schema must be a string",
            refusal("""{"${SCHEMA_DIRECTIVE}": 1, "mcpServers": {}}"""),
        )
    }

    @Test
    fun `the mcpServers group is required and must be an object`() {
        assertEquals("mcpServers is required", refusal("{}"))
        assertEquals("mcpServers is required", refusal("""{"${SCHEMA_DIRECTIVE}": "x"}"""))
        assertEquals("mcpServers must be an object", refusal("""{"mcpServers": []}"""))
        assertEquals("mcpServers must be an object", refusal("""{"mcpServers": null}"""))
    }

    @Test
    fun `an unknown top-level key is refused`() {
        assertEquals(
            "unknown key 'mcp': an MCP file may only carry an mcpServers group and the \$schema directive",
            refusal("""{"mcpServers": {}, "mcp": {}}"""),
        )
    }

    @Test
    fun `the top level must be an object and invalid json is refused`() {
        assertEquals("top level must be a JSON object", refusal("""[]"""))
        assertTrue(refusal("{oops").startsWith("not valid JSON"), "expected a parse failure naming the file")
    }

    @Test
    fun `a server entry must be an object with a known type`() {
        assertEquals("mcpServers.db must be an object", refusal("""{"mcpServers": {"db": []}}"""))
        assertEquals("mcpServers.db.type is required", refusal("""{"mcpServers": {"db": {}}}"""))
        assertEquals("mcpServers.db.type must be a string", refusal("""{"mcpServers": {"db": {"type": 1}}}"""))
        assertEquals(
            "mcpServers.db.type must be one of stdio, http, sse, got 'tcp'",
            refusal("""{"mcpServers": {"db": {"type": "tcp"}}}"""),
        )
        assertEquals(
            "mcpServers must not contain a blank server name",
            refusal("""{"mcpServers": {" ": {"type": "stdio", "command": "db"}}}"""),
        )
    }

    @Test
    fun `a stdio server requires a command and refuses other keys`() {
        assertEquals(
            "mcpServers.db.command is required",
            refusal("""{"mcpServers": {"db": {"type": "stdio"}}}"""),
        )
        assertEquals(
            "mcpServers.db.command must not be blank",
            refusal("""{"mcpServers": {"db": {"type": "stdio", "command": "  "}}}"""),
        )
        assertEquals(
            "mcpServers.db.command must be a string",
            refusal("""{"mcpServers": {"db": {"type": "stdio", "command": 1}}}"""),
        )
        assertEquals(
            "unknown key 'mcpServers.db.headers': allowed keys for 'stdio' are type, command, args, env",
            refusal(
                """{"mcpServers": {"db": {"type": "stdio", "command": "db", "headers": {}}}}"""
            ),
        )
    }

    @Test
    fun `an http or sse server requires a url and refuses stdio keys`() {
        assertEquals(
            "mcpServers.docs.url is required",
            refusal("""{"mcpServers": {"docs": {"type": "http"}}}"""),
        )
        assertEquals(
            "mcpServers.events.url is required",
            refusal("""{"mcpServers": {"events": {"type": "sse"}}}"""),
        )
        assertEquals(
            "mcpServers.docs.url must not be blank",
            refusal("""{"mcpServers": {"docs": {"type": "http", "url": " "}}}"""),
        )
        assertEquals(
            "unknown key 'mcpServers.docs.command': allowed keys for 'http' are type, url, headers",
            refusal(
                """{"mcpServers": {"docs": {"type": "http", "url": "https://x.test", "command": "x"}}}"""
            ),
        )
        assertEquals(
            "unknown key 'mcpServers.events.env': allowed keys for 'sse' are type, url, headers",
            refusal(
                """{"mcpServers": {"events": {"type": "sse", "url": "https://x.test", "env": {}}}}"""
            ),
        )
    }

    @Test
    fun `wrong value types are refused with their JSON path`() {
        assertEquals(
            "mcpServers.db.args must be an array of strings",
            refusal("""{"mcpServers": {"db": {"type": "stdio", "command": "db", "args": "-y"}}}"""),
        )
        assertEquals(
            "mcpServers.db.args[1] must be a string",
            refusal("""{"mcpServers": {"db": {"type": "stdio", "command": "db", "args": ["-y", 1]}}}"""),
        )
        assertEquals(
            "mcpServers.db.env must be an object of strings",
            refusal("""{"mcpServers": {"db": {"type": "stdio", "command": "db", "env": []}}}"""),
        )
        assertEquals(
            "mcpServers.db.env.URL must be a string",
            refusal(
                """{"mcpServers": {"db": {"type": "stdio", "command": "db", "env": {"URL": 1}}}}"""
            ),
        )
        assertEquals(
            "mcpServers.docs.headers must be an object of strings",
            refusal(
                """{"mcpServers": {"docs": {"type": "http", "url": "https://x.test", "headers": []}}}"""
            ),
        )
        assertEquals(
            "mcpServers.docs.headers.Authorization must be a string",
            refusal(
                """{"mcpServers": {"docs": {"type": "http", "url": "https://x.test", "headers": {"Authorization": 1}}}}"""
            ),
        )
    }

    @Test
    fun `a non-regular project MCP file is refused`() {
        projectFile().createDirectories()
        val message = assertFailsWith<IllegalArgumentException> { readProjectMcpConfig(cwd) }.message!!
        assertEquals("project MCP file '${projectFile()}' is not a regular file", message)
    }

    @Test
    fun `the source names the file it was read from`() {
        val file = write("""{"mcpServers": {"db": {"type": "stdio", "command": "db"}}}""")
        val source = readProjectMcpConfig(cwd)
        assertEquals(file, source?.file)
        assertEquals(
            listOf(McpServer.Stdio(name = "db", command = "db", args = emptyList(), env = emptyList())),
            source?.servers,
        )
    }
}
