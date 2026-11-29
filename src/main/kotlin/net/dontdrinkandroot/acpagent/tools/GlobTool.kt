package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject

public class GlobTool : AgentTool {
    override val name = "glob"
    override val description =
        "Find files matching a glob pattern under a directory. .git directories, symlinks and files " +
                "matching an exclusion rule are skipped; no ignore file is consulted as a rule."
    override val kind = ToolKind.SEARCH
    override val mutating = false
    override val parameters: JsonObject = jsonSchema(
        required(
            "pattern",
            PropType.STRING,
            "Glob pattern for file selection. $FILE_SELECTION_GRAMMAR $SEARCH_NOTE_HINT",
        ),
        optional(
            "path",
            PropType.STRING,
            "Directory to search, absolute or relative to the working directory; defaults to the working directory."
        ),
    )

    override fun targetPath(arguments: JsonObject): String? =
        arguments.stringArg("path")

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        if (arguments.isNullArg("path")) return ToolResult(arguments.argError("path"), true)
        val rawRoot = arguments.stringArg("path") ?: context.cwd
        val root = absoluteToolPath(context.cwd, rawRoot)
        val pattern = arguments.stringArg("pattern") ?: return ToolResult(arguments.argError("pattern"), true)
        return executeSafely("Glob failed") {
            searchRootError(root)?.let { return@executeSafely ToolResult(it, true) }
            val selection = GlobPattern.parse(pattern)
            val candidates = SearchCandidates(root, context.cwd)
            val counters = SearchCounters()
            val results = mutableListOf<String>()
            walk(
                Path(root), 0, counters,
                prunesDirectory = { entry ->
                    selection.prunesDirectory(candidates.forPath(entry.toString()), entry.name)
                },
            ) { file ->
                counters.filesConsidered++
                val pathCandidates = candidates.forPath(file.toString())
                if (context.fileExclusions.matchingRuleForPath(context.cwd, file.toString()) != null) {
                    counters.excluded++
                    return@walk
                }
                if (!selection.selects(pathCandidates, file.name)) {
                    counters.rejectedByPattern++
                    return@walk
                }
                results += pathCandidates.first()
            }
            val listing = formatCappedListing(results)
            // A rejected file *is* the shape of a non-empty listing, so only an
            // empty one carries the note - and a listing shares its renderer
            // with list_dir, which stays note-free.
            if (results.isEmpty()) {
                ToolResult("$listing\n...(${counters.emptyResultNote(includeContentBuckets = false)})")
            } else {
                ToolResult(listing)
            }
        }
    }
}
