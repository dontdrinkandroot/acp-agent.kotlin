package net.dontdrinkandroot.acpagent.tools

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import java.nio.file.Files
import java.nio.file.Path as NioPath

private val logger = KotlinLogging.logger {}

/**
 * The shared search/list/tree-walk infrastructure of the path tools
 * (glob/grep/list_dir plus the tree-diff walkers of the move/delete tools):
 * the walker, search-root validation, the search candidates and the capped
 * listing convention. Tool classes call these; the policies they implement
 * live here so the directory-consuming tools cannot drift apart (issue #82).
 */

internal const val MAX_LISTING_ENTRIES = 500

/**
 * Renders [results] as the capped listing convention shared by the
 * listing/search tools: sorted, at most [MAX_LISTING_ENTRIES] entries, a
 * `...(N more entries omitted)` suffix when entries were dropped, "No matches"
 * when empty. `list_dir` uses it without any walk note: an exclusion is a
 * stated policy, not a per-result diagnostic.
 */
internal fun formatCappedListing(results: Collection<String>): String {
    val sorted = results.sorted()
    val listing = sorted.take(MAX_LISTING_ENTRIES).joinToString("\n")
    return when {
        listing.isEmpty() -> "No matches"
        sorted.size > MAX_LISTING_ENTRIES -> "$listing\n...(${sorted.size - MAX_LISTING_ENTRIES} more entries omitted)"
        else -> listing
    }
}

/**
 * The candidate strings a file-selection pattern is matched against, in a
 * fixed order whose first element is the anchor.
 *
 * The candidates are the path relative to the search root and, only when the
 * root lies inside the session cwd, the path relative to the cwd. A root
 * outside the cwd contributes no cwd candidate: a disjoint root has no relative
 * form and an ancestor root's form begins with `..`, which no pattern spells -
 * synthesizing an absolute candidate would only make the result depend on how
 * the caller spelled the root.
 */
internal class SearchCandidates(root: String, cwd: String) {
    private val rootPath = NioPath.of(root).toAbsolutePath().normalize()
    private val cwdPath = NioPath.of(cwd).toAbsolutePath().normalize()
    private val rootInsideCwd = rootPath.startsWith(cwdPath)

    /**
     * The ordered candidates for [path]; the root-relative form (absolute when
     * a symlinked root resolved outside) always leads.
     */
    fun forPath(path: String): List<String> {
        val absolute = NioPath.of(path).toAbsolutePath().normalize()
        val rootRelative =
            if (absolute.startsWith(rootPath)) rootPath.relativize(absolute).toString() else absolute.toString()
        if (!rootInsideCwd) return listOf(rootRelative)
        val cwdRelative = cwdPath.relativize(absolute).toString()
        return if (cwdRelative == rootRelative) listOf(rootRelative) else listOf(rootRelative, cwdRelative)
    }
}

/**
 * Validates a search root for the directory-consuming tools (glob/grep, and
 * list_dir with the same convention) so a wrong root fails loudly instead of
 * silently producing "No matches": missing, a file, or OS-unreadable.
 */
internal fun searchRootError(root: String): String? {
    val meta = SystemFileSystem.metadataOrNull(Path(root)) ?: return "Path not found: $root"
    if (!meta.isDirectory) return "Not a directory: $root"
    return if (!Files.isReadable(NioPath.of(root))) "Not readable: $root" else null
}

/**
 * Walks [dir] recursively, visiting files. Symlinks are deliberately skipped
 * (both files and directories): kotlinx-io follows links by default, so a link
 * inside the search root could otherwise smuggle reads or listings outside the
 * project the permission flow approved. `.git` directories are skipped at any
 * depth (packed object files would flood a content search with binary noise).
 * These two are the only skips by name - no ignore file is consulted as a rule
 * and a hidden file is visited like any other.
 *
 * [prunesDirectory] is the caller's pattern-based prune: a directory it selects
 * is not entered, so a negative pattern costs nothing on a large tree.
 *
 * Every skip is counted by its own reason in [counters], so an empty result can
 * say why it is empty.
 */
internal fun walk(
    dir: Path,
    depth: Int,
    counters: SearchCounters,
    prunesDirectory: (Path) -> Boolean,
    visit: (Path) -> Unit,
) {
    if (depth > MAX_WALK_DEPTH) {
        counters.directoriesNotEntered++
        return
    }
    val entries = runCatching { SystemFileSystem.list(dir) }.getOrNull()
    if (entries == null) {
        counters.directoriesNotEntered++
        return
    }
    for (entry in entries) {
        if (isSymbolicLink(entry.toString())) {
            counters.symlinks++
            continue
        }
        if (entry.name == GIT_DIR) {
            counters.gitEntries++
            continue
        }
        if (SystemFileSystem.metadataOrNull(entry)?.isDirectory == true) {
            if (prunesDirectory(entry)) {
                counters.directoriesPrunedByPattern++
                continue
            }
            walk(entry, depth + 1, counters, prunesDirectory, visit)
        } else {
            visit(entry)
        }
    }
}

internal const val MAX_WALK_DEPTH = 64
internal const val GIT_DIR = ".git"

/**
 * The regular files under [root] for tree diffs, in deterministic sorted path
 * order (so the capped reported prefix is stable across runs and platforms).
 * Symlinks are skipped and never followed, like the search walker.
 *
 * `.git` entries are skipped too (issue #79), with the same name-based policy
 * as [walk]: VCS metadata is not change evidence a client can roll back, and
 * because it sorts before most source paths it would otherwise consume the
 * bounded diff budget the real files need. This is an *evidence* skip
 * only - the callers still scan and delete/move the whole tree, so a symlink
 * inside `.git` is still caught by the deletion's symlink guard.
 */
internal fun treeFilesSorted(fs: FileSystem, root: Path, depth: Int = 0): List<String> {
    if (depth > MAX_WALK_DEPTH) return emptyList()
    return fs.list(root)
        .flatMap { entry ->
            when {
                entry.name == GIT_DIR -> {
                    logger.warn { "diff omitted for $entry: VCS metadata is not change evidence" }
                    emptyList()
                }

                isSymbolicLink(entry.toString()) -> emptyList()
                fs.metadataOrNull(entry)?.isDirectory == true -> treeFilesSorted(fs, entry, depth + 1)
                fs.metadataOrNull(entry)?.isRegularFile == true -> listOf(entry.toString())
                else -> emptyList()
            }
        }
        .sorted()
}
