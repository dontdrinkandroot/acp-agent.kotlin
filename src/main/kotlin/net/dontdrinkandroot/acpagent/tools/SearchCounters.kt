package net.dontdrinkandroot.acpagent.tools

/**
 * What one search walk did, so an empty result can explain itself instead of
 * reading as "the pattern does not occur" (issue #88).
 *
 * The file counters are disjoint buckets, not independent tallies: every
 * considered file lands in exactly one of [searched], [rejectedByPattern],
 * [binary], [unreadable] or [excludedFiles]. The exclusion test runs before the
 * pattern test, so a file that is both excluded and rejected counts as
 * excluded. The walk counters ([gitEntries], [symlinks],
 * [directoriesNotEntered]) are entries the walk never looked at,
 * [directoriesPrunedByPattern] is the pattern's own effect on directories and
 * [directoriesExcluded] the policy's: a pruned directory is invisible to the
 * file counters, so without its own bucket an empty search would read as
 * "everything was searched". Both directory counters stay apart from
 * [rejectedByPattern] so that counter stays a file count.
 *
 * [matchCapReached] and [filesNotReadAtMatchCap] are the one thing a result
 * with matches withholds: the cap stops the search, so a truncated answer must
 * not read as a complete one.
 */
internal class SearchCounters {
    /** Every visited file, whatever became of it. */
    var filesConsidered = 0
    var rejectedByPattern = 0
    var directoriesPrunedByPattern = 0
    var searched = 0
    var binary = 0
    var unreadable = 0
    var excludedFiles = 0
    var directoriesExcluded = 0
    var gitEntries = 0
    var symlinks = 0
    var directoriesNotEntered = 0
    var matchCapReached = false
    var filesNotReadAtMatchCap = 0
}

/**
 * The note of an empty result: how many files were considered (named even when
 * it is `0`, so the note never degenerates into an empty parenthesis), then
 * every non-zero counter as a prosaic `;`-separated list in a fixed order.
 * `rejected by the pattern` comes first after the count because in the case
 * this note exists for it is the cause of the emptiness; a note opening with
 * `3 searched` would bury the diagnosis.
 *
 * [includeContentBuckets] is false for `glob`, which never reads content and
 * therefore has no binary or unreadable bucket.
 */
internal fun SearchCounters.emptyResultNote(includeContentBuckets: Boolean = true): String = buildList {
    add(counted(filesConsidered, "file", "files") + " considered")
    if (rejectedByPattern > 0) add("$rejectedByPattern rejected by the pattern")
    if (directoriesPrunedByPattern > 0) {
        add(counted(directoriesPrunedByPattern, "directory", "directories") + " pruned by the pattern")
    }
    if (directoriesExcluded > 0) {
        add(counted(directoriesExcluded, "directory", "directories") + " excluded")
    }
    if (searched > 0) add("$searched searched")
    if (includeContentBuckets && binary > 0) add("$binary binary")
    if (includeContentBuckets && unreadable > 0) add("$unreadable unreadable")
    if (excludedFiles > 0) add(counted(excludedFiles, "file", "files") + " excluded")
    if (gitEntries > 0) add(counted(gitEntries, "entry", "entries") + " in .git")
    if (symlinks > 0) add(counted(symlinks, "symlink", "symlinks"))
    if (directoriesNotEntered > 0) add(counted(directoriesNotEntered, "directory", "directories") + " not entered")
}.joinToString("; ")

/**
 * The note of a result with matches: only what the tool withheld from an
 * answer it still produced. Excluded directories lead, because the walk hid
 * content that could have matched; the caller's own filter and the walk
 * counters stay out - they describe the tree, not an omission - and a clean
 * result stays bare.
 */
internal fun SearchCounters.withheldNote(): String {
    val parts = buildList {
        if (directoriesExcluded > 0) {
            add(counted(directoriesExcluded, "directory", "directories") + " excluded")
        }
        if (binary > 0) add("$binary binary")
        if (unreadable > 0) add("$unreadable unreadable")
        if (excludedFiles > 0) add(counted(excludedFiles, "file", "files") + " excluded")
        if (matchCapReached) add("match cap reached")
        if (filesNotReadAtMatchCap > 0) {
            add(counted(filesNotReadAtMatchCap, "file", "files") + " not read at the match cap")
        }
    }.joinToString("; ")
    return if (parts.isEmpty()) "" else "\n...($parts)"
}

/** Renders a count with its noun, inflecting the noun for a count of one. */
internal fun counted(count: Int, singular: String, plural: String): String =
    if (count == 1) "1 $singular" else "$count $plural"
