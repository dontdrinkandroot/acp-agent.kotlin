package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject
import net.dontdrinkandroot.acpagent.config.AgentsMdBudget

/** The instructions file the system prompt loads; both readers must name the same file. */
internal const val AGENTS_MD_FILE_NAME = "AGENTS.md"

/** The measurement buffer: one streaming pass, so memory stays flat whatever the file size. */
private const val MEASURE_BUFFER_BYTES = 8192

private const val NEWLINE: Int = '\n'.code

/** A file's size on disk and the number of lines the agent's own reader would show. */
internal data class AgentsMdMeasurement(val bytes: Long, val lines: Long)

/**
 * Measures the session working directory's `AGENTS.md` against the configured
 * budget: lines and size on disk, each reported with its excess only when there
 * is one.
 *
 * A measurement, not a gate: over budget is a normal result (no error, no
 * advice - the trimming rule lives in the AGENTS.md prose itself), and the tool
 * declares no targets so it runs prompt-free in every mode. It reads the path
 * raw, exactly like the system-prompt loader, and never through the client file
 * store or the exclusion policy - the file's content is already in the model's
 * prompt, so refusing its measurement would be theatre.
 */
public class CheckAgentsMdBudgetTool : AgentTool {
    override val name = "check_agents_md_budget"
    override val description =
        "Measures the AGENTS.md in the session working directory and reports its line count and " +
                "size on disk against the configured budget. The numbers describe the file on disk " +
                "right now, not the instructions loaded into the conversation; being over budget is " +
                "a normal result, not a failure."
    override val kind = ToolKind.OTHER
    override val mutating = false
    override val parameters: JsonObject = jsonSchema()

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        executeSafely("Measurement failed") {
            // Same join as the system-prompt loader (`agent/AgentsMd.kt`): the tool reports the
            // very file the conversation carries, so the two readers cannot drift apart.
            val measurement = measure(cwdPath(context))
                ?: return@executeSafely ToolResult("No AGENTS.md in ${context.cwd}")
            ToolResult(renderBudget(measurement, context.agentsMdBudget))
        }

    private fun cwdPath(context: ToolContext): Path = Path.of(context.cwd).resolve(AGENTS_MD_FILE_NAME)
}

/**
 * Measures [path] in one pass over the raw bytes: the byte count is the file's
 * size on disk (a BOM and CRLF count, so the figure matches `ls -l`), the line
 * count is the number of `\n` bytes plus one when a non-empty file does not end
 * in one - exactly what the agent's numbered reader shows. No charset decoding,
 * so a file that is not valid UTF-8 still measures.
 *
 * Returns null when the file does not exist; a read failure propagates to the
 * shared failure label. Opening (not probing, then opening) is what separates
 * the two: `Files.exists` would swallow an unreadable parent directory into
 * "no AGENTS.md", and the open/read race would remain.
 */
internal fun measure(path: Path): AgentsMdMeasurement? = try {
    Files.newInputStream(path).use { input -> measureBytes(input) }
} catch (e: NoSuchFileException) {
    null
}

private fun measureBytes(input: InputStream): AgentsMdMeasurement {
    val buffer = ByteArray(MEASURE_BUFFER_BYTES)
    var bytes = 0L
    var newlines = 0L
    var lastByte = -1
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        bytes += read
        for (index in 0 until read) {
            if (buffer[index].toInt() == NEWLINE) newlines++
        }
        lastByte = buffer[read - 1].toInt()
    }
    val unterminatedLastLine = if (bytes > 0 && lastByte != NEWLINE) 1 else 0
    return AgentsMdMeasurement(bytes = bytes, lines = newlines + unterminatedLastLine)
}

/** Both metrics in one line, the excess only when there is one. */
internal fun renderBudget(measurement: AgentsMdMeasurement, budget: AgentsMdBudget): String {
    val lineExcess = (measurement.lines - budget.lines).takeIf { it > 0L }?.toString()
    val byteExcess = (measurement.bytes - budget.bytes).takeIf { it > 0L }?.let { formatBytes(it, exact = true) }
    return "AGENTS.md: " +
            metric(renderLines(measurement.lines), "${budget.lines}", lineExcess) +
            ", " +
            metric(
                formatBytes(measurement.bytes, exact = true),
                formatBytes(budget.bytes, exact = true),
                byteExcess,
            )
}

private fun renderLines(count: Long): String = if (count == 1L) "1 line" else "$count lines"

private fun metric(value: String, budget: String, excess: String?): String =
    if (excess == null) "$value (budget $budget)" else "$value (budget $budget, over by $excess)"
