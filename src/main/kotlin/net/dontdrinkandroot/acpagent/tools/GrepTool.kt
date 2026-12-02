package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.model.ToolKind
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path as NioPath

public class GrepTool : AgentTool {
    override val name = "grep"
    override val description =
        "Search file contents for a regex pattern. The search path may be a directory (searched recursively) " +
                "or a single file (only that file is searched; the glob filter is ignored). " +
                "Binary files, symlinks, .git directories and files matching an exclusion rule are skipped; " +
                "`.aiignore` is the only ignore file consulted as a rule."
    override val kind = ToolKind.SEARCH
    override val mutating = false
    override val parameters: JsonObject = jsonSchema(
        required("pattern", PropType.STRING, "Regular expression matched against each line."),
        optional(
            "path",
            PropType.STRING,
            "Directory or single file to search, absolute or relative to the working directory; " +
                    "defaults to the working directory."
        ),
        optional(
            "glob",
            PropType.STRING,
            "Optional filter selecting which files are searched; ignored when the search path is a single file. " +
                    FILE_SELECTION_GRAMMAR + " " + SEARCH_NOTE_HINT,
        ),
    )

    override fun targetPath(arguments: JsonObject): String? =
        arguments.stringArg("path")

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolResult {
        if (arguments.isNullArg("path")) return ToolResult(arguments.argError("path"), true)
        val rawPath = arguments.stringArg("path") ?: context.cwd
        val path = absoluteToolPath(context.cwd, rawPath)
        val pattern = arguments.stringArg("pattern") ?: return ToolResult(arguments.argError("pattern"), true)
        val glob = arguments.stringArg("glob")
        if (arguments.isNullArg("glob")) return ToolResult(arguments.argError("glob"), true)
        return executeSafely("Grep failed") {
            // The shared validation order (arguments, the root's exclusion, its
            // usability, grep's own regex and the filter) so a call with
            // several mistakes is told about the one it must fix first. The
            // root's kind is unknown before the probe, so it is judged as a
            // directory first and as a file second: refusing the narrower
            // reading is the cheap direction, and probing the kind first would
            // reintroduce the order this puts behind the policy.
            val exclusions = RootedExclusions(context.fileExclusions, context.cwd, path)
            (exclusions.refusal(path, GlobEntryKind.DIRECTORY) ?: exclusions.refusal(path, GlobEntryKind.FILE))
                ?.let { return@executeSafely ToolResult(it, true) }
            val meta = SystemFileSystem.metadataOrNull(Path(path))
                ?: return@executeSafely ToolResult("Path not found: $path", true)
            if (meta.isDirectory) {
                searchRootError(path)?.let { return@executeSafely ToolResult(it, true) }
            } else if (isSymbolicLink(path)) {
                return@executeSafely ToolResult("Refusing to search a symlink: $path", true)
            }
            val regex = Regex(pattern)
            if (meta.isDirectory) {
                searchDirectory(path, regex, glob?.takeIf { it.isNotEmpty() }, context, exclusions)
            } else {
                searchSingleFile(path, rawPath, regex)
            }
        }
    }

    /**
     * The recursive directory search. Unreadable subdirectories mid-walk are
     * counted instead of failing (only the root is validated loudly). Each
     * visited file lands in exactly one bucket of the note.
     */
    private fun searchDirectory(
        root: String,
        regex: Regex,
        glob: String?,
        context: ToolContext,
        exclusions: RootedExclusions,
    ): ToolResult {
        val filter = glob?.let { GlobPattern.parse(it) }
        val candidates = SearchCandidates(root, context.cwd)
        val counters = SearchCounters()
        // Bounded as the walk goes: only the first MAX_MATCHES matches by
        // path/line are kept, so a broad pattern over a large tree cannot grow
        // the tool's memory with the repository instead of with its output.
        val matches = BoundedMatches(MAX_MATCHES)
        walk(
            Path(root), 0, counters, exclusions,
            prunesDirectory = { entry ->
                filter != null && filter.prunesDirectory(candidates.forPath(entry.toString()), entry.name)
            },
        ) { file ->
            val pathCandidates = candidates.forPath(file.toString())
            val label = pathCandidates.first()
            if (filter != null && !filter.selects(pathCandidates, file.name)) {
                counters.rejectedByPattern++
                return@walk
            }
            // Early exit: once the cap is full, a file sorting after the
            // largest kept match cannot contribute, so its read and regex scan
            // are skipped. How much this saves depends on the walk order (which
            // is filesystem-dependent); the kept set does not. Because this
            // check runs before the read/binary checks, a late-sorting binary
            // file is cap-pruned instead of counted in the note.
            if (!matches.admits(label)) {
                counters.filesNotReadAtMatchCap++
                return@walk
            }
            // The scan stages its matches and discards them when the file
            // turns out binary (NUL sniff over the whole file, issue #24).
            val scan = scanStagedMatches(file, label, regex)
            if (scan == null) {
                counters.unreadable++
                return@walk
            }
            if (scan.binary) {
                counters.binary++
                return@walk
            }
            // A file whose own staging overflowed was truncated even when the
            // global set had room for everything it kept.
            if (scan.matches.capReached) counters.matchCapReached = true
            counters.searched++
            scan.matches.toSortedList().forEach { matches.add(it) }
        }
        counters.matchCapReached = counters.matchCapReached || matches.capReached
        val rendered = matches.toSortedList().map { "${it.path}:${it.line}:${it.text}" }
        return ToolResult(renderMatchOutput(rendered, counters))
    }

    /**
     * Searches a single explicitly named file (ripgrep model): the glob filter
     * does not apply to an explicit file path; the root's exclusion and the
     * symlink refusal already happened before the regex was parsed; an
     * unreadable or binary file is reported through the shared note instead of
     * a bare "No matches". Match lines echo the path argument as given.
     */
    private fun searchSingleFile(path: String, rawPath: String, regex: Regex): ToolResult {
        val counters = SearchCounters().apply { filesConsidered = 1 }
        val scan =
            if (Files.isReadable(NioPath.of(path))) scanStagedMatches(Path(path), rawPath, regex) else null
        if (scan == null) {
            counters.unreadable++
            return ToolResult(renderMatchOutput(emptyList(), counters))
        }
        if (scan.binary) {
            // Binary content (NUL sniff) would surface mojibake matches; a
            // named-but-unsearchable file must not read as a bare "No matches".
            counters.binary++
            return ToolResult(renderMatchOutput(emptyList(), counters))
        }
        counters.searched++
        counters.matchCapReached = scan.matches.capReached
        val rendered = scan.matches.toSortedList().map { "${it.path}:${it.line}:${it.text}" }
        return ToolResult(renderMatchOutput(rendered, counters))
    }
}

/**
 * Streams [file] line by line and stages at most [MAX_MATCHES] matches of
 * [regex] labeled with [pathLabel] (issue #24: no whole-file
 * materialization). Matching runs on each line's kept prefix
 * ([MAX_LINE_ACCUMULATION_BYTES], see [StreamingLineReader]) - a match
 * past the cap inside one line is the documented trade-off. A NUL byte
 * anywhere in the file (including clamped tails) marks it binary and the
 * staged matches are discarded by the caller. Null when the file cannot
 * be read.
 */
private fun scanStagedMatches(file: Path, pathLabel: String, regex: Regex): StagedScan? = runCatching {
    val staged = BoundedMatches(MAX_MATCHES)
    val reader = StreamingLineReader(file)
    try {
        while (!reader.sawNul) {
            // readLine() advances lineNumber past the line it returns, so
            // the number of the line being read must be captured first.
            val lineNumber = reader.lineNumber
            val line = reader.readLine() ?: break
            if (regex.containsMatchIn(line.text)) {
                staged.add(GrepMatch(pathLabel, lineNumber, truncateMatchLine(line.text)))
            }
        }
        StagedScan(binary = reader.sawNul, matches = staged)
    } finally {
        reader.close()
    }
}.getOrNull()

/** Result of [GrepTool] staging: the per-file matches plus the binary verdict. */
private class StagedScan(val binary: Boolean, val matches: BoundedMatches)

internal data class GrepMatch(val path: String, val line: Int, val text: String)

/**
 * The match accumulator of the directory search: keeps only the [limit]
 * smallest matches by path and line, so the memory footprint follows the
 * output cap instead of the size of the searched tree (a broad pattern in a
 * large repository would otherwise collect every match before the cap is
 * applied). The kept set is exactly the sorted prefix the cap renders, so
 * bounding the collection does not change the output. [admits] is the walk's
 * early exit over the same invariant.
 *
 * Both eviction paths - a new match pushed past the limit in [add] and a file
 * refused by [admits] - set [capReached], so a truncated answer can never go
 * unmarked. The reverse is not guaranteed: the marker reports where the search
 * stopped, not how much it dropped.
 */
internal class BoundedMatches(private val limit: Int) {
    private val kept = sortedSetOf(MATCH_ORDER)

    var capReached = false
        private set

    fun add(match: GrepMatch) {
        kept.add(match)
        if (kept.size > limit) {
            kept.remove(kept.last())
            capReached = true
        }
    }

    /**
     * Whether a file at [relativePath] can still contribute to the kept
     * prefix: every path does while the cap has room, and once it is full only
     * paths at or before the largest kept match (whose earlier lines may still
     * sort into the prefix).
     */
    fun admits(relativePath: String): Boolean {
        if (kept.size < limit || relativePath <= kept.last().path) return true
        capReached = true
        return false
    }

    fun toSortedList(): List<GrepMatch> = kept.toList()

    private companion object {
        val MATCH_ORDER: Comparator<GrepMatch> = compareBy({ it.path }, { it.line })
    }
}

private const val MAX_MATCHES = 500
private const val MAX_MATCH_LINE_CHARS = 500

private fun truncateMatchLine(line: String): String =
    if (line.length > MAX_MATCH_LINE_CHARS) line.take(MAX_MATCH_LINE_CHARS) + "..." else line

/**
 * Renders the result: the match lines, or `No matches` plus the full note (an
 * empty result always explains itself). A non-empty body carries only the
 * withheld part of the note, and a clean result stays bare.
 */
private fun renderMatchOutput(matches: List<String>, counters: SearchCounters): String {
    val body = matches.joinToString("\n")
    return if (body.isEmpty()) "No matches\n...(${counters.emptyResultNote()})" else body + counters.withheldNote()
}
