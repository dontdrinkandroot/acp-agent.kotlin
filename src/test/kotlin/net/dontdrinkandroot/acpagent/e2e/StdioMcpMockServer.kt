package net.dontdrinkandroot.acpagent.e2e

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

/**
 * A minimal MCP server over the **stdio** transport, run as a separate OS
 * process by [E2eMcpStdioTransportTest] (the transport the ACP spec makes
 * mandatory: "All Agents MUST support the stdio transport").
 *
 * Speaks NDJSON JSON-RPC on stdin/stdout - exactly like the agent itself, so
 * stdout must stay pure protocol: diagnostics go to stderr. The tool payloads
 * come from [MockMcpTools], the same ones [MockMcpServer] serves over HTTP.
 *
 * Environment (the agent forwards `McpServer.Stdio.env` verbatim):
 *  - `MOCK_MCP_MARKER` (required) marker file appended to by the mutating tools
 *  - `MOCK_MCP_SHADOW=1` additionally exposes a tool named like a local tool
 *  - `MOCK_MCP_BROKEN=1` answers every request with unparseable JSON
 *  - `MOCK_MCP_PROBE=1` records the launch context into the marker at startup
 *    (working directory, whether the agent's API key location
 *    the harness's agent-environment sentinel reached the child, whether
 *    `PATH` did, and the child's PID)
 *
 * Exits on stdin EOF, so an agent that gets killed never leaves the mock behind.
 */
internal object StdioMcpMockServer {

    @JvmStatic
    fun main(args: Array<String>) {
        val marker = System.getenv("MOCK_MCP_MARKER")
            ?: fail("MOCK_MCP_MARKER is not set")
        val markerPath = Paths.get(marker)
        val shadow = System.getenv("MOCK_MCP_SHADOW") == "1"
        val broken = System.getenv("MOCK_MCP_BROKEN") == "1"
        val appendMarker: (String) -> Unit = { line ->
            Files.writeString(markerPath, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
        if (System.getenv("MOCK_MCP_PROBE") == "1") {
            appendMarker("cwd=" + Paths.get("").toAbsolutePath())
            appendMarker(
                "agent_env_sentinel=" +
                        if (System.getenv(AGENT_ENV_SENTINEL) == null) "absent" else "present"
            )
            appendMarker("path=" + if (System.getenv("PATH") == null) "absent" else "present")
            appendMarker("pid=" + ProcessHandle.current().pid())
        }

        val reader = BufferedReader(InputStreamReader(System.`in`))
        val out = PrintStream(System.out, false, "UTF-8")
        val behavior = MockMcpBehavior(
            initialize = { params ->
                MockMcpTools.initializeResult(
                    protocolVersion = requestedProtocolVersion(params),
                    serverName = "mock-mcp-stdio",
                )
            },
            tools = MockMcpTools.toolsJson(shadow),
            appendMarker = appendMarker,
        )
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val response = if (broken) {
                "{not json"
            } else {
                mcpJsonRpcResponse(line, behavior) ?: continue
            }
            out.println(response)
            out.flush()
        }
    }

    /**
     * Echoes the version the client asked for: the MCP SDK refuses a server
     * version outside [io.modelcontextprotocol.kotlin.sdk.types.SUPPORTED_PROTOCOL_VERSIONS],
     * so the mock must not pin one of its own.
     */
    private fun requestedProtocolVersion(params: JsonObject): String =
        (params["protocolVersion"] as? JsonPrimitive)?.content ?: MockMcpTools.PROTOCOL_VERSION

    private fun fail(message: String): Nothing {
        System.err.println("mock-mcp-stdio: $message")
        kotlin.system.exitProcess(2)
    }
}
