package net.dontdrinkandroot.acpagent.e2e

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal in-process MCP server over the streamable-HTTP transport, standing in
 * for a real MCP server in the black-box e2e scenarios (same pattern as
 * [MockOpenAiServer] for OpenRouter). The tool payloads live in [MockMcpTools],
 * shared with the stdio mock ([StdioMcpMockServer]).
 *
 * Wire contract implemented (verified against kotlin-sdk 0.16.0):
 *  - POST /mcp accepts JSON-RPC messages and answers with `application/json`
 *    (the transport accepts a plain JSON body instead of inline SSE);
 *  - `notifications/initialized` expects 202 Accepted;
 *  - the optional GET SSE stream is refused with 405, which the client treats
 *    as "stream disabled" (non-retryable), and DELETE termination likewise
 *    tolerates 405.
 */
internal class MockMcpServer(private val markerFile: Path) {

    private val http = LocalHttpServer()
    val callCount = AtomicInteger(0)

    val port: Int
        get() = http.port

    val url: String
        get() = "http://127.0.0.1:$port/mcp"

    private val behavior = MockMcpBehavior(
        initialize = { MockMcpTools.initializeResult() },
        tools = MockMcpTools.toolsJson(),
        appendMarker = ::appendMarker,
    )

    fun start() = http.start {
        createContext("/mcp") { exchange ->
            when (exchange.requestMethod) {
                "POST" -> {
                    val request = exchange.requestBody.readBytes().decodeToString()
                    val body = mcpJsonRpcResponse(request, behavior).orEmpty()
                    if (body.isEmpty()) {
                        exchange.sendResponseHeaders(202, -1)
                    } else {
                        val bytes = body.toByteArray()
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                }
                // No server-initiated SSE stream and no session termination: the
                // client degrades gracefully on 405 for both.
                else -> exchange.sendResponseHeaders(405, -1)
            }
            exchange.close()
        }
    }

    fun stop() = http.stop()

    private fun appendMarker(line: String) {
        callCount.incrementAndGet()
        Files.writeString(markerFile, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }
}
