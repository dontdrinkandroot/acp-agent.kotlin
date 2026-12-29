package net.dontdrinkandroot.acpagent.tools

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Path as NioPath

/**
 * The enumeration bounds of one exclusion walk ([design] decision 11): runaway guards for a
 * configured tier that covers a huge tree, not a performance limit - `$HOME` needs 52,435
 * directories, this repository 1,194. Entries are counted as well, because a directory-only bound
 * lets millions of files through, and the time budget catches slow mounts a count cannot.
 */
internal const val MAX_EXCLUDED_DIRECTORIES: Int = 100_000
internal const val MAX_EXCLUDED_ENTRIES: Int = 1_000_000
internal const val MAX_EXCLUDED_WALK_MILLIS: Long = 10_000L

/**
 * The limits of one walk. The defaults are the contract; the constructor lets the budget tests
 * exercise the guards on a tiny fixture and with a fake monotonic clock.
 */
internal class ExclusionWalkLimits(
    val maxDirectories: Int = MAX_EXCLUDED_DIRECTORIES,
    val maxEntries: Int = MAX_EXCLUDED_ENTRIES,
    val maxDurationMillis: Long = MAX_EXCLUDED_WALK_MILLIS,
    val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
)

private const val WALK_BOUND_REMEDY =
    "narrow the tier or exclude the tree with an .aiignore rule, or start the agent with --no-sandbox"

/**
 * The walk could not justify its masks: a directory it could not read, or a tree beyond the
 * enumeration bounds. It is an exception rather than a skipped subtree, because the walk *is* the
 * justification for the masks - a silently skipped subtree would leave a hole in the view while
 * the prompt still states the boundary.
 */
internal class ExclusionWalkException(message: String) : Exception(message)

/** One entry of the walk's finding, with the axis that decides its mask. */
internal data class ExcludedPath(val path: String, val kind: GlobEntryKind, val axis: AccessAxis)

/**
 * One directory of the walk queue: whether an ancestor already excludes it on the write axis,
 * and whether the directory lies under a writable root at all (a read-only tier is mounted
 * `--ro-bind`, so its entries need no write-axis mask).
 */
private class WalkDirectory(
    val path: NioPath,
    val writeExcludedAbove: Boolean,
    val writeAxisRelevant: Boolean,
)

/**
 * Walks the working directory and the trusted tiers and returns every entry the exclusion policy
 * hides, with the axis that decides how it is masked. Symlinks are never followed (a mask would
 * land on its target) and `.git` is never entered, like the search walker; every depth is
 * covered. A read-excluded directory is reported once and not descended into; a write-excluded
 * directory is reported once and its subtree is still walked for read-excluded content, while its
 * own read-only bind already covers the descendants on the write axis. A root already covered
 * by another root is walked once, so a tier nested inside the project cannot report every entry
 * twice (two identical mask destinations would make the command view ambiguous). The walk builds
 * its own policy instance ([FileAccessExclusions]), so the caller decides its cadence; the command
 * view walks per command.
 *
 * The write axis is judged only for entries below one of [writeRoots] (default: every root). The
 * command view passes the cwd and the writable tiers, because a read-only tier's mount already
 * refuses every write; a writable root nested inside a read-only tier still flips its subtree's
 * write relevance.
 *
 * Every entry is stat-ed once and the findings are sorted once at the end; the walk fails closed
 * when a directory cannot be read or any limit of [limits] is exceeded.
 *
 * @param unwalkedPaths directories the walk must not enter although they lie under a root (the
 *   agent's scratch directory: its content was written by the agent or by a command, not by the
 *   user whose secrets this protects).
 * @throws ExclusionWalkException when a directory cannot be read or a bound is exceeded.
 */
internal fun walkExcludedPaths(
    roots: List<String>,
    exclusions: FileAccessExclusions,
    unwalkedPaths: List<String> = emptyList(),
    writeRoots: List<String> = roots,
    limits: ExclusionWalkLimits = ExclusionWalkLimits(),
): List<ExcludedPath> {
    val unwalked = unwalkedPaths.map { NioPath.of(it).toAbsolutePath().normalize() }.toSet()
    val normalizedWriteRoots = writeRoots.map { NioPath.of(it).toAbsolutePath().normalize() }
    val found = mutableListOf<ExcludedPath>()
    val startedAt = limits.nowMillis()
    var directories = 0
    var entries = 0

    fun checkLimits(root: String) {
        if (directories > limits.maxDirectories) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its bound of ${limits.maxDirectories} directories; " +
                        WALK_BOUND_REMEDY
            )
        }
        if (entries > limits.maxEntries) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its bound of ${limits.maxEntries} entries; " +
                        WALK_BOUND_REMEDY
            )
        }
        if (limits.nowMillis() - startedAt > limits.maxDurationMillis) {
            throw ExclusionWalkException(
                "the exclusion walk of '$root' exceeded its time budget of " +
                        "${durationText(limits.maxDurationMillis)} after $directories directories and " +
                        "$entries entries; $WALK_BOUND_REMEDY"
            )
        }
    }

    for (root in outermostRoots(roots)) {
        val start = NioPath.of(root).toAbsolutePath().normalize()
        if (!Files.isDirectory(start)) continue
        val pending = ArrayDeque<WalkDirectory>()
        pending.addLast(
            WalkDirectory(
                path = start,
                writeExcludedAbove = false,
                writeAxisRelevant = underAny(start, normalizedWriteRoots),
            )
        )
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            val directory = current.path
            directories++
            checkLimits(root)
            try {
                Files.newDirectoryStream(directory).use { stream ->
                    for (entry in stream) {
                        entries++
                        checkLimits(root)
                        // `.git` is never entered: its object store is VCS metadata, not user
                        // content, and it would flood both the walk and the resulting mask list.
                        if (entry.fileName.toString() != GIT_DIR) {
                            val attributes = attributesOf(entry)
                            // A symlink is never followed: a mask would land on its target.
                            if (!attributes.isSymbolicLink) {
                                val kind =
                                    if (attributes.isDirectory) GlobEntryKind.DIRECTORY else GlobEntryKind.FILE
                                if (exclusions.verdict(entry.toString(), kind, AccessAxis.READ)
                                        is ExclusionVerdict.Excluded
                                ) {
                                    found += ExcludedPath(entry.toString(), kind, AccessAxis.READ)
                                } else {
                                    val writeAxisRelevant =
                                        current.writeAxisRelevant || underAny(entry, normalizedWriteRoots)
                                    val writeExcluded = writeAxisRelevant && (
                                            current.writeExcludedAbove ||
                                                    exclusions.verdict(entry.toString(), kind, AccessAxis.WRITE)
                                                    is ExclusionVerdict.Excluded
                                            )
                                    if (writeExcluded && !current.writeExcludedAbove) {
                                        found += ExcludedPath(entry.toString(), kind, AccessAxis.WRITE)
                                    }
                                    if (kind == GlobEntryKind.DIRECTORY && entry.normalize() !in unwalked) {
                                        pending.addLast(WalkDirectory(entry, writeExcluded, writeAxisRelevant))
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                throw ExclusionWalkException(
                    "the exclusion walk cannot read directory '$directory': " +
                            "${e.message ?: e.javaClass.simpleName}; " +
                            "a subtree left unwalked would leave a hole in the masked view"
                )
            }
        }
    }
    found.sortBy { it.path }
    return found
}

private fun underAny(path: NioPath, roots: List<NioPath>): Boolean =
    roots.any { path.startsWith(it) }

/**
 * Drops roots already covered by another root, so one tree is judged once: a tier nested inside
 * the project must not be walked a second time. The spelling of the first covering root is kept,
 * because it names the root in the failure message.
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

private fun attributesOf(entry: NioPath): BasicFileAttributes =
    try {
        Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: IOException) {
        throw ExclusionWalkException(
            "the exclusion walk cannot judge '$entry': ${e.message ?: e.javaClass.simpleName}"
        )
    }
