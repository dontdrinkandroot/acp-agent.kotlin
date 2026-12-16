package net.dontdrinkandroot.acpagent.tools

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Path as NioPath

/**
 * The enumeration bound of one exclusion walk ([design] decision 11): a runaway guard for a
 * configured tier that covers a huge tree, not a performance limit - `$HOME` needs 52,435
 * directories, this repository 1,194.
 */
internal const val MAX_EXCLUDED_DIRECTORIES: Int = 100_000

/**
 * The walk could not justify its masks: a directory it could not read, or a tree beyond the
 * enumeration bound. It is an exception rather than a skipped subtree, because the walk *is* the
 * justification for the masks - a silently skipped subtree would leave a hole in the view while
 * the prompt still states the boundary.
 */
internal class ExclusionWalkException(message: String) : Exception(message)

/** One entry of the walk's finding, with the axis that decides its mask. */
internal data class ExcludedPath(val path: String, val kind: GlobEntryKind, val axis: AccessAxis)

/** One directory of the walk queue and whether an ancestor already excludes it on the write axis. */
private class WalkDirectory(val path: NioPath, val writeExcludedAbove: Boolean)

/**
 * Walks the working directory and the trusted tiers and returns every entry the exclusion policy
 * hides, with the axis that decides how it is masked. Symlinks are never followed (a mask would
 * land on its target) and `.git` is never entered, like the search walker; every depth is
 * covered. A read-excluded directory is reported once and not descended into; a write-excluded
 * directory is reported once and its subtree is still walked for read-excluded content, while its
 * own read-only bind already covers the descendants on the write axis. A root already covered
 * by another root is walked once, so a tier nested inside the project cannot report every entry
 * twice (two identical mask destinations fail the container start). The walk builds its
 * own policy instance ([FileAccessExclusions]), so the caller decides its cadence - the command
 * view walks per command, the supervisor once per container start.
 *
 * @param unwalkedPaths directories the walk must not enter although they lie under a root (the
 *   agent's scratch directory: its content was written by the agent or by a command, not by the
 *   user whose secrets this protects).
 * @throws ExclusionWalkException when a directory cannot be read or the bound is exceeded.
 */
internal fun walkExcludedPaths(
    roots: List<String>,
    exclusions: FileAccessExclusions,
    unwalkedPaths: List<String> = emptyList(),
): List<ExcludedPath> {
    val unwalked = unwalkedPaths.map { NioPath.of(it).toAbsolutePath().normalize() }.toSet()
    val found = mutableListOf<ExcludedPath>()
    var directories = 0
    for (root in outermostRoots(roots)) {
        val start = NioPath.of(root).toAbsolutePath().normalize()
        if (!Files.isDirectory(start)) continue
        val pending = ArrayDeque<WalkDirectory>()
        pending.addLast(WalkDirectory(start, writeExcludedAbove = false))
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            val directory = current.path
            directories++
            if (directories > MAX_EXCLUDED_DIRECTORIES) {
                throw ExclusionWalkException(
                    "the exclusion walk of '$root' exceeded its bound of $MAX_EXCLUDED_DIRECTORIES " +
                            "directories; narrow the tier or exclude the tree with an .aiignore rule"
                )
            }
            for (entry in listDirectory(directory)) {
                if (Files.isSymbolicLink(entry)) continue
                // `.git` is never entered: its object store is VCS metadata, not user content,
                // and it would flood both the walk and the resulting mask list.
                if (entry.fileName.toString() == GIT_DIR) continue
                val attributes = attributesOf(entry)
                val kind = if (attributes.isDirectory) GlobEntryKind.DIRECTORY else GlobEntryKind.FILE
                if (exclusions.verdict(entry.toString(), kind, AccessAxis.READ) is ExclusionVerdict.Excluded) {
                    found += ExcludedPath(entry.toString(), kind, AccessAxis.READ)
                    continue
                }
                val writeExcluded = current.writeExcludedAbove ||
                        exclusions.verdict(entry.toString(), kind, AccessAxis.WRITE) is ExclusionVerdict.Excluded
                if (writeExcluded && !current.writeExcludedAbove) {
                    found += ExcludedPath(entry.toString(), kind, AccessAxis.WRITE)
                }
                if (kind == GlobEntryKind.DIRECTORY && entry.normalize() !in unwalked) {
                    pending.addLast(WalkDirectory(entry, writeExcluded))
                }
            }
        }
    }
    return found
}

/**
 * Drops roots already covered by another root, so one tree is judged once: the supervisor passes
 * the project plus the raw tier list, and a tier nested inside the project must not be walked a
 * second time. The spelling of the first covering root is kept, because it names the root in the
 * failure message.
 */
private fun outermostRoots(roots: List<String>): List<String> {
    val normalized = roots.map { NioPath.of(it).toAbsolutePath().normalize() }
    val kept = mutableListOf<NioPath>()
    val result = mutableListOf<String>()
    normalized.withIndex()
        .sortedBy { (_, path) -> path.nameCount }
        .forEach { (index, path) ->
            if (kept.none { path.startsWith(it) }) {
                kept.add(path)
                result.add(roots[index])
            }
        }
    return result
}

private fun listDirectory(directory: NioPath): List<NioPath> =
    try {
        Files.newDirectoryStream(directory).use { stream -> stream.toList() }
            .sortedBy { it.fileName.toString() }
    } catch (e: IOException) {
        throw ExclusionWalkException(
            "the exclusion walk cannot read directory '$directory': ${e.message ?: e.javaClass.simpleName}; " +
                    "a subtree left unwalked would leave a hole in the masked view"
        )
    }

private fun attributesOf(entry: NioPath): BasicFileAttributes =
    try {
        Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        throw ExclusionWalkException(
            "the exclusion walk cannot judge '$entry': ${e.message ?: e.javaClass.simpleName}"
        )
    }
