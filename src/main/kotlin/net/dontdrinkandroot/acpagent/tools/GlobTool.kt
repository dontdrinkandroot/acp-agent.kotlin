package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject

public class GlobTool : AgentTool {
    override val name = "glob"
    override val description =
        "Find files matching a glob pattern under a directory. .git directories, symlinks and files " +
                "matching an exclusion rule are skipped; `.aiignore` is the only ignore file consulted as a rule."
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

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult =
        executeSafely("Glob failed") {
            // The shared validation order: arguments, the root's exclusion,
            // then its usability, then the pattern's syntax.
            val rawRoot = arguments.optionalString("path") ?: context.cwd
            val root = absoluteToolPath(context.cwd, rawRoot)
            val pattern = arguments.requiredString("pattern")
            val exclusions = RootedExclusions(context.fileExclusions, context.cwd, root)
            exclusions.refusal(root, GlobEntryKind.DIRECTORY)?.let { return@executeSafely ToolResult(it, true) }
            searchRootError(root)?.let { return@executeSafely ToolResult(it, true) }
            val selection = GlobPattern.parse(pattern)
            val candidates = SearchCandidates(root, context.cwd)
            val counters = SearchCounters()
            val results = mutableListOf<String>()
            walk(
                Path(root), 0, counters, exclusions,
                prunesDirectory = { entry ->
                    selection.prunesDirectory(candidates.forPath(entry.toString()), entry.name)
                },
            ) { file ->
                val pathCandidates = candidates.forPath(file.toString())
                if (!selection.selects(pathCandidates, file.name)) {
                    counters.rejectedByPattern++
                    return@walk
                }
                results += pathCandidates.first()
            }
            val listing = formatCappedListing(results)
            // A rejected file *is* the shape of a non-empty listing, so only an
            // empty one carries the note. A non-empty listing stays bare: a
            // rejected file is not part of the answer, so nothing was withheld
            // from it - the listing shares its renderer with list_dir, which
            // states its own withheld entries in a note.
            if (results.isEmpty()) {
                ToolResult("$listing\n...(${counters.emptyResultNote(includeContentBuckets = false)})")
            } else {
                ToolResult(listing)
            }
        }
}
